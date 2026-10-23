package sink

import (
	"unsafe"

	"golang.org/x/sys/windows"

	"winping/daemon/internal/proto"
)

const (
	ModeCode    = "CODE"
	ModeMessage = "MESSAGE"
)

// ClipboardSink 把验证码/正文写进系统剪贴板。
type ClipboardSink struct {
	mode string
}

func NewClipboardSink(mode string) *ClipboardSink {
	if mode == "" {
		mode = ModeCode
	}
	return &ClipboardSink{mode: mode}
}

func (c *ClipboardSink) Name() string { return "clipboard" }

func (c *ClipboardSink) Deliver(e *proto.Envelope) LandResult {
	var text, usedMode string
	if c.mode == ModeMessage {
		text = e.Body
		usedMode = ModeMessage
	} else {
		// 无验证码：不复制也不回退正文，但照常出队。
		if e.Code == nil || *e.Code == "" {
			return LandResult{}
		}
		text = *e.Code
		usedMode = ModeCode
	}

	if err := setClipboardText(text); err != nil {
		return LandResult{Copied: false, Mode: usedMode, Error: "clipboard: " + err.Error()}
	}
	return LandResult{Copied: true, Mode: usedMode}
}

const (
	cfUnicodeText = 13
	gmemMoveable  = 0x0002
)

// setClipboardText 用 Win32 剪贴板 API 写一段 UTF-16 文本。
func setClipboardText(text string) error {
	if err := openClipboard(); err != nil {
		return err
	}
	defer closeClipboard()

	if err := emptyClipboard(); err != nil {
		return err
	}

	units, err := windows.UTF16FromString(text)
	if err != nil {
		return err
	}
	// UTF16FromString 不含终止符，手动补一个 \0。
	units = append(units, 0)
	if len(units) == 0 {
		units = []uint16{0}
	}

	hMem, err := globalAlloc(gmemMoveable, uintptr(len(units)*2))
	if err != nil {
		return err
	}
	p := globalLockPtr(hMem)
	if p == nil {
		globalFree(hMem)
		return errGlobalLock
	}
	dst := unsafe.Slice((*uint16)(p), len(units))
	copy(dst, units)
	globalUnlock(hMem)

	// SetClipboardData 成功后内存归系统所有，不能再 GlobalFree。
	if _, err := setClipboardData(cfUnicodeText, hMem); err != nil {
		globalFree(hMem)
		return err
	}
	return nil
}

var errGlobalLock = &clipboardError{"GlobalLock failed"}

type clipboardError struct{ reason string }

func (e *clipboardError) Error() string { return e.reason }
