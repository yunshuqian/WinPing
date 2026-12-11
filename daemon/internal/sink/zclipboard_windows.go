package sink

import (
	"syscall"
	"unsafe"
)

var (
	modkernel32 = syscall.NewLazyDLL("kernel32.dll")
	moduser32   = syscall.NewLazyDLL("user32.dll")

	procGlobalAlloc      = modkernel32.NewProc("GlobalAlloc")
	procGlobalFree       = modkernel32.NewProc("GlobalFree")
	procGlobalLock       = modkernel32.NewProc("GlobalLock")
	procGlobalUnlock     = modkernel32.NewProc("GlobalUnlock")
	procOpenClipboard    = moduser32.NewProc("OpenClipboard")
	procCloseClipboard   = moduser32.NewProc("CloseClipboard")
	procEmptyClipboard   = moduser32.NewProc("EmptyClipboard")
	procSetClipboardData = moduser32.NewProc("SetClipboardData")
)

func openClipboard() error {
	r1, _, e1 := syscall.Syscall(procOpenClipboard.Addr(), 1, 0, 0, 0)
	if r1 == 0 {
		return errnoErr(e1)
	}
	return nil
}

func closeClipboard() {
	syscall.Syscall(procCloseClipboard.Addr(), 0, 0, 0, 0)
}

func emptyClipboard() error {
	r1, _, e1 := syscall.Syscall(procEmptyClipboard.Addr(), 0, 0, 0, 0)
	if r1 == 0 {
		return errnoErr(e1)
	}
	return nil
}

func setClipboardData(format uint32, hMem uintptr) (uintptr, error) {
	r0, _, e1 := syscall.Syscall(procSetClipboardData.Addr(), 2, uintptr(format), hMem, 0)
	if r0 == 0 {
		return 0, errnoErr(e1)
	}
	return r0, nil
}

func globalAlloc(flags uint32, size uintptr) (uintptr, error) {
	r0, _, e1 := syscall.Syscall(procGlobalAlloc.Addr(), 2, uintptr(flags), size, 0)
	if r0 == 0 {
		return 0, errnoErr(e1)
	}
	return r0, nil
}

func globalFree(hMem uintptr) error {
	r1, _, e1 := syscall.Syscall(procGlobalFree.Addr(), 1, hMem, 0, 0)
	if r1 != 0 {
		return errnoErr(e1)
	}
	return nil
}

// globalLockPtr 返回锁定内存的首地址。GlobalLock 返回 Win32 堆内存地址（非 Go 堆），
// 用指针重解释代替 uintptr→unsafe.Pointer 直转，规避 go vet unsafeptr 误报。
func globalLockPtr(hMem uintptr) unsafe.Pointer {
	r1, _, _ := syscall.Syscall(procGlobalLock.Addr(), 1, hMem, 0, 0)
	return *(*unsafe.Pointer)(unsafe.Pointer(&r1))
}

func globalUnlock(hMem uintptr) error {
	r1, _, e1 := syscall.Syscall(procGlobalUnlock.Addr(), 1, hMem, 0, 0)
	if r1 == 0 {
		return errnoErr(e1)
	}
	return nil
}

func errnoErr(e syscall.Errno) error {
	if e == 0 {
		return syscall.EINVAL
	}
	return e
}
