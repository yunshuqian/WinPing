package sink

import (
	"bufio"
	"os"
	"path/filepath"
	"strings"
	"sync"

	"golang.org/x/sys/windows"

	"winping/daemon/internal/proto"
)

// DefaultHistoryLimit 历史保留条数上限，超出裁最老。
const DefaultHistoryLimit = 300

// HistorySink 把信封追加进 JSONL 历史；内存缓存 + 整体原子重写。
type HistorySink struct {
	path  string
	limit int

	mu     sync.Mutex
	cache  []*proto.Envelope
	loaded bool
}

func NewHistorySink(path string, limit int) *HistorySink {
	if limit <= 0 {
		limit = DefaultHistoryLimit
	}
	return &HistorySink{path: path, limit: limit}
}

func (h *HistorySink) Name() string { return "history" }

func (h *HistorySink) Deliver(e *proto.Envelope) LandResult {
	// 历史只留验证码短信；旧版本遗留的无码消息不再追加。
	if e.Code == nil || strings.TrimSpace(*e.Code) == "" {
		return LandResult{}
	}

	h.mu.Lock()
	defer h.mu.Unlock()

	if err := h.loadLocked(); err != nil {
		return failed("history: " + err.Error())
	}
	h.cache = append(h.cache, e)
	if h.limit > 0 && len(h.cache) > h.limit {
		h.cache = h.cache[len(h.cache)-h.limit:]
	}
	if err := h.rewriteLocked(h.cache); err != nil {
		return failed("history: " + err.Error())
	}
	// 历史不碰剪贴板：copied=false、mode 留空。
	return LandResult{}
}

// Entries 当前历史，最新在前。
func (h *HistorySink) Entries() []*proto.Envelope {
	h.mu.Lock()
	defer h.mu.Unlock()
	_ = h.loadLocked()
	out := make([]*proto.Envelope, 0, len(h.cache))
	for i := len(h.cache) - 1; i >= 0; i-- {
		out = append(out, h.cache[i])
	}
	return out
}

// Clear 清空历史（落盘与内存一起）；失败返回 false。
func (h *HistorySink) Clear() bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if err := h.rewriteLocked(nil); err != nil {
		return false
	}
	h.cache = []*proto.Envelope{}
	h.loaded = true
	return true
}

func (h *HistorySink) loadLocked() error {
	if h.loaded {
		return nil
	}
	h.loaded = true

	f, err := os.Open(h.path)
	if err != nil {
		if os.IsNotExist(err) {
			h.cache = []*proto.Envelope{}
			return nil
		}
		return err
	}
	defer f.Close()

	var ents []*proto.Envelope
	sc := bufio.NewScanner(f)
	// 单行上限 8MB，防畸形文件撑爆内存。
	sc.Buffer(make([]byte, 64*1024), 8*1024*1024)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" {
			continue
		}
		env, err := proto.DecodeEnvelope([]byte(line))
		if err != nil {
			continue
		}
		// 旧版本落下的无码短信在加载时直接跳过，界面上不再显示。
		if env.Code == nil || strings.TrimSpace(*env.Code) == "" {
			continue
		}
		ents = append(ents, env)
	}
	h.cache = ents
	return sc.Err()
}

// rewriteLocked 写 tmp 后 MoveFileEx 原子替换，避免写一半被强杀损坏。
func (h *HistorySink) rewriteLocked(ents []*proto.Envelope) error {
	if err := os.MkdirAll(filepath.Dir(h.path), 0o755); err != nil {
		return err
	}

	tmp := h.path + ".tmp"
	f, err := os.Create(tmp)
	if err != nil {
		return err
	}
	w := bufio.NewWriter(f)
	for _, e := range ents {
		b, err := proto.EncodeEnvelope(e)
		if err != nil {
			f.Close()
			os.Remove(tmp)
			return err
		}
		if _, err := w.Write(b); err != nil {
			f.Close()
			os.Remove(tmp)
			return err
		}
		if err := w.WriteByte('\n'); err != nil {
			f.Close()
			os.Remove(tmp)
			return err
		}
	}
	if err := w.Flush(); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	if err := f.Close(); err != nil {
		os.Remove(tmp)
		return err
	}

	from, err := windows.UTF16PtrFromString(tmp)
	if err != nil {
		os.Remove(tmp)
		return err
	}
	to, err := windows.UTF16PtrFromString(h.path)
	if err != nil {
		os.Remove(tmp)
		return err
	}
	if err := windows.MoveFileEx(from, to, windows.MOVEFILE_REPLACE_EXISTING|windows.MOVEFILE_WRITE_THROUGH); err != nil {
		os.Remove(tmp)
		return err
	}
	return nil
}
