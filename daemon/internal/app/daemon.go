package app

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"sync"
	"sync/atomic"
	"time"

	"winping/daemon/internal/crypto"
	"winping/daemon/internal/ipc"
	"winping/daemon/internal/proto"
	"winping/daemon/internal/sink"
	"winping/daemon/internal/ws"
)

// beaconsQuick / beaconsSlow：有对端快速广播，无对端调慢降功耗。
const (
	beaconsQuick = 2000
	beaconsSlow  = 30000

	// historyPreview 快照只带最近 50 条。
	historyPreview = 50
)

// landedSink 在落地成功后回调（托盘气泡 + UI 刷新）。
type landedSink struct {
	delegate sink.Sink
	onLanded func(int64)
}

func (l *landedSink) Name() string { return l.delegate.Name() }
func (l *landedSink) Deliver(e *proto.Envelope) sink.LandResult {
	r := l.delegate.Deliver(e)
	if r.OK() && l.onLanded != nil {
		l.onLanded(e.Seq)
	}
	return r
}

// Daemon 守护进程根：sink 链 + WS 服务 + 信标 + 托盘 + IPC。
type Daemon struct {
	cfg Config
	log func(string)

	landedMu sync.RWMutex
	landedFn []func(int64)

	history   *sink.HistorySink
	clipboard *sink.ClipboardSink

	mu         sync.Mutex
	sealer     *crypto.Sealer
	pairingKey string
	listenPort int
	server     *ws.Server
	beacon     *Beacon
	ipcSrv     *ipc.Server
	startedAt  atomic.Int64

	stateMu      sync.RWMutex
	trayResident bool
	shutdown     func()

	uiMu    sync.Mutex
	uiAlive bool
}

// NewDaemon 组装；错误仅可能来自密钥派生（密钥串非法时）。
func NewDaemon(cfg Config, log func(string)) (*Daemon, error) {
	if log == nil {
		log = func(string) {}
	}
	sealer, err := crypto.NewSealer(cfg.PairingKey)
	if err != nil {
		return nil, err
	}
	return &Daemon{
		cfg:          cfg,
		log:          log,
		history:      sink.NewHistorySink(cfg.HistoryPath, cfg.HistoryLimit),
		clipboard:    sink.NewClipboardSink(cfg.ClipboardMode),
		sealer:       sealer,
		pairingKey:   cfg.PairingKey,
		listenPort:   cfg.ListenPort,
		trayResident: LoadTrayResident(""),
	}, nil
}

// Start 建 sink 链、起服务、起信标；端口绑定失败返回错误（上层弹窗）。
func (d *Daemon) Start() error {
	d.mu.Lock()
	defer d.mu.Unlock()

	guarded := d.buildSinkLocked()

	srv := ws.NewServer(
		d.cfg.ListenHost, d.listenPort, d.cfg.Path,
		d.pairingKey, d.sealer, guarded, d.log,
		func(hasAuthedPeer bool) { d.onPeerPresenceChanged(hasAuthedPeer) },
	)
	if err := srv.Start(); err != nil {
		return err
	}
	d.server = srv
	d.startedAt.Store(time.Now().Unix())

	d.startBeaconLocked()
	return nil
}

// Stop 释放服务、信标、IPC 与端口，不留残留。
func (d *Daemon) Stop() {
	d.mu.Lock()
	defer d.mu.Unlock()

	if d.beacon != nil {
		d.beacon.Stop()
		d.beacon = nil
	}
	if d.server != nil {
		d.server.Stop(context.Background())
		d.server = nil
	}
	if d.ipcSrv != nil {
		d.ipcSrv.Stop()
		d.ipcSrv = nil
	}
	d.removeIpcFile()
}

// RefreshPairingKey 生成新密钥 → 落盘 → 对后续握手即时生效；返回新密钥。
func (d *Daemon) RefreshPairingKey() string {
	d.mu.Lock()
	defer d.mu.Unlock()

	newKey := NewPairingKey()
	newSealer, err := crypto.NewSealer(newKey)
	if err != nil {
		return d.pairingKey
	}
	if d.server != nil {
		d.server.UpdatePairingKey(newKey, newSealer)
	}
	d.sealer = newSealer
	d.pairingKey = newKey
	d.log("transport/lan: pairing key refreshed (restart 后仍生效)")
	return newKey
}

// ChangePort 先在新端口起服务，成功后才停旧端口并落盘；失败保留原样。
func (d *Daemon) ChangePort(newPort int) error {
	if newPort < 1 || newPort > 65535 {
		return errInvalidPort
	}

	d.mu.Lock()
	defer d.mu.Unlock()

	if newPort == d.listenPort {
		return nil
	}

	guarded := d.buildSinkLocked()
	candidate := ws.NewServer(
		d.cfg.ListenHost, newPort, d.cfg.Path,
		d.pairingKey, d.sealer, guarded, d.log,
		func(hasAuthedPeer bool) { d.onPeerPresenceChanged(hasAuthedPeer) },
	)
	if err := candidate.Start(); err != nil {
		return err
	}

	if d.server != nil {
		d.server.Stop(context.Background())
	}
	d.server = candidate
	d.listenPort = newPort
	SavePort(newPort, "") // 落盘，下次启动沿用。

	if d.beacon != nil {
		d.beacon.Stop()
	}
	d.startBeaconLocked()
	return nil
}

// ClearHistory 同时清空内存与磁盘历史；返回是否成功。
func (d *Daemon) ClearHistory() bool {
	return d.history.Clear()
}

// entries 当前历史（最新在前），快照截取最近 historyPreview 条。
func (d *Daemon) entries() []*proto.Envelope {
	all := d.history.Entries()
	if len(all) > historyPreview {
		all = all[:historyPreview]
	}
	return all
}

// Recopy 按 id 找到历史条目并重新复制（剪贴板被覆盖后的兜底）。
func (d *Daemon) Recopy(id string) error {
	for _, e := range d.history.Entries() {
		if e.Id == id {
			d.clipboard.Deliver(e)
			return nil
		}
	}
	return errors.New("历史条目不存在")
}

// SetAutoStart 写/删 HKCU Run 键。
func (d *Daemon) SetAutoStart(enabled bool) {
	setAutoStart(enabled, executablePath(), d.log)
}

// SetTrayResident 落盘并更新内存状态。
func (d *Daemon) SetTrayResident(enabled bool) {
	d.stateMu.Lock()
	d.trayResident = enabled
	d.stateMu.Unlock()
	SaveTrayResident(enabled, "")
}

// ─── ipc.Backend ─────────────────────────────────────────

// Snapshot 供 UI 轮询的只读快照。
func (d *Daemon) Snapshot() ipc.Snapshot {
	d.stateMu.RLock()
	trayResident := d.trayResident
	d.stateMu.RUnlock()

	d.mu.Lock()
	listen := fmt.Sprintf("%s:%d%s", d.cfg.ListenHost, d.listenPort, d.cfg.Path)
	port := d.listenPort
	pairingKey := d.pairingKey
	var online bool
	if d.server != nil {
		online = d.server.HasAuthedPeer()
	}
	d.mu.Unlock()

	var uptime int64
	if t := d.startedAt.Load(); t != 0 {
		uptime = time.Now().Unix() - t
	}

	return ipc.Snapshot{
		Listen:        listen,
		Port:          port,
		PairingKey:    pairingKey,
		AutoStart:     isAutoStartEnabled(),
		TrayResident:  trayResident,
		Online:        online,
		UptimeSeconds: uptime,
		Entries:       d.entries(),
	}
}

// Shutdown 触发 daemon 退出（UI 关窗且 trayResident 关闭时调用）。
func (d *Daemon) Shutdown() {
	if d.shutdown != nil {
		d.shutdown()
	}
}

// Run 启动托盘 + IPC，阻塞至退出（托盘「退出」或 IPC shutdown）。
func (d *Daemon) Run() {
	done := make(chan struct{})
	var once sync.Once
	cleanup := func() {
		once.Do(func() {
			d.Stop()
			close(done)
		})
	}
	d.shutdown = cleanup

	// IPC：随机端口 + 随机 token，写入 ipc.txt 供 UI 发现。
	token := randomHex(16)
	ipcSrv := ipc.NewServer(d, token, d.log)
	d.mu.Lock()
	d.ipcSrv = ipcSrv
	d.mu.Unlock()

	port, err := ipcSrv.Start()
	if err != nil {
		d.log("ipc: " + err.Error())
		cleanup()
		return
	}
	if err := writeIpcFile(port, token); err != nil {
		d.log("ipc: " + err.Error())
		cleanup()
		return
	}

	exe := executablePath()
	var tray *Tray
	tray = NewTray(TrayCallbacks{
		OnShowWindow:      d.launchUI,
		IsAutoStart:       isAutoStartEnabled,
		OnToggleAutoStart: func(enabled bool) { setAutoStart(enabled, exe, d.log) },
		OnExit:            func() { tray.Exit(); cleanup() },
	}, d.log)
	// 落地事件同时通知托盘气泡与 UI。
	d.listenLanded(func(seq int64) { tray.NotifyLanded(seq) })
	d.listenLanded(func(seq int64) { ipcSrv.NotifyLanded(seq) })

	go tray.Start()
	// 启动即拉起 UI，保留「双击见窗」体验；关窗后只剩本守护进程常驻托盘。
	d.launchUI()

	<-done
	tray.Exit()
}

// ShowWindow 托盘点击/重复启动时拉起 UI；已有 UI 在跑则跳过，避免开出多个窗口。
func (d *Daemon) ShowWindow() { d.launchUI() }

// launchUI 启动 UI 进程（与 daemon 同目录的 WinPingUI.exe），退出后可再次拉起。
func (d *Daemon) launchUI() {
	d.uiMu.Lock()
	if d.uiAlive {
		d.uiMu.Unlock()
		return
	}
	exe, err := os.Executable()
	if err != nil {
		d.uiMu.Unlock()
		d.log("ui: " + err.Error())
		return
	}
	ui := filepath.Join(filepath.Dir(exe), "WinPingUI.exe")
	cmd := exec.Command(ui)
	cmd.Dir = filepath.Dir(exe)
	if err := cmd.Start(); err != nil {
		d.uiMu.Unlock()
		d.log("ui: 启动 UI 失败：" + err.Error())
		return
	}
	d.uiAlive = true
	d.uiMu.Unlock()
	d.log("ui: 已启动 " + ui)

	// UI 最小化/关窗即退出进程，这里同步复位，托盘下次点击才能再拉起。
	go func() {
		_ = cmd.Wait()
		d.uiMu.Lock()
		d.uiAlive = false
		d.uiMu.Unlock()
	}()
}

// listenLanded 注册一个落地回调（多订阅）。
func (d *Daemon) listenLanded(fn func(int64)) {
	d.landedMu.Lock()
	d.landedFn = append(d.landedFn, fn)
	d.landedMu.Unlock()
}

func (d *Daemon) fireLanded(seq int64) {
	d.landedMu.RLock()
	fns := make([]func(int64), len(d.landedFn))
	copy(fns, d.landedFn)
	d.landedMu.RUnlock()
	for _, fn := range fns {
		fn(seq)
	}
}

func (d *Daemon) buildSinkLocked() sink.Sink {
	composite := sink.NewCompositeSink([]sink.Sink{d.clipboard, d.history}, d.log)
	ids := make([]string, 0)
	for _, e := range d.history.Entries() {
		ids = append(ids, e.Id)
	}
	guarded := sink.NewDuplicateGuardSink(composite, ids, 1024, d.log)
	return &landedSink{delegate: guarded, onLanded: d.fireLanded}
}

func (d *Daemon) startBeaconLocked() {
	if !d.cfg.EnableBeacon {
		return
	}
	b := proto.Beacon{App: proto.AppID, Host: d.cfg.ListenHost, Port: d.listenPort, Path: d.cfg.Path}
	payload, err := proto.EncodeBeacon(b)
	if err != nil {
		d.log("discovery: " + err.Error())
		return
	}
	d.beacon = NewBeacon(d.cfg.BeaconPort, payload, beaconsQuick, d.log)
	d.beacon.Start(beaconsQuick)
}

// onPeerPresenceChanged 低占用：对端离开后信标放慢，减少无谓网络收发。
func (d *Daemon) onPeerPresenceChanged(hasPeer bool) {
	d.mu.Lock()
	b := d.beacon
	d.mu.Unlock()
	if b == nil {
		return
	}
	if hasPeer {
		b.SetIntervalMs(beaconsQuick)
	} else {
		b.SetIntervalMs(beaconsSlow)
	}
}

// ─── ipc.txt 落盘与清理 ─────────────────────────────────
func writeIpcFile(port int, token string) error {
	p := DefaultIpcPath()
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		return err
	}
	return os.WriteFile(p, []byte(fmt.Sprintf("%d\n%s", port, token)), 0o600)
}

func (d *Daemon) removeIpcFile() {
	_ = os.Remove(DefaultIpcPath())
}

func randomHex(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

var errInvalidPort = &portError{"端口需在 1–65535 之间"}

type portError struct{ reason string }

func (e *portError) Error() string { return e.reason }
