package app

import (
	"bufio"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"
	"time"

	"golang.org/x/sys/windows"
)

// Serve 守护进程入口：单实例 → 组装 → 绑定 → 托盘消息循环；返回进程退出码。
func Serve(cfg Config) int {
	release, dup := acquireSingleInstance()
	if dup {
		// 自启时已有实例在跑则静默退出，不叫窗口也不弹框。
		if cfg.AutoStart {
			return 0
		}
		// 双击已在运行的 exe 时把窗口叫出来，而不是弹一个「已在运行」的框。
		if !requestShow() {
			showMessageBox("WinPing 已在运行", "检测到已有实例正在运行，本次启动退出。")
		}
		return 0
	}
	defer release()

	log := func(msg string) { fmt.Println("winping: " + msg) }

	d, err := NewDaemon(cfg, log)
	if err != nil {
		if cfg.AutoStart {
			log("startup: " + err.Error())
			return 1
		}
		showMessageBox("WinPing 启动失败", err.Error())
		return 1
	}
	if err := d.Start(); err != nil {
		body := fmt.Sprintf(
			"监听 %s:%d 失败：%s\n请关闭占用该端口的程序后重试，或修改监听端口。",
			cfg.ListenHost, cfg.ListenPort, err.Error(),
		)
		if cfg.AutoStart {
			log("startup: " + body)
			return 1
		}
		showMessageBox("端口被占用", body)
		return 1
	}

	d.Run()
	return 0
}

// showMessageBox 用系统对话框提示（无控制台，stderr 不可见）。
func showMessageBox(title, body string) {
	t, _ := windows.UTF16PtrFromString(title)
	b, _ := windows.UTF16PtrFromString(body)
	windows.MessageBox(0, b, t, 0x00000010) // MB_OK | MB_ICONERROR
}

// requestShow 通过 ipc.txt 让已在运行的实例把窗口拉起来；连不上返回 false。
func requestShow() bool {
	raw, err := os.ReadFile(DefaultIpcPath())
	if err != nil {
		return false
	}
	lines := strings.Split(strings.TrimSpace(string(raw)), "\n")
	if len(lines) < 2 {
		return false
	}
	port, err := strconv.Atoi(strings.TrimSpace(lines[0]))
	if err != nil || port < 1 || port > 65535 {
		return false
	}

	conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", port), 2*time.Second)
	if err != nil {
		return false
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(2 * time.Second))

	req, _ := json.Marshal(map[string]string{"token": strings.TrimSpace(lines[1]), "cmd": "show"})
	if _, err := conn.Write(append(req, '\n')); err != nil {
		return false
	}
	line, err := bufio.NewReader(conn).ReadString('\n')
	if err != nil {
		return false
	}
	var resp struct {
		OK bool `json:"ok"`
	}
	return json.Unmarshal([]byte(line), &resp) == nil && resp.OK
}
