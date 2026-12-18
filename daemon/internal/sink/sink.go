// Package sink 是信封的落地端口：写到哪里去（剪贴板 / 历史）。
package sink

import (
	"container/list"
	"strings"
	"sync"

	"winping/daemon/internal/proto"
)

// LandResult 一次落地的结果。Error 非空表示失败。
type LandResult struct {
	Copied bool
	Mode   string
	Error  string
}

// OK 返回落地是否成功。
func (r LandResult) OK() bool { return r.Error == "" }

func failed(reason string) LandResult { return LandResult{Error: reason} }

// Sink 落地端口：只决定复制什么、记在哪里，不做业务判断。
type Sink interface {
	Name() string
	Deliver(e *proto.Envelope) LandResult
}

// CompositeSink 要求剪贴板与历史全部成功；任一失败都不能让手机出队。
// 历史不是剪贴板的降级：本项目核心承诺是验证码已复制到电脑。
type CompositeSink struct {
	sinks []Sink
	log   func(string)
}

func NewCompositeSink(lsinks []Sink, log func(string)) *CompositeSink {
	if log == nil {
		log = func(string) {}
	}
	return &CompositeSink{sinks: lsinks, log: log}
}

func (c *CompositeSink) Name() string { return "composite" }

func (c *CompositeSink) Deliver(e *proto.Envelope) LandResult {
	if len(c.sinks) == 0 {
		return failed("no sink configured")
	}

	var result LandResult
	var firstError string
	for _, s := range c.sinks {
		r := s.Deliver(e)
		if !r.OK() {
			if firstError == "" {
				firstError = s.Name() + ": " + r.Error
			}
			c.log("sink/" + s.Name() + " failed: " + r.Error)
			continue
		}
		if r.Copied {
			result = r
		}
	}
	if firstError != "" {
		return failed(firstError)
	}
	// 无验证码时剪贴板按约定不复制（LandResult{}），全部 Sink 无错即成功出队；有码未被复制才算失败。
	needsCopy := e.Code != nil && strings.TrimSpace(*e.Code) != ""
	if needsCopy && !result.Copied {
		return failed("clipboard: no sink copied the verification code")
	}
	return result
}

// DuplicateGuardSink 按 Envelope.id 幂等；重复 id 仍回「已存储」，落地失败则放回 id 允许重试。
type DuplicateGuardSink struct {
	delegate Sink
	capacity int
	log      func(string)

	mu    sync.Mutex
	seen  map[string]*list.Element
	order *list.List
}

func NewDuplicateGuardSink(delegate Sink, seenIds []string, capacity int, log func(string)) *DuplicateGuardSink {
	if capacity <= 0 {
		capacity = 1024
	}
	if log == nil {
		log = func(string) {}
	}
	g := &DuplicateGuardSink{
		delegate: delegate,
		capacity: capacity,
		log:      log,
		seen:     make(map[string]*list.Element),
		order:    list.New(),
	}
	for _, id := range seenIds {
		g.rememberLocked(id)
	}
	return g
}

func (g *DuplicateGuardSink) Name() string { return "dedup" }

func (g *DuplicateGuardSink) Deliver(e *proto.Envelope) LandResult {
	g.mu.Lock()
	defer g.mu.Unlock()

	if !g.rememberLocked(e.Id) {
		g.log("sink/dedup: duplicate id " + e.Id + ", skipping (already landed)")
		return LandResult{}
	}

	result := g.delegate.Deliver(e)
	if !result.OK() {
		if el, ok := g.seen[e.Id]; ok {
			g.order.Remove(el)
			delete(g.seen, e.Id)
		}
	}
	return result
}

// rememberLocked 返回 true 表示首次见到；调用方必须已持锁。
func (g *DuplicateGuardSink) rememberLocked(id string) bool {
	if _, ok := g.seen[id]; ok {
		return false
	}
	g.seen[id] = g.order.PushBack(id)
	for g.order.Len() > g.capacity {
		front := g.order.Front()
		if front == nil {
			break
		}
		g.order.Remove(front)
		delete(g.seen, front.Value.(string))
	}
	return true
}
