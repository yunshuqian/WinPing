package app

import (
	"os"
	"strings"

	"golang.org/x/sys/windows/registry"
)

const (
	runKey        = `Software\Microsoft\Windows\CurrentVersion\Run`
	runEntry      = "WinPing"
	autoStartFlag = "-autostart"
)

// autoStartCommand 组装写入 Run 键的完整命令行：路径带引号，并附 -autostart 让守护进程静默启动。
func autoStartCommand(exePath string) string {
	return `"` + exePath + `" ` + autoStartFlag
}

// isAutoStartEnabled 查询 HKCU Run 键是否含 WinPing 项。
func isAutoStartEnabled() bool {
	k, err := registry.OpenKey(registry.CURRENT_USER, runKey, registry.QUERY_VALUE)
	if err != nil {
		return false
	}
	defer k.Close()
	_, _, err = k.GetStringValue(runEntry)
	return err == nil
}

// setAutoStart 写/删 HKCU Run 键；取不到 exe 路径时跳过。
func setAutoStart(enabled bool, exePath string, log func(string)) {
	if exePath == "" {
		log("autostart: 未取得可执行文件路径，跳过")
		return
	}
	if enabled {
		k, _, err := registry.CreateKey(registry.CURRENT_USER, runKey, registry.SET_VALUE)
		if err != nil {
			log("autostart: " + err.Error())
			return
		}
		defer k.Close()
		cmd := autoStartCommand(exePath)
		if err := k.SetStringValue(runEntry, cmd); err != nil {
			log("autostart: " + err.Error())
			return
		}
		log("autostart: 已开启（" + cmd + "）")
		return
	}

	k, err := registry.OpenKey(registry.CURRENT_USER, runKey, registry.SET_VALUE)
	if err != nil {
		// 键不存在即视为已关闭。
		return
	}
	defer k.Close()
	if err := k.DeleteValue(runEntry); err != nil {
		log("autostart: " + err.Error())
		return
	}
	log("autostart: 已关闭")
}

// upgradeAutoStartCommand 升级旧版无参数的 Run 值，补上 -autostart；未开启或已带参数时不动。
func upgradeAutoStartCommand(exePath string, log func(string)) {
	if exePath == "" {
		return
	}
	k, err := registry.OpenKey(registry.CURRENT_USER, runKey, registry.QUERY_VALUE|registry.SET_VALUE)
	if err != nil {
		return
	}
	defer k.Close()
	cur, _, err := k.GetStringValue(runEntry)
	if err != nil || strings.Contains(cur, autoStartFlag) {
		return
	}
	cmd := autoStartCommand(exePath)
	if err := k.SetStringValue(runEntry, cmd); err != nil {
		log("autostart: " + err.Error())
		return
	}
	log("autostart: 已升级旧注册表项（" + cmd + "）")
}

// executablePath 当前可执行文件绝对路径，自启写注册表用。
func executablePath() string {
	p, err := os.Executable()
	if err != nil {
		return ""
	}
	return p
}
