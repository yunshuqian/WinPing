package app

import (
	"errors"

	"golang.org/x/sys/windows"
)

const singleMutexName = "Local\\WinPing.SingleInstance"

// acquireSingleInstance 用命名互斥量取单实例锁（进程退出系统自动释放，无残留文件）。
// 返回 release 函数与是否已存在实例。
func acquireSingleInstance() (func(), bool) { return acquireMutex(singleMutexName) }

func acquireMutex(name string) (func(), bool) {
	ptr, err := windows.UTF16PtrFromString(name)
	if err != nil {
		return func() {}, false
	}
	handle, err := windows.CreateMutex(nil, false, ptr)
	if err != nil {
		// x/sys 把 ERROR_ALREADY_EXISTS 也当成 error 返回，这里必须按错误码判定重复实例。
		if errors.Is(err, windows.ERROR_ALREADY_EXISTS) {
			if handle != 0 {
				windows.CloseHandle(handle)
			}
			return func() {}, true
		}
		return func() {}, false
	}
	return func() { windows.CloseHandle(handle) }, false
}
