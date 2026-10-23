package app

import (
	"os"

	"golang.org/x/sys/windows/registry"
)

const (
	runKey   = `Software\Microsoft\Windows\CurrentVersion\Run`
	runEntry = "WinPing"
)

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
		// 值带引号，路径含空格才能原样启动。
		if err := k.SetStringValue(runEntry, `"`+exePath+`"`); err != nil {
			log("autostart: " + err.Error())
			return
		}
		log("autostart: 已开启（" + exePath + "）")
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

// executablePath 当前可执行文件绝对路径，自启写注册表用。
func executablePath() string {
	p, err := os.Executable()
	if err != nil {
		return ""
	}
	return p
}
