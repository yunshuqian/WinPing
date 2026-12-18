// Command winping-daemon 是 WinPing 桌面守护进程：收信封 → 解密 → 剪贴板 + 历史 → 回 ACK，托盘常驻。
package main

import (
	"fmt"
	"os"
	"strconv"
	"strings"

	"winping/daemon/internal/app"
)

func main() {
	args := parseArgs(os.Args[1:])
	cfg, err := buildConfig(args)
	if err != nil {
		fmt.Println("winping: " + err.Error())
		os.Exit(1)
	}
	os.Exit(app.Serve(cfg))
}

func buildConfig(args map[string]string) (app.Config, error) {
	cfg := app.DefaultConfig()

	if v := args["host"]; v != "" {
		cfg.ListenHost = v
	}

	// 端口优先级：命令行 > 上次界面保存 > 协议默认。
	if p := args["port"]; p != "" {
		n, err := strconv.Atoi(p)
		if err != nil || n < 1 || n > 65535 {
			return cfg, fmt.Errorf("非法端口：%s", p)
		}
		cfg.ListenPort = n
	} else if saved := app.LoadPort(""); saved != 0 {
		cfg.ListenPort = saved
	}

	if v := args["path"]; v != "" {
		cfg.Path = v
	}

	// 连接上限优先级：命令行 > 上次界面保存 > 默认。
	if v := args["max-connections"]; v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 {
			return cfg, fmt.Errorf("非法连接上限：%s", v)
		}
		cfg.MaxConnections = n
	} else if saved := app.LoadMaxConnections(""); saved != 0 {
		cfg.MaxConnections = saved
	}

	// 密钥优先级：命令行 > 环境变量 > 已落盘（没有就首次生成）。
	key := args["key"]
	if key == "" {
		key = os.Getenv("WINPING_KEY")
	}
	cfg.PairingKey = app.ResolvePairingKey(key, "")

	// 剪贴板模式：CODE / MESSAGE，大小写不敏感，非法即报错退出。
	if v := strings.ToUpper(args["clipboard"]); v != "" {
		switch v {
		case "CODE":
			cfg.ClipboardMode = "CODE"
		case "MESSAGE":
			cfg.ClipboardMode = "MESSAGE"
		default:
			return cfg, fmt.Errorf("unsupported clipboard mode: %s (want CODE or MESSAGE)", args["clipboard"])
		}
	}

	if v := args["history"]; v != "" {
		cfg.HistoryPath = v
	}
	if v := args["history-limit"]; v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 {
			cfg.HistoryLimit = n
		}
	}
	if v := args["beacon"]; v != "" {
		cfg.EnableBeacon = v == "true"
	}
	if v := args["beacon-port"]; v != "" {
		if n, err := strconv.Atoi(v); err == nil && n >= 1 && n <= 65535 {
			cfg.BeaconPort = n
		}
	}
	// 无值开关 -autostart 解析为 true；显式 -autostart false 可关闭静默模式。
	if v := args["autostart"]; v != "" {
		cfg.AutoStart = v == "true"
	}

	return cfg, nil
}

// parseArgs 极简 -flag value 解析，对齐 JVM 侧的 parseArgs。
func parseArgs(args []string) map[string]string {
	result := make(map[string]string)
	for i := 0; i < len(args); i++ {
		arg := args[i]
		if !strings.HasPrefix(arg, "-") {
			continue
		}
		name := strings.TrimLeft(arg, "-")
		hasValue := i+1 < len(args) && !strings.HasPrefix(args[i+1], "-")
		if hasValue {
			i++
			result[name] = args[i]
		} else {
			result[name] = "true"
		}
	}
	return result
}
