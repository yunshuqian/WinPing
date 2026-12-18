package sink

import (
	"testing"

	"winping/daemon/internal/proto"
)

type stubSink struct {
	name   string
	result LandResult
	calls  int
}

func (s *stubSink) Name() string { return s.name }
func (s *stubSink) Deliver(*proto.Envelope) LandResult {
	s.calls++
	return s.result
}

func TestCompositeClipboardFailureDoesNotAck(t *testing.T) {
	clipboard := &stubSink{name: "clipboard", result: failed("occupied")}
	history := &stubSink{name: "history", result: LandResult{}}
	result := NewCompositeSink([]Sink{clipboard, history}, nil).Deliver(&proto.Envelope{})
	if result.OK() {
		t.Fatal("clipboard failure must fail whole delivery even when history succeeds")
	}
	if clipboard.calls != 1 || history.calls != 1 {
		t.Fatalf("calls = %d/%d, want 1/1", clipboard.calls, history.calls)
	}
}

func TestCompositeHistoryFailureDoesNotAck(t *testing.T) {
	clipboard := &stubSink{name: "clipboard", result: LandResult{Copied: true, Mode: "CODE"}}
	history := &stubSink{name: "history", result: failed("disk full")}
	if result := NewCompositeSink([]Sink{clipboard, history}, nil).Deliver(&proto.Envelope{}); result.OK() {
		t.Fatal("history failure must not dequeue an incompletely landed message")
	}
}

func TestCompositeSuccessRequiresCopy(t *testing.T) {
	code := "123456"
	clipboard := &stubSink{name: "clipboard", result: LandResult{}}
	history := &stubSink{name: "history", result: LandResult{}}
	if result := NewCompositeSink([]Sink{clipboard, history}, nil).Deliver(&proto.Envelope{Code: &code}); result.OK() {
		t.Fatal("no copied sink must not report success")
	}
}

func TestCompositeNoCodeAllowsDequeue(t *testing.T) {
	// 无验证码消息：剪贴板按约定不复制（LandResult{}），全部 Sink 无错时应成功出队（与旧实现一致）
	clipboard := &stubSink{name: "clipboard", result: LandResult{}}
	history := &stubSink{name: "history", result: LandResult{}}
	result := NewCompositeSink([]Sink{clipboard, history}, nil).Deliver(&proto.Envelope{})
	if !result.OK() {
		t.Fatalf("no-code message must succeed, got error: %s", result.Error)
	}
}
