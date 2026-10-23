// Package ws 是局域网 WebSocket 入站服务端：收帧 → 落地 Sink → 回 ACK。
package ws

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"fmt"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/coder/websocket"

	"winping/daemon/internal/crypto"
	"winping/daemon/internal/proto"
	"winping/daemon/internal/sink"
)

// maxFrameChars = MAX_BODY_LENGTH × 最坏转义膨胀 + 信封开销。
const maxFrameChars = proto.MaxBodyLength*6 + 512

type session struct {
	authed bool
}

// Server 显式 net.Listen 绑定，端口占用时立刻可见。
type Server struct {
	host string
	port int
	path string
	sink sink.Sink
	log  func(string)

	// 鉴权摘要与解封密钥需原子一起换（刷新密钥）。
	mu             sync.Mutex
	sealer         *crypto.Sealer
	expectedDigest [32]byte

	authedPeers           int32
	onPeerPresenceChanged func(bool)

	ln      net.Listener
	httpSrv *http.Server
}

// NewServer 组装服务端；sealer 必传（不允许明文模式启动）。
func NewServer(
	host string,
	port int,
	path string,
	pairingKey string,
	sealer *crypto.Sealer,
	sink sink.Sink,
	log func(string),
	onPeerPresenceChanged func(bool),
) *Server {
	if log == nil {
		log = func(string) {}
	}
	if onPeerPresenceChanged == nil {
		onPeerPresenceChanged = func(bool) {}
	}
	s := &Server{
		host:                  host,
		port:                  port,
		path:                  path,
		sink:                  sink,
		log:                   log,
		sealer:                sealer,
		expectedDigest:        sha256.Sum256([]byte(pairingKey)),
		onPeerPresenceChanged: onPeerPresenceChanged,
	}
	return s
}

// UpdatePairingKey 运行中换密钥，只对后续握手生效。
func (s *Server) UpdatePairingKey(newKey string, newSealer *crypto.Sealer) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.expectedDigest = sha256.Sum256([]byte(newKey))
	s.sealer = newSealer
}

// HasAuthedPeer 是否有已鉴权连接。
func (s *Server) HasAuthedPeer() bool { return atomic.LoadInt32(&s.authedPeers) > 0 }

// Addr 返回到监听地址（端口为 0 时测试用，返回系统分配的随机端口）。
func (s *Server) Addr() net.Addr {
	if s.ln == nil {
		return nil
	}
	return s.ln.Addr()
}

// Start 绑定并启动。端口占用等绑定失败直接返回错误，不静默降级。
func (s *Server) Start() error {
	ln, err := net.Listen("tcp", fmt.Sprintf("%s:%d", s.host, s.port))
	if err != nil {
		return err
	}
	s.ln = ln

	mux := http.NewServeMux()
	mux.HandleFunc(s.path, s.handleWS)
	s.httpSrv = &http.Server{Handler: mux}
	go func() {
		s.log(fmt.Sprintf("transport/lan: listening on %s:%d%s", s.host, s.port, s.path))
		s.httpSrv.Serve(ln)
	}()
	return nil
}

// Stop 关闭监听（等待在途连接结束）。
func (s *Server) Stop(ctx context.Context) {
	if s.httpSrv != nil {
		_ = s.httpSrv.Shutdown(ctx)
	}
}

func (s *Server) handleWS(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path != s.path {
		s.log("transport/lan: rejected path " + r.URL.Path)
		http.NotFound(w, r)
		return
	}

	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		// 局域网自用，跳过 origin 校验。
		InsecureSkipVerify: true,
	})
	if err != nil {
		return
	}
	defer conn.Close(websocket.StatusNormalClosure, "")

	conn.SetReadLimit(maxFrameChars)

	sess := &session{}
	ctx := r.Context()
	for {
		typ, msg, err := conn.Read(ctx)
		if err != nil {
			break
		}
		if typ != websocket.MessageText {
			continue
		}
		s.handleMessage(conn, ctx, sess, msg)
	}

	if sess.authed {
		s.peerLeft()
	}
}

func (s *Server) handleMessage(conn *websocket.Conn, ctx context.Context, sess *session, msg []byte) {
	frame, err := proto.DecodeFrame(msg)
	if err != nil {
		s.log("transport/lan: bad frame: " + err.Error())
		return
	}

	switch frame.Type {
	case proto.TypeAuth:
		s.handleAuth(conn, ctx, sess, frame.Auth)
	case proto.TypeSms:
		s.handleSms(conn, ctx, sess, frame.Sms)
	default:
		// 未知帧类型直接忽略（向前兼容）。
	}
}

func (s *Server) handleAuth(conn *websocket.Conn, ctx context.Context, sess *session, auth *proto.AuthFrame) {
	if !s.authorize(auth.Key) {
		s.log("transport/lan: auth failed")
		b, _ := proto.EncodeAuthErr("pairing key rejected")
		s.send(conn, ctx, b)
		conn.Close(websocket.StatusNormalClosure, "")
		return
	}
	if !sess.authed {
		sess.authed = true
		s.peerJoined()
	}
	b, _ := proto.EncodeAuthOk(s.newSessionId())
	s.send(conn, ctx, b)
	s.log("transport/lan: device " + auth.DeviceId + " authenticated")
}

func (s *Server) handleSms(conn *websocket.Conn, ctx context.Context, sess *session, sms *proto.SmsFrame) {
	if !sess.authed {
		conn.Close(websocket.StatusNormalClosure, "")
		return
	}

	env := sms.Envelope
	if err := s.unseal(env); err != nil {
		s.log("transport/lan: unseal failed: " + err.Error())
		b, _ := proto.EncodeAck(env.Id, false, "")
		s.send(conn, ctx, b)
		return
	}

	// 只收验证码短信：无码消息不落地、不进历史，但回 ACK 让手机出队（旧版手机也适用）。
	if env.Code == nil || strings.TrimSpace(*env.Code) == "" {
		s.log(fmt.Sprintf("transport/lan: dropped non-code sms seq=%d from=%s", env.Seq, maskSender(env.From)))
		b, _ := proto.EncodeAck(env.Id, true, "")
		s.send(conn, ctx, b)
		return
	}

	result := s.safeDeliver(env)
	if result.OK() {
		s.log(
			fmt.Sprintf("transport/lan: seq=%d route=%s from=%s code=%s body=%dch mode=%s",
				env.Seq, env.Route, maskSender(env.From), describeCode(env.Code), len(env.Body), result.Mode,
			),
		)
	} else {
		s.log("transport/lan: deliver failed: " + result.Error)
	}

	b, _ := proto.EncodeAck(env.Id, result.OK(), result.Mode)
	s.send(conn, ctx, b)
}

// unseal 解封 sealed 并回填 body/code；v1 明文原样通过。
func (s *Server) unseal(e *proto.Envelope) error {
	s.mu.Lock()
	sealer := s.sealer
	s.mu.Unlock()

	if e.Sealed == nil {
		return nil
	}
	code, body, err := sealer.Open(*e.Sealed)
	if err != nil {
		return err
	}
	e.Body = body
	e.Code = code
	e.Sealed = nil
	return nil
}

// safeDeliver 兜底落地 panic，避免带崩连接处理。
func (s *Server) safeDeliver(e *proto.Envelope) (result sink.LandResult) {
	defer func() {
		if rec := recover(); rec != nil {
			result = sink.LandResult{Error: "deliver failed"}
		}
	}()
	return s.sink.Deliver(e)
}

// authorize 常数时间比较摘要，避免时序侧信道。
func (s *Server) authorize(key string) bool {
	s.mu.Lock()
	expected := s.expectedDigest
	s.mu.Unlock()
	candidate := sha256.Sum256([]byte(key))
	return subtle.ConstantTimeCompare(expected[:], candidate[:]) == 1
}

func (s *Server) send(conn *websocket.Conn, ctx context.Context, data []byte) {
	if err := conn.Write(ctx, websocket.MessageText, data); err != nil {
		s.log("transport/lan: write failed: " + err.Error())
	}
}

func (s *Server) newSessionId() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func (s *Server) peerJoined() {
	if atomic.AddInt32(&s.authedPeers, 1) == 1 {
		s.onPeerPresenceChanged(true)
	}
}

func (s *Server) peerLeft() {
	for {
		v := atomic.LoadInt32(&s.authedPeers)
		if v == 0 {
			return
		}
		if atomic.CompareAndSwapInt32(&s.authedPeers, v, v-1) {
			if v-1 == 0 {
				s.onPeerPresenceChanged(false)
			}
			return
		}
	}
}

func maskSender(from string) string {
	r := []rune(from)
	if len(r) <= 4 {
		return strings.Repeat("*", 4)
	}
	return strings.Repeat("*", len(r)-4) + string(r[len(r)-4:])
}

func describeCode(code *string) string {
	if code == nil || *code == "" {
		return "-"
	}
	return fmt.Sprintf("%dd", len(*code))
}
