package app

import (
	"testing"
	"time"
)

func TestSecondAcquireIsDuplicate(t *testing.T) {
	// 用独立名字，避免与正在运行的本机实例抢同一把锁。
	name := "Local\\WinPing.Test." + time.Now().Format("150405.000000")

	release, dup := acquireMutex(name)
	if dup {
		t.Fatal("首次取锁不应判定为重复实例")
	}
	defer release()

	if _, dup := acquireMutex(name); !dup {
		t.Fatal("同名互斥量已存在时必须判定为重复实例")
	}
}
