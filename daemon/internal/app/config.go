// Package app 是桌面守护进程的组装层：配置、密钥、单实例、信标、托盘与主流程。
package app

import (
	"crypto/rand"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"winping/daemon/internal/proto"
)

const (
	// DefaultHost 同时监听 IPv4 与 IPv6；不再只绑 IPv4 通配地址。
	DefaultHost = ""

	keyFile            = "pairing-key.txt"
	keyLength          = 8
	trayResidentFile   = "tray-resident.txt"
	portFile           = "port.txt"
	maxConnectionsFile = "max-connections.txt"
	ipcFile            = "ipc.txt"

	// keyAlphabet 剔除 0/O/1/I/L，长度 32（256 的约数，取模无偏差）。
	keyAlphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
)

// Config 桌面端配置项。
type Config struct {
	ListenHost    string
	ListenPort    int
	Path          string
	PairingKey    string
	ClipboardMode string
	HistoryPath   string
	HistoryLimit  int
	EnableBeacon  bool
	BeaconPort    int
	// MaxConnections 同时在线连接上限（含未鉴权），界面可调）。
	MaxConnections int
	// AutoStart 本次由开机自启拉起（-autostart）：静默启动，不拉起 UI、不弹错误对话框。
	AutoStart bool
}

// DefaultMaxConnections 默认连接上限：多台手机与重连重叠都留有余量。
const DefaultMaxConnections = 8

// DefaultConfig 协议默认配置。
func DefaultConfig() Config {
	return Config{
		ListenHost:     DefaultHost,
		ListenPort:     proto.Port,
		Path:           proto.Path,
		ClipboardMode:  "CODE",
		HistoryPath:    DefaultHistoryPath(),
		HistoryLimit:   300,
		EnableBeacon:   true,
		BeaconPort:     proto.BeaconPort,
		MaxConnections: DefaultMaxConnections,
	}
}

func homeDir() string {
	h, err := os.UserHomeDir()
	if err != nil {
		return "."
	}
	return h
}

func appDir() string { return filepath.Join(homeDir(), proto.AppDir) }

func DefaultHistoryPath() string      { return filepath.Join(appDir(), proto.HistoryFile) }
func DefaultKeyPath() string          { return filepath.Join(appDir(), keyFile) }
func DefaultTrayResidentPath() string { return filepath.Join(appDir(), trayResidentFile) }
func DefaultPortPath() string         { return filepath.Join(appDir(), portFile) }
func DefaultMaxConnectionsPath() string {
	return filepath.Join(appDir(), maxConnectionsFile)
}
func DefaultIpcPath() string { return filepath.Join(appDir(), ipcFile) }

// LoadPort 读取上次保存的端口；文件无效返回 0（由调用方回退默认端口）。
func LoadPort(path string) int {
	if path == "" {
		path = DefaultPortPath()
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return 0
	}
	p, err := strconv.Atoi(strings.TrimSpace(string(b)))
	if err != nil || p < 1 || p > 65535 {
		return 0
	}
	return p
}

// SavePort 尽力落盘、失败不报错。
func SavePort(port int, path string) {
	if port < 1 || port > 65535 {
		return
	}
	if path == "" {
		path = DefaultPortPath()
	}
	_ = os.MkdirAll(filepath.Dir(path), 0o755)
	_ = os.WriteFile(path, []byte(strconv.Itoa(port)), 0o644)
}

// LoadMaxConnections 读取上次保存的连接上限；文件无效返回 0（由调用方回退默认值）。
func LoadMaxConnections(path string) int {
	if path == "" {
		path = DefaultMaxConnectionsPath()
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return 0
	}
	n, err := strconv.Atoi(strings.TrimSpace(string(b)))
	if err != nil || n < 1 {
		return 0
	}
	return n
}

// SaveMaxConnections 尽力落盘、失败不报错。
func SaveMaxConnections(n int, path string) {
	if n < 1 {
		return
	}
	if path == "" {
		path = DefaultMaxConnectionsPath()
	}
	_ = os.MkdirAll(filepath.Dir(path), 0o755)
	_ = os.WriteFile(path, []byte(strconv.Itoa(n)), 0o644)
}

// LoadTrayResident 托盘常驻偏好：默认开；文件不存在/读不出也按默认。
func LoadTrayResident(path string) bool {
	if path == "" {
		path = DefaultTrayResidentPath()
	}
	b, err := os.ReadFile(path)
	if err != nil {
		return true
	}
	return strings.TrimSpace(string(b)) != "false"
}

// SaveTrayResident 尽力落盘。
func SaveTrayResident(enabled bool, path string) {
	if path == "" {
		path = DefaultTrayResidentPath()
	}
	_ = os.MkdirAll(filepath.Dir(path), 0o755)
	_ = os.WriteFile(path, []byte(strconv.FormatBool(enabled)), 0o644)
}

// ResolvePairingKey 解析本次生效的配对密钥并统一落盘形成单一真源。
func ResolvePairingKey(explicit string, path string) string {
	if path == "" {
		path = DefaultKeyPath()
	}
	if explicit == "" {
		return loadOrCreatePairingKey(path)
	}
	if readPersistedKey(path) != explicit {
		persistKey(path, explicit)
	}
	return explicit
}

func loadOrCreatePairingKey(path string) string {
	if k := readPersistedKey(path); k != "" {
		return k
	}
	k := generatePairingKey()
	persistKey(path, k)
	return k
}

func readPersistedKey(path string) string {
	b, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

func persistKey(path, key string) {
	_ = os.MkdirAll(filepath.Dir(path), 0o755)
	_ = os.WriteFile(path, []byte(key), 0o644)
}

func generatePairingKey() string {
	buf := make([]byte, keyLength)
	var b [1]byte
	for i := range buf {
		_, _ = rand.Read(b[:])
		buf[i] = keyAlphabet[int(b[0])%len(keyAlphabet)]
	}
	return string(buf)
}

// NewPairingKey 生成新密钥并立即落盘（刷新密钥用）。
func NewPairingKey() string {
	return ResolvePairingKey(generatePairingKey(), DefaultKeyPath())
}
