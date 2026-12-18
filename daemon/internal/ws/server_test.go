package ws

import (
	"context"
	"encoding/json"
	"fmt"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"winping/daemon/internal/crypto"
	"winping/daemon/internal/proto"
	"winping/daemon/internal/sink"
)

const testKey = "test-pairing-key"

// memSink 内存落地器：测试里抓取解封后的明文信封，不碰剪贴板/磁盘。
type memSink struct {
	mu        sync.Mutex
	envelopes []*proto.Envelope
}

func (m *memSink) Name() string { return "mem" }

func (m *memSink) Deliver(e *proto.Envelope) sink.LandResult {
	m.mu.Lock()
	defer m.mu.Unlock()
	// 拷贝一份：daemon 后续会复用同一指针。
	cp := *e
	m.envelopes = append(m.envelopes, &cp)
	return sink.LandResult{Copied: true, Mode: "CODE"}
}

func (m *memSink) last() *proto.Envelope {
	m.mu.Lock()
	defer m.mu.Unlock()
	if len(m.envelopes) == 0 {
		return nil
	}
	return m.envelopes[len(m.envelopes)-1]
}

func startTestServer(t *testing.T) (*Server, *memSink) {
	t.Helper()
	return startTestServerWithLimit(t, 8)
}

func startTestServerWithLimit(t *testing.T, maxConnections int) (*Server, *memSink) {
	t.Helper()
	sealer, err := crypto.NewSealer(testKey)
	if err != nil {
		t.Fatalf("NewSealer: %v", err)
	}
	mem := &memSink{}
	srv := NewServer("127.0.0.1", 0, proto.Path, maxConnections, testKey, sealer, mem, nil, nil)
	if err := srv.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}
	t.Cleanup(func() {
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		srv.Stop(ctx)
	})
	return srv, mem
}

func dialTestConn(t *testing.T, addr string) *websocket.Conn {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	endpoint := (&url.URL{Scheme: "ws", Host: addr, Path: proto.Path}).String()
	conn, _, err := websocket.Dial(ctx, endpoint, nil)
	if err != nil {
		t.Fatalf("Dial: %v", err)
	}
	t.Cleanup(func() { conn.Close(websocket.StatusNormalClosure, "") })
	return conn
}

func writeText(t *testing.T, conn *websocket.Conn, s string) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if err := conn.Write(ctx, websocket.MessageText, []byte(s)); err != nil {
		t.Fatalf("Write: %v", err)
	}
}

func readText(t *testing.T, conn *websocket.Conn) []byte {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	typ, msg, err := conn.Read(ctx)
	if err != nil {
		t.Fatalf("Read: %v", err)
	}
	if typ != websocket.MessageText {
		t.Fatalf("expected text frame, got %v", typ)
	}
	return msg
}

func readFrameType(t *testing.T, conn *websocket.Conn) map[string]any {
	t.Helper()
	raw := readText(t, conn)
	var m map[string]any
	if err := json.Unmarshal(raw, &m); err != nil {
		t.Fatalf("decode frame %q: %v", raw, err)
	}
	return m
}

func sealedSmsFrame(t *testing.T, sealer *crypto.Sealer, id, code, body string) []byte {
	t.Helper()
	var codePtr *string
	if code != "" {
		codePtr = &code
	}
	sealed, err := sealer.Seal(codePtr, body)
	if err != nil {
		t.Fatalf("Seal: %v", err)
	}
	env := &proto.Envelope{
		V:        proto.Version,
		Id:       id,
		DeviceId: "phone-1",
		Seq:      1,
		SentAt:   time.Now().UnixMilli(),
		From:     "10086",
		Body:     "",
		Code:     nil,
		Route:    proto.RouteLan,
		Sealed:   &sealed,
	}
	envJSON, err := json.Marshal(env)
	if err != nil {
		t.Fatalf("marshal envelope: %v", err)
	}
	return []byte(fmt.Sprintf(`{"type":"sms","envelope":%s}`, envJSON))
}

func TestAuthenticateCorrectKey(t *testing.T) {
	srv, _ := startTestServer(t)
	conn := dialTestConn(t, srv.Addr().String())

	writeText(t, conn, `{"type":"auth","key":"`+testKey+`","deviceId":"phone-1"}`)
	f := readFrameType(t, conn)
	if f["type"] != proto.TypeAuthOk {
		t.Fatalf("expected auth_ok, got %v", f)
	}
	if _, ok := f["session"].(string); !ok || f["session"] == "" {
		t.Fatalf("auth_ok missing session, got %v", f)
	}
	if !srv.HasAuthedPeer() {
		t.Fatal("expected HasAuthedPeer true after auth")
	}
}

func TestAuthenticateWrongKey(t *testing.T) {
	srv, _ := startTestServer(t)
	conn := dialTestConn(t, srv.Addr().String())

	writeText(t, conn, `{"type":"auth","key":"wrong-key","deviceId":"phone-1"}`)
	f := readFrameType(t, conn)
	if f["type"] != proto.TypeAuthErr {
		t.Fatalf("expected auth_err, got %v", f)
	}
	if srv.HasAuthedPeer() {
		t.Fatal("expected no authed peer after rejected auth")
	}
}

func TestSmsWithoutCodeIsDropped(t *testing.T) {
	srv, mem := startTestServer(t)
	conn := dialTestConn(t, srv.Addr().String())

	writeText(t, conn, `{"type":"auth","key":"`+testKey+`","deviceId":"phone-1"}`)
	if f := readFrameType(t, conn); f["type"] != proto.TypeAuthOk {
		t.Fatalf("expected auth_ok, got %v", f)
	}

	sealer, err := crypto.NewSealer(testKey)
	if err != nil {
		t.Fatalf("NewSealer: %v", err)
	}
	// 无码短信（通知/营销）：不落地，但必须回 ACK，否则旧手机重试堵住队列。
	writeText(t, conn, string(sealedSmsFrame(t, sealer, "msg-2", "", "【某局】政府出资买保险，详情咨询村（居）委会。")))
	f := readFrameType(t, conn)
	if f["type"] != proto.TypeAck {
		t.Fatalf("expected ack, got %v", f)
	}
	if f["stored"] != true {
		t.Fatalf("expected stored=true so phone dequeues, got %v", f)
	}
	if got := mem.last(); got != nil {
		t.Fatalf("non-code sms should not reach sink, got %+v", got)
	}
}

func TestSmsSealedRoundTrip(t *testing.T) {
	srv, mem := startTestServer(t)
	conn := dialTestConn(t, srv.Addr().String())

	writeText(t, conn, `{"type":"auth","key":"`+testKey+`","deviceId":"phone-1"}`)
	if f := readFrameType(t, conn); f["type"] != proto.TypeAuthOk {
		t.Fatalf("expected auth_ok, got %v", f)
	}

	sealer, err := crypto.NewSealer(testKey)
	if err != nil {
		t.Fatalf("NewSealer: %v", err)
	}
	writeText(t, conn, string(sealedSmsFrame(t, sealer, "msg-1", "123456", "your code")))
	f := readFrameType(t, conn)
	if f["type"] != proto.TypeAck {
		t.Fatalf("expected ack, got %v", f)
	}
	if f["stored"] != true {
		t.Fatalf("expected stored=true, got %v", f)
	}
	if f["id"] != "msg-1" {
		t.Fatalf("expected id=msg-1, got %v", f)
	}

	got := mem.last()
	if got == nil {
		t.Fatal("sink received nothing")
	}
	if got.Code == nil || *got.Code != "123456" {
		t.Fatalf("expected code 123456, got %v", got.Code)
	}
	if got.Body != "your code" {
		t.Fatalf("expected body 'your code', got %q", got.Body)
	}
	if got.Sealed != nil {
		t.Fatalf("expected decrypted envelope to clear sealed, got %v", *got.Sealed)
	}
}

type failingSink struct{ copied bool }

func (f failingSink) Name() string { return "clipboard" }
func (f failingSink) Deliver(*proto.Envelope) sink.LandResult {
	if f.copied {
		return sink.LandResult{Copied: true, Mode: "CODE"}
	}
	return sink.LandResult{Error: "clipboard occupied"}
}

func TestClipboardFailureIsRetryableAndDoesNotStore(t *testing.T) {
	sealer, err := crypto.NewSealer(testKey)
	if err != nil {
		t.Fatal(err)
	}
	srv := NewServer("127.0.0.1", 0, proto.Path, 8, testKey, sealer, failingSink{}, nil, nil)
	if err := srv.Start(); err != nil {
		t.Fatal(err)
	}
	defer srv.Stop(context.Background())
	conn := dialTestConn(t, srv.Addr().String())
	writeText(t, conn, `{"type":"auth","key":"`+testKey+`","deviceId":"phone-1"}`)
	readFrameType(t, conn)
	writeText(t, conn, string(sealedSmsFrame(t, sealer, "msg-copy", "123456", "test message")))
	f := readFrameType(t, conn)
	if f["stored"] != false || f["retryable"] != true {
		t.Fatalf("clipboard failure must be retryable and not stored: %v", f)
	}
}

// TestSmsInvalidEnvelopeIsRejected 非法 wire 字段必须回 stored=false 且不落地。
func TestSmsInvalidEnvelopeIsRejected(t *testing.T) {
	cases := []struct {
		name string
		env  string
	}{
		{"bad version", `{"v":3,"id":"m-1","deviceId":"d","seq":1,"sentAt":1,"from":"10086","body":"x","code":"1","route":"lan"}`},
		{"blank id", `{"v":2,"id":"  ","deviceId":"d","seq":1,"sentAt":1,"from":"10086","body":"x","code":"1","route":"lan"}`},
		{"bad seq", `{"v":2,"id":"m-1","deviceId":"d","seq":0,"sentAt":1,"from":"10086","body":"x","code":"1","route":"lan"}`},
		{"bad route", `{"v":2,"id":"m-1","deviceId":"d","seq":1,"sentAt":1,"from":"10086","body":"x","code":"1","route":"warp"}`},
		{"body too long", `{"v":1,"id":"m-1","deviceId":"d","seq":1,"sentAt":1,"from":"10086","body":"` + strings.Repeat("a", 4097) + `","code":"1","route":"lan"}`},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			srv, mem := startTestServer(t)
			conn := dialTestConn(t, srv.Addr().String())
			writeText(t, conn, `{"type":"auth","key":"`+testKey+`","deviceId":"phone-1"}`)
			if f := readFrameType(t, conn); f["type"] != proto.TypeAuthOk {
				t.Fatalf("expected auth_ok, got %v", f)
			}

			writeText(t, conn, `{"type":"sms","envelope":`+tc.env+`}`)
			f := readFrameType(t, conn)
			if f["type"] != proto.TypeAck {
				t.Fatalf("expected ack, got %v", f)
			}
			if f["stored"] != false {
				t.Fatalf("expected stored=false for invalid envelope, got %v", f)
			}
			if f["retryable"] != false || f["reason"] != "invalid_envelope" {
				t.Fatalf("invalid envelope must be a permanent rejection, got %v", f)
			}
			if got := mem.last(); got != nil {
				t.Fatalf("invalid envelope must not reach sink, got %+v", got)
			}
		})
	}
}

// TestStopClosesActiveConnections Stop 必须显式关掉在途 WebSocket 并回 StatusGoingAway。
func TestStopClosesActiveConnections(t *testing.T) {
	sealer, err := crypto.NewSealer(testKey)
	if err != nil {
		t.Fatalf("NewSealer: %v", err)
	}
	srv := NewServer("127.0.0.1", 0, proto.Path, 8, testKey, sealer, &memSink{}, nil, nil)
	if err := srv.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}
	conn := dialTestConn(t, srv.Addr().String())
	writeText(t, conn, `{"type":"auth","key":"`+testKey+`","deviceId":"phone-1"}`)
	if f := readFrameType(t, conn); f["type"] != proto.TypeAuthOk {
		t.Fatalf("expected auth_ok, got %v", f)
	}

	srv.Stop(context.Background())

	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	_, _, err = conn.Read(ctx)
	if err == nil {
		t.Fatal("expected connection closed by Stop")
	}
	if got := websocket.CloseStatus(err); got != websocket.StatusGoingAway {
		t.Fatalf("expected StatusGoingAway, got %v (err: %v)", got, err)
	}
}

// TestPeerPresenceSuppressedAfterStop 已停服务的旧连接不得回吐在线状态，避免换端口跨代串扰。
func TestPeerPresenceSuppressedAfterStop(t *testing.T) {
	sealer, err := crypto.NewSealer(testKey)
	if err != nil {
		t.Fatalf("NewSealer: %v", err)
	}
	var calls []bool
	srv := NewServer("127.0.0.1", 0, proto.Path, 8, testKey, sealer, &memSink{}, nil, func(hasPeer bool) {
		calls = append(calls, hasPeer)
	})

	srv.peerJoined()
	srv.peerLeft()
	if len(calls) != 2 || calls[0] != true || calls[1] != false {
		t.Fatalf("live server presence callbacks = %v, want [true false]", calls)
	}

	srv.Stop(context.Background())
	srv.peerJoined()
	srv.peerLeft()
	if len(calls) != 2 {
		t.Fatalf("stopped server must not fire presence callbacks, got %v", calls)
	}
}

// TestConnectionLimit 超过上限的连接立刻被拒（StatusTryAgainLater））。
func TestConnectionLimit(t *testing.T) {
	srv, _ := startTestServerWithLimit(t, 1)
	conn1 := dialTestConn(t, srv.Addr().String())
	writeText(t, conn1, `{"type":"auth","key":"`+testKey+`","deviceId":"phone-1"}`)
	if f := readFrameType(t, conn1); f["type"] != proto.TypeAuthOk {
		t.Fatalf("expected auth_ok, got %v", f)
	}

	conn2 := dialTestConn(t, srv.Addr().String())
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	_, _, err := conn2.Read(ctx)
	if err == nil {
		t.Fatal("expected over-limit connection to be closed")
	}
	if got := websocket.CloseStatus(err); got != websocket.StatusTryAgainLater {
		t.Fatalf("expected StatusTryAgainLater, got %v (err: %v)", got, err)
	}
}
