//go:build windows

package app

import (
	"fmt"
	"runtime"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// ─── Win32 常量 ──────────────────────────────────────────
const (
	wmDestroy       = 0x0002
	wmLButtonUp     = 0x0202
	wmRButtonUp     = 0x0205
	wmLButtonDblClk = 0x0203

	wmApp       = 0x8000
	callbackMsg = wmApp + 1

	nimAdd    = 0
	nimModify = 1
	nimDelete = 2

	nifMessage = 0x1
	nifIcon    = 0x2
	nifTip     = 0x4
	nifInfo    = 0x10

	niiInfo = 0x1

	mfString    = 0
	mfSeparator = 0x800
	mfChecked   = 0x8

	tpmReturnCmd = 0x100
	tpmNonNotify = 0x80
	tpmRightBtn  = 0x2

	menuShow      = 1
	menuAutoStart = 2
	menuExit      = 3

	idiApplication = 32512
	idcArrow       = 32512
)

// ─── 结构（x64 布局，字段顺序必须与 Win32 声明一致）────────
type point struct {
	X int32
	Y int32
}

type msg struct {
	Hwnd    uintptr
	Message uint32
	_       uint32
	WParam  uintptr
	LParam  uintptr
	Time    uint32
	Pt      point
	_       uint32
}

type wndClassEx struct {
	Size       uint32
	Style      uint32
	WndProc    uintptr
	ClsExtra   int32
	WndExtra   int32
	Instance   uintptr
	Icon       uintptr
	Cursor     uintptr
	Background uintptr
	MenuName   *uint16
	ClassName  *uint16
	IconSm     uintptr
}

// notifyIconData V3（到 dwInfoFlags 为止），cbSize 由 unsafe.Sizeof 计算。
type notifyIconData struct {
	Size            uint32
	Hwnd            uintptr
	ID              uint32
	Flags           uint32
	CallbackMessage uint32
	Icon            uintptr
	Tip             [128]uint16
	State           uint32
	StateMask       uint32
	Info            [256]uint16
	Timeout         uint32
	InfoTitle       [64]uint16
	InfoFlags       uint32
}

// ─── LazyDLL 声明 ────────────────────────────────────────
var (
	user32   = windows.NewLazySystemDLL("user32.dll")
	shell32  = windows.NewLazySystemDLL("shell32.dll")
	kernel32 = windows.NewLazySystemDLL("kernel32.dll")

	pRegisterClassEx  = user32.NewProc("RegisterClassExW")
	pCreateWindowEx   = user32.NewProc("CreateWindowExW")
	pDefWindowProc    = user32.NewProc("DefWindowProcW")
	pGetMessage       = user32.NewProc("GetMessageW")
	pTranslateMessage = user32.NewProc("TranslateMessage")
	pDispatchMessage  = user32.NewProc("DispatchMessageW")
	pPostQuitMessage  = user32.NewProc("PostQuitMessage")
	pDestroyWindow    = user32.NewProc("DestroyWindow")
	pCreatePopupMenu  = user32.NewProc("CreatePopupMenu")
	pAppendMenu       = user32.NewProc("AppendMenuW")
	pTrackPopupMenu   = user32.NewProc("TrackPopupMenu")
	pDestroyMenu      = user32.NewProc("DestroyMenu")
	pSetForegroundWnd = user32.NewProc("SetForegroundWindow")
	pGetCursorPos     = user32.NewProc("GetCursorPos")
	pLoadIcon         = user32.NewProc("LoadIconW")
	pLoadCursor       = user32.NewProc("LoadCursorW")

	pShellNotifyIcon = shell32.NewProc("Shell_NotifyIconW")

	pRegisterWindowMessage = user32.NewProc("RegisterWindowMessageW")

	pGetModuleHandle = kernel32.NewProc("GetModuleHandleW")
)

// taskbarCreated 是资源管理器重启后的广播消息；收到后必须重新添加托盘图标。
var taskbarCreated uint32

const (
	iconID          = 1
	addIconAttempts = 30
	addIconInterval = 2 * time.Second
)

var (
	activeTrayMu sync.Mutex
	activeTray   *Tray
)

// TrayCallbacks 托盘交互回调。
type TrayCallbacks struct {
	OnShowWindow      func()
	IsAutoStart       func() bool
	OnToggleAutoStart func(bool)
	OnExit            func()
}

// Tray 是托盘控制器：图标 + 右键菜单 + 气泡通知。
type Tray struct {
	log  func(string)
	cb   TrayCallbacks
	hwnd uintptr

	mu        sync.Mutex
	iconAdded bool
	icon      uintptr
	menu      uintptr
	hideHint  bool
}

func NewTray(cb TrayCallbacks, log func(string)) *Tray {
	if log == nil {
		log = func(string) {}
	}
	return &Tray{cb: cb, log: log}
}

// Start 启动托盘消息循环（阻塞当前 goroutine）。
func (t *Tray) Start() { t.run() }

// addIcon 注册托盘图标；失败（开机时 shell 未就绪）由调用方重试。
func (t *Tray) addIcon() bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.hwnd == 0 {
		return false
	}
	nid := &notifyIconData{Size: uint32(unsafe.Sizeof(notifyIconData{}))}
	nid.Hwnd = t.hwnd
	nid.ID = iconID
	nid.Flags = nifMessage | nifIcon | nifTip
	nid.CallbackMessage = callbackMsg
	nid.Icon = t.icon
	copyU16(nid.Tip[:], "WinPing")
	if !t.shellNotify(nimAdd, nid) {
		return false
	}
	t.iconAdded = true
	return true
}

// NotifyLanded 落地成功时弹气泡。
func (t *Tray) NotifyLanded(seq int64) {
	t.showBubble("验证码已复制", fmt.Sprintf("第 %d 条消息已落地", seq))
}

// NotifyHideHint 首次隐入托盘时提醒去向。
func (t *Tray) NotifyHideHint() {
	t.mu.Lock()
	if t.hideHint {
		t.mu.Unlock()
		return
	}
	t.hideHint = true
	t.mu.Unlock()
	t.showBubble("WinPing 仍在运行", "程序已最小化到系统托盘")
}

// Exit 移除图标并退出消息循环。
func (t *Tray) Exit() {
	t.mu.Lock()
	added := t.iconAdded
	hwnd := t.hwnd
	t.mu.Unlock()

	if added && hwnd != 0 {
		nid := &notifyIconData{Size: uint32(unsafe.Sizeof(notifyIconData{}))}
		nid.Hwnd = hwnd
		nid.ID = iconID
		t.shellNotify(nimDelete, nid)
	}
	if hwnd != 0 {
		pDestroyWindow.Call(hwnd)
	}
}

func (t *Tray) showBubble(title, text string) {
	t.mu.Lock()
	if !t.iconAdded {
		t.mu.Unlock()
		return
	}
	hwnd := t.hwnd
	t.mu.Unlock()

	nid := &notifyIconData{Size: uint32(unsafe.Sizeof(notifyIconData{}))}
	nid.Hwnd = hwnd
	nid.ID = iconID
	nid.Flags = nifInfo
	nid.Timeout = 3000
	nid.InfoFlags = niiInfo
	copyU16(nid.Info[:], text)
	copyU16(nid.InfoTitle[:], title)
	t.shellNotify(nimModify, nid)
}

func copyU16(dst []uint16, s string) {
	u, _ := windows.UTF16FromString(s)
	copy(dst, u)
}

// ─── 消息循环 ────────────────────────────────────────────
func (t *Tray) run() {
	// 窗口必须与消息循环在同一 OS 线程上，否则收不到托盘消息。
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	activeTrayMu.Lock()
	activeTray = t
	activeTrayMu.Unlock()

	if msg, _ := windows.UTF16PtrFromString("TaskbarCreated"); msg != nil {
		v, _, _ := pRegisterWindowMessage.Call(uintptr(unsafe.Pointer(msg)))
		atomic.StoreUint32(&taskbarCreated, uint32(v))
	}

	className, _ := windows.UTF16PtrFromString("WinPingTrayWindow")
	instance, _, _ := pGetModuleHandle.Call(0)

	cursor, _, _ := pLoadCursor.Call(0, idcArrow)

	cb := syscall.NewCallback(wndProc)
	wc := &wndClassEx{
		Size:      uint32(unsafe.Sizeof(wndClassEx{})),
		WndProc:   cb,
		Instance:  instance,
		Cursor:    cursor,
		ClassName: className,
	}
	pRegisterClassEx.Call(uintptr(unsafe.Pointer(wc)))

	hwnd, _, _ := pCreateWindowEx.Call(
		0,
		uintptr(unsafe.Pointer(className)),
		uintptr(unsafe.Pointer(className)),
		0, 0, 0, 0, 0,
		0, 0, instance, 0,
	)
	if hwnd == 0 {
		t.log("ui/tray: CreateWindowEx failed")
		return
	}

	loadedIcon, _, _ := pLoadIcon.Call(0, idiApplication)
	t.mu.Lock()
	t.hwnd = hwnd
	t.icon = loadedIcon
	t.mu.Unlock()

	// 开机自启时 explorer 可能还没建好托盘区，重试到成功为止。
	for attempt := 0; !t.addIcon(); attempt++ {
		if attempt >= addIconAttempts {
			t.log("ui/tray: Shell_NotifyIcon NIM_ADD failed")
			return
		}
		time.Sleep(addIconInterval)
	}

	var m msg
	for {
		ret, _, _ := pGetMessage.Call(uintptr(unsafe.Pointer(&m)), 0, 0, 0)
		if int32(ret) <= 0 {
			break
		}
		pTranslateMessage.Call(uintptr(unsafe.Pointer(&m)))
		pDispatchMessage.Call(uintptr(unsafe.Pointer(&m)))
	}

	t.mu.Lock()
	t.iconAdded = false
	if t.menu != 0 {
		pDestroyMenu.Call(t.menu)
		t.menu = 0
	}
	t.mu.Unlock()
}

func (t *Tray) rebuildMenu() uintptr {
	auto := false
	if t.cb.IsAutoStart != nil {
		auto = t.cb.IsAutoStart()
	}
	menu, _, _ := pCreatePopupMenu.Call()
	if menu == 0 {
		return 0
	}
	appendMenuItem(menu, menuShow, "显示窗口", false)
	appendMenuItem(menu, menuAutoStart, "开机自启", auto)
	pAppendMenu.Call(menu, mfSeparator, 0, 0)
	appendMenuItem(menu, menuExit, "退出", false)
	return menu
}

func appendMenuItem(menu, id uintptr, title string, checked bool) {
	p, _ := windows.UTF16PtrFromString(title)
	flags := uintptr(mfString)
	if checked {
		flags |= mfChecked
	}
	pAppendMenu.Call(menu, flags, id, uintptr(unsafe.Pointer(p)))
}

func (t *Tray) shellNotify(message uintptr, nid *notifyIconData) bool {
	ret, _, _ := pShellNotifyIcon.Call(message, uintptr(unsafe.Pointer(nid)))
	return ret != 0
}

// ─── WndProc 回调（所有参数必须是 uintptr，供 syscall.NewCallback 使用）──
func wndProc(hwnd, umsg, wparam, lparam uintptr) uintptr {
	msgID := uint32(umsg)
	// 资源管理器重启会清空托盘区，收到广播后重新挂图标。
	if created := atomic.LoadUint32(&taskbarCreated); created != 0 && msgID == created {
		if t := currentTray(); t != nil {
			t.mu.Lock()
			t.iconAdded = false
			t.mu.Unlock()
			t.addIcon()
		}
		return 0
	}

	switch msgID {
	case callbackMsg:
		// 旧版通知格式：鼠标事件在 lParam 低 16 位，高 16 位是图标 id。
		switch uint16(lparam) {
		case wmLButtonUp, wmLButtonDblClk:
			if t := currentTray(); t != nil && t.cb.OnShowWindow != nil {
				t.cb.OnShowWindow()
			}
			return 0
		case wmRButtonUp:
			return handleRButtonUp()
		}
		return 0
	case wmDestroy:
		pPostQuitMessage.Call(0)
		return 0
	}
	ret, _, _ := pDefWindowProc.Call(hwnd, umsg, wparam, lparam)
	return ret
}

func currentTray() *Tray {
	activeTrayMu.Lock()
	defer activeTrayMu.Unlock()
	return activeTray
}

// handleRButtonUp 弹出菜单并分发命令。
func handleRButtonUp() uintptr {
	t := currentTray()
	if t == nil {
		return 0
	}

	t.mu.Lock()
	if t.menu != 0 {
		pDestroyMenu.Call(t.menu)
	}
	t.menu = t.rebuildMenu()
	menu := t.menu
	hwnd := t.hwnd
	t.mu.Unlock()

	// 右键弹窗前必须先 SetForegroundWindow，否则点别处菜单不收起。
	pSetForegroundWnd.Call(hwnd)

	var pt point
	pGetCursorPos.Call(uintptr(unsafe.Pointer(&pt)))

	cmd, _, _ := pTrackPopupMenu.Call(
		menu,
		tpmReturnCmd|tpmNonNotify|tpmRightBtn,
		uintptr(uint32(pt.X)), uintptr(uint32(pt.Y)),
		0, hwnd, 0,
	)
	dispatchMenuCommand(t, int(cmd))
	return 0
}

func dispatchMenuCommand(t *Tray, cmd int) {
	switch cmd {
	case menuShow:
		if t.cb.OnShowWindow != nil {
			t.cb.OnShowWindow()
		}
	case menuAutoStart:
		if t.cb.IsAutoStart != nil && t.cb.OnToggleAutoStart != nil {
			t.cb.OnToggleAutoStart(!t.cb.IsAutoStart())
		}
	case menuExit:
		if t.cb.OnExit != nil {
			t.cb.OnExit()
		}
	}
}
