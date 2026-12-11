// Package ipc 是本机 UI ↔ 守护进程的通信通道（localhost TCP + JSON 行）。
package ipc

import (
	"bufio"
	"encoding/json"
	"errors"
	"net"
	"sync"

	"winping/daemon/internal/proto"
)

// Snapshot 是 UI 展示用的状态快照，字段与 UI 侧 IpcSnapshot 对齐。
type Snapshot struct {
	Listen         string            `json:"listen"`
	Port           int               `json:"port"`
	MaxConnections int               `json:"maxConnections"`
	PairingKey     string            `json:"pairingKey"`
	AutoStart      bool              `json:"autoStart"`
	TrayResident   bool              `json:"trayResident"`
	Online         bool              `json:"online"`
	UptimeSeconds  int64             `json:"uptimeSeconds"`
	Entries        []*proto.Envelope `json:"entries"`
}

// Backend 是 IPC 服务要回调的 daemon 能力集。
type Backend interface {
	Snapshot() Snapshot
	RefreshPairingKey() string
	ChangePort(int) error
	SetMaxConnections(int) error
	ClearHistory() bool
	Recopy(id string) error
	SetAutoStart(bool)
	SetTrayResident(bool)
	ShowWindow()
	Shutdown()
}

// request 是 UI → daemon 的一行 JSON。
type request struct {
	Token          string `json:"token"`
	Cmd            string `json:"cmd"`
	Port           int    `json:"port,omitempty"`
	MaxConnections int    `json:"maxConnections,omitempty"`
	Enabled        *bool  `json:"enabled,omitempty"`
	Id             string `json:"id,omitempty"`
}

// Server 监听 127.0.0.1 随机端口，端口与 token 由宿主落盘供 UI 发现。
type Server struct {
	backend Backend
	log     func(string)
	token   string

	ln net.Listener

	mu      sync.Mutex
	clients map[*client]struct{}
}

func NewServer(backend Backend, token string, log func(string)) *Server {
	if log == nil {
		log = func(string) {}
	}
	return &Server{
		backend: backend,
		log:     log,
		token:   token,
		clients: make(map[*client]struct{}),
	}
}

// Start 绑定 127.0.0.1 随机端口；返回实际端口（写 ipc.txt）。
func (s *Server) Start() (int, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	s.ln = ln
	go s.acceptLoop()
	return ln.Addr().(*net.TCPAddr).Port, nil
}

// Stop 关闭监听与所有连接。
func (s *Server) Stop() {
	if s.ln != nil {
		s.ln.Close()
	}
	s.mu.Lock()
	for c := range s.clients {
		c.close()
	}
	s.clients = make(map[*client]struct{})
	s.mu.Unlock()
}

// NotifyLanded 落地事件推给所有已连接的 UI。
func (s *Server) NotifyLanded(seq int64) {
	s.mu.Lock()
	clients := make([]*client, 0, len(s.clients))
	for c := range s.clients {
		clients = append(clients, c)
	}
	s.mu.Unlock()

	for _, c := range clients {
		c.push(map[string]any{"event": "landed", "seq": seq})
	}
}

func (s *Server) acceptLoop() {
	for {
		conn, err := s.ln.Accept()
		if err != nil {
			return
		}
		c := &client{conn: conn, srv: s}
		s.mu.Lock()
		s.clients[c] = struct{}{}
		s.mu.Unlock()
		go c.serve()
	}
}

type client struct {
	conn net.Conn
	srv  *Server

	writeMu sync.Mutex
}

func (c *client) close() {
	c.conn.Close()
}

func (c *client) serve() {
	defer func() {
		c.srv.mu.Lock()
		delete(c.srv.clients, c)
		c.srv.mu.Unlock()
		c.conn.Close()
	}()

	sc := bufio.NewScanner(c.conn)
	sc.Buffer(make([]byte, 64*1024), 8*1024*1024)
	for sc.Scan() {
		line := sc.Bytes()
		var req request
		if err := json.Unmarshal(line, &req); err != nil {
			c.reply(false, "bad request: "+err.Error(), nil)
			continue
		}
		// token 不符直接断开，避免本机其他进程冒用。
		if req.Token != c.srv.token {
			c.reply(false, "forbidden", nil)
			c.conn.Close()
			return
		}
		c.dispatch(req)
	}
}

func (c *client) dispatch(req request) {
	b := c.srv.backend
	switch req.Cmd {
	case "snapshot":
		snap := b.Snapshot()
		c.reply(true, "", &snap)
	case "refresh_key":
		key := b.RefreshPairingKey()
		c.reply(true, "", map[string]any{"pairingKey": key})
	case "change_port":
		if err := b.ChangePort(req.Port); err != nil {
			c.reply(false, err.Error(), nil)
			return
		}
		c.reply(true, "", nil)
	case "change_max_connections":
		if err := b.SetMaxConnections(req.MaxConnections); err != nil {
			c.reply(false, err.Error(), nil)
			return
		}
		c.reply(true, "", nil)
	case "clear_history":
		if !b.ClearHistory() {
			c.reply(false, "清空历史失败", nil)
			return
		}
		c.reply(true, "", nil)
	case "recopy":
		if err := b.Recopy(req.Id); err != nil {
			c.reply(false, err.Error(), nil)
			return
		}
		c.reply(true, "", nil)
	case "set_autostart":
		if req.Enabled != nil {
			b.SetAutoStart(*req.Enabled)
		}
		c.reply(true, "", nil)
	case "set_tray_resident":
		if req.Enabled != nil {
			b.SetTrayResident(*req.Enabled)
		}
		c.reply(true, "", nil)
	case "show":
		b.ShowWindow()
		c.reply(true, "", nil)
	case "shutdown":
		c.reply(true, "", nil)
		b.Shutdown()
	default:
		c.reply(false, "unknown cmd: "+req.Cmd, nil)
	}
}

type response struct {
	OK       bool            `json:"ok"`
	Error    string          `json:"error,omitempty"`
	Snapshot *Snapshot       `json:"snapshot,omitempty"`
	Data     json.RawMessage `json:"data,omitempty"`
}

func (c *client) reply(ok bool, errMsg string, data any) {
	resp := response{OK: ok, Error: errMsg}
	if data != nil {
		if raw, e := json.Marshal(data); e == nil {
			resp.Data = raw
		}
	}
	c.push(resp)
}

// push 线程安全地写一行 JSON。
func (c *client) push(v any) {
	b, err := json.Marshal(v)
	if err != nil {
		return
	}
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	c.conn.Write(append(b, '\n'))
}

// ErrNotConfigured 表示 IPC 服务尚未启动。
var ErrNotConfigured = errors.New("ipc not configured")
