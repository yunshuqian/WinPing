# WinPing
这是一个AI编写的端对端接局域网验证码接收系统，桌面端会将接收到的验证码复制到剪贴板

手机收到验证码，电脑剪贴板直接可用。局域网直连，**没有云端、没有账号**，短信内容端到端加密。

- 手机：Android 8.0+（API 26）
- 电脑：Windows 10/11
- 前提：两端在同一局域网

## 功能

| 能力 | 说明 |
|---|---|
| 验证码提取 | 手机端完成提取；不是验证码的短信直接忽略，不复制、不记录、不上桌面 |
| 可靠投递 | 消息先落盘再发送，桌面端确认落地后才出队；断网/桌面离线期间不丢码，连上自动补发 |
| 三路采集 | 短信广播、收件箱监听、通知监听；后两条用于不派发标准广播或只写私有库的 ROM（如 Flyme） |
| 历史记录 | 桌面端保留最近 300 条，点击任一历史条目可重新复制 |
| 自动发现 | 手机端「自动发现桌面端」，只接受**用配对密钥握手成功**的桌面，避免被伪造信标引开。需先填密钥 |
| 桌面体验 | 托盘常驻、开机自启、暗色模式、单实例保护（重复启动会把窗口叫出来）；最小化/关窗即收进托盘 |
| 手机体验 | 前台服务常驻通知；可「隐藏后台卡片」，只影响最近任务显示，不影响同步 |

## 安装

产物都在仓库根 `output/`（该目录不进版本库，可自行重新构建）：

| 端 | 文件 | 安装方式 |
|---|---|---|
| 安卓 | `output/android/WinPing-0.1.0.apk` | 拷到手机安装，或 `adb install -r WinPing-0.1.0.apk` |
| 桌面 | `output/windows/WinPing/WinPing.exe` | 免安装，整个 `WinPing` 目录一起拷走，双击 `WinPing.exe` |

桌面端是**双进程**：`WinPing.exe` 是 Go 编写的常驻守护进程（托盘、收码、剪贴板、历史记录、
端口监听、单实例保护），`WinPingUI.exe` 是 Compose 界面进程，由守护进程启动时一并拉起。
整个目录约 136MB（守护进程单文件 7.4MB + 界面 app image 约 128MB）；守护进程是原生二进制、
不挂 JVM，托盘态仅驻留约 20MB。界面进程已内含 jlink 裁剪过的 JVM，不需要另装 Java。

## 首次配对

1. **启动桌面端**。首次运行会在 `%USERPROFILE%\.winping\pairing-key.txt` 生成 8 位配对密钥，
   窗口内直接可见；点「刷新密钥」可更换（换完手机端要同步改）。
2. **安装并打开手机端**，依次授权：
   - 「申请短信权限」——短信广播与收件箱通道需要；
   - 「授权通知使用权」——跳到系统设置允许 WinPing。**这是部分 ROM 唯一的采集路径，不授权会收不到码**。
3. **填配对密钥**：桌面窗口里那 8 位，两端口令必须完全一致。
4. **填桌面端地址**：密钥非空后可点「自动发现桌面端」自动填入；也可手动填
   `ws://<电脑局域网 IP>:8870`（明文 `ws://` 只允许私有网段 `10./172.16-31./192.168.`，
   `127.0.0.1` 会被拒绝）。
5. 点「保存并启动同步」，状态出现「已连上桌面端」即配对成功。

升级时**先升桌面、再升手机**：桌面兼容旧手机的 v1 明文；反向升级不会丢数据，
但新手机的消息会被旧桌面拒收，同步中断到桌面升级为止。

## 日常使用

- 最小化或关闭窗口都会收进托盘：界面进程退出，守护进程与托盘图标继续收码；托盘左键/右键
  「显示窗口」或再次双击 `WinPing.exe` 重新打开。界面里可关掉「关闭窗口时最小化到托盘」，
  那样关窗会连守护进程一起退出。
- 托盘右键菜单还可切换开机自启或退出。
- 监听端口可随时在窗口点「修改端口」更换，立即生效并记住；换完手机端「桌面端地址」也要同步改
  （或重新点一次自动发现）。启动时端口被占用同样会弹窗要求换端口。
- 历史区点「清空历史」并确认后，桌面端保存的验证码记录会被删除，不可撤销。
- 手机端停止同步后，已收短信仍在队列里，下次启动继续补发。

## 数据与隐私

| 数据 | 位置 |
|---|---|
| 桌面历史 | `%USERPROFILE%\.winping\history.jsonl`（最近 300 条） |
| 配对密钥 | `%USERPROFILE%\.winping\pairing-key.txt` |
| 监听端口 | `%USERPROFILE%\.winping\port.txt`（界面改过的端口，下次启动沿用） |
| 托盘偏好 | `%USERPROFILE%\.winping\tray-resident.txt`（单实例锁用系统命名互斥量，不落文件） |
| 手机待发队列 | 应用私有目录 `outbox.jsonl` / `outbox.seq` |

- 全程不经过任何服务器，配对密钥本身不上网；短信正文与验证码加密后传输（AES-256-GCM，
  密钥由配对密钥经 HKDF-SHA256 派生）。
- 历史、队列与密钥只写在本机。

## 排障

| 现象 | 处理 |
|---|---|
| 「没有发现桌面端」 | 确认同一网段（无 VLAN/访客网络隔离）；放行 Windows 防火墙的 UDP 8871；桌面没加 `-beacon false` |
| 一直「未连上桌面端」 | 检查地址与端口；放行防火墙 TCP 8870；手机端地址里的 IP 要是电脑的局域网 IP |
| 收到短信但电脑没反应 | 先看通知使用权是否已授；「还有 N 条待发送」一直不减，多为两端密钥不一致（重填或刷新密钥） |
| 桌面弹「监听端口被占用」 | 在弹窗或窗口里「修改端口」，手机端地址跟着改 |
| 手机重启后不同步 | 打开一次应用让前台服务重新拉起；确认电池优化没有冻结 WinPing |

## 从源码构建

需要 JDK 21、Android SDK（compileSdk 36）与 Go 1.27+。

```powershell
# 安卓 APK（签名读仓库根 keystore.properties，本地自建；缺失则不签名，仍可出包）
.\gradlew.bat :androidApp:assembleRelease

# 桌面守护进程（Go，原生二进制；-H=windowsgui 去掉控制台窗口，-s -w 去掉符号与调试信息）
go build -ldflags "-H=windowsgui -s -w" -o output\windows\WinPing\WinPing.exe .\daemon\cmd\winping-daemon

# 桌面界面 app image（Compose）
.\gradlew.bat :desktopApp:createDistributable
```

安卓产物落在 `androidApp/build/outputs/apk/release/`；桌面界面产物落在
`desktopApp/build/compose/binaries/main/app/WinPingUI/`。桌面交付目录 `output/windows/WinPing/`
需同时含守护进程 `WinPing.exe` 与界面 `WinPingUI.exe`（及其 `app/`、`runtime/`）——守护进程靠
**同目录相邻的 `WinPingUI.exe`** 拉起界面，二者缺一不可。

质量检查（CI 跑同一套，见 [ci.yml](.github/workflows/ci.yml)）：

```powershell
.\gradlew.bat ktlintCheck :core:jvmTest :desktopApp:test :androidApp:testDebugUnitTest
# Go 守护进程侧测试与静态检查
cd daemon; go test ./...; go vet -unsafeptr=false ./...; cd ..
```

### 桌面端可选启动参数

默认值即可用，调试或多实例场景才需要：

```
WinPing.exe [-key 密钥] [-port 8870] [-host 0.0.0.0] [-path /sms]
            [-clipboard CODE|MESSAGE] [-history 路径] [-history-limit 300]
            [-beacon false] [-beacon-port 8871]
```

密钥也可用环境变量 `WINPING_KEY` 提供。显式传入的密钥会统一落盘，之后双击启动沿用同一份。
`-port` 只覆盖本次启动；界面里改过的端口会落盘，下次启动沿用。

## 文档

- [ARCHITECTURE.md](ARCHITECTURE.md)：分层、协议契约、ADR 与安全边界——**为什么这样设计**。
- `进度/`：开发进度、审查记录、规范与验收标准（本地维护）。

本文只讲**怎么用、怎么跑、怎么排障**；设计动机与契约见 ARCHITECTURE.md。
