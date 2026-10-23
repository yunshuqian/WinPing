# WinPing 架构

手机收到验证码，经局域网自动同步到电脑剪贴板。本项目是**端口-适配器（六边形）**架构的一次独立实现。

> 本文只回答「为什么这样分层、边界与契约是什么」。
> 安装、配对、日常使用、构建与排障见 [README](README.md)；代码 / UI / 构建规范与验收标准见本地
> `进度/规范与验收标准.md`；进度与审查记录也在本地 `进度/`。

## 1. 一句话原则

> **手机是唯一的业务所有者，电脑是无状态落地端，传输是可插拔的。**

这句话决定了所有边界划分。手机端完成提取、去重、编号、排队；电脑端只把信封写进剪贴板和历史文件，
不做任何业务决策；两端之间的一切通信都通过 `Transport` 端口，局域网 WebSocket 和未来的云端中转
是这个端口的两个平级实现。

## 2. 模块与分层

### 2.1 模块

```
WinPing/
├── core/          Kotlin Multiplatform（commonMain + jvmCommonMain）
│   ├── core/      Envelope  Ports  Outbox  Deduplicator  ScoringCodeExtractor
│   │               Sealer  EncryptedTransport  ProtocolDefaults
│   ├── protocol/  Frame  Beacon —— wire 结构唯一定义
│   └── data/      EnvelopeLines  JsonlOutboxStore  TextFile
├── androidApp/    Android 应用（Compose Material 3）
│   ├── source/    SmsBroadcastSource  InboxPollSource  NotificationSmsSource
│   ├── transport/ WebSocketTransport  TransportFactory  CloudTransport（预留）
│   ├── discovery/ BeaconDiscovery
│   ├── config/    EndpointPolicy
│   ├── ui/        ConfigScreen
│   └── 组装根     SyncService（状态、通知、重发现分别见
│                  SyncStatusPublisher / SyncNotifications / RediscoveryPolicy）
├── daemon/        Go 桌面守护进程（常驻托盘，原生二进制、无 JVM）
│   ├── internal/ws/         WS 服务端：收帧 → 解封 → 落地 → 回 ACK
│   ├── internal/crypto/     端到端加密（与 JVM AesGcmSealer 逐字节对齐）
│   ├── internal/sink/       剪贴板 / 历史 / 去重落地的 Go 实现
│   ├── internal/app/        单实例 / 信标 / 托盘 / 自启 / 端口切换 / 组装根
│   └── internal/ipc/        本机 IPC 服务端（UI 进程经它回调 daemon）
├── desktopApp/    Compose Desktop UI-only 进程（Material 3）
│   ├── ui/        App  Strings  Theme
│   ├── ipc/       IpcClient（连 daemon 的短连接客户端）
│   └── Main.kt    入口：只展示状态 + 下发操作，不碰剪贴板/历史/密钥
├── protocol/      envelope.schema.json —— 跨语言 wire 契约
└── README.md      「怎么用」；ARCHITECTURE.md（本文）「为什么这样设计」
```

桌面端是**双进程**（ADR-005）：Go 守护进程（daemon）常驻托盘承担全部收码/落地职责，
Compose 界面（desktopApp）只在需要看历史、改配置时被拉起，经本机 IPC 拿到快照并回发操作。
二者运行在同一交付目录，守护进程启动即一并拉起 UI。

**`core` 是 `commonMain`，两端共用同一份实现。** 这是选 Kotlin Multiplatform 的全部理由：业务规则
（提取、判重、编号、队列语义、JSONL 持久化）只有一份，不存在"两端各写一份然后漂移"的问题。

### 2.2 分层

```
┌─────────────────────────────────────────────────────────┐
│ 入站适配器        androidApp/source/                      │
│   SmsBroadcastSource   InboxPollSource   NotificationSmsSource│
└───────────────────────────┬─────────────────────────────┘
                            │ RawSms
┌───────────────────────────▼─────────────────────────────┐
│ 核心（commonMain，零平台依赖）        core/               │
│   Deduplicator   ScoringCodeExtractor   Outbox           │
│   Envelope   EncryptedTransport   protocol/Frame         │
│   data/JsonlOutboxStore                                  │
│   ports: SmsSource / Transport / OutboxStore / Clock     │
└───────────────────────────┬─────────────────────────────┘
                            │ Envelope
┌───────────────────────────▼─────────────────────────────┐
│ 出站适配器     androidApp/transport   daemon/internal/    │
│   WebSocketTransport   CloudTransport(预留)              │
│   ws 服务端   ClipboardSink   HistorySink（Go 实现）      │
└─────────────────────────────────────────────────────────┘
```

组装根只有两个：`SyncService`（手机）与 Go 守护进程（桌面，`daemon/internal/app/daemon.go`）。
界面、通知、托盘、单实例锁、端点校验、重发现策略都是组装根旁边的可替换零件，不反过来依赖核心。
桌面 Compose 进程不算组装根——它是纯展示壳，所有副作用都经本机 IPC 回发守护进程。

### 2.3 源集

平台差异收敛到一个共享源集 `core/src/jvmCommonMain/` —— Android 与桌面两个 target 都是 JVM，
共用同一份实现：

| 文件 | 作用 |
|---|---|
| `jvmCommonMain/.../Time.jvmCommon.kt` | `systemTimeMillis()` 一行，一个 `actual` 服务两个 target |
| `jvmCommonMain/.../JvmTextFile.kt` | `java.io.File` 版 `TextFile` 适配器，纯 I/O |
| `jvmCommonMain/.../AesGcmSealer.kt` | `Sealer` 的 JVM 实现，两端共用 |

`androidMain` 与 `jvmMain` 目前为空，只在需要真正分化时才往里放代码。持久化语义
（JSONL 编解码、坏行容错、裁剪）在 `data/EnvelopeLines.kt` 与 `data/JsonlOutboxStore.kt`，两端共用一份。

## 3. 核心契约

### 3.1 Envelope

```json
{
  "v": 2,
  "id": "android-8f2a-42",
  "deviceId": "android-8f2a",
  "seq": 42,
  "sentAt": 1760000000000,
  "from": "1069000xxxx",
  "body": "",
  "code": null,
  "sealed": "base64(nonce||ciphertext)",
  "route": "lan"
}
```

`sealed` 非空表示 `body` / `code` 已加密（两字段为占位空值）；未加密的信封 `sealed` 为
`null`，`body` / `code` 就是明文。加密由 core 的 `EncryptedTransport` 统一施加，与走哪条
传输无关，见 §3.2。

`id` 与 `seq` 是演进的关键：

- `id` 由 `deviceId + seq` 组成，天然全局唯一。将来 LAN 与云端同时在线，同一条短信可能从两条通道
  各到达一次，落地端按 `id` 幂等去重。
- `seq` 设备维度单调递增。云端中转只需存 `(deviceId, seq)` 就能做缺口检测和断线补发，
  不需要额外的队列协议。

`protocol/envelope.schema.json` 是 wire 的另一份表述，由 `EnvelopeSchemaTest` 与代码绑定：
字段、`required`、`v.const`、`body.maxLength` 任一处漂移都会测试失败。

### 3.2 端到端加密

- 端口：`core/commonMain/.../Sealer.kt`；实现有两份——JVM 的 `core/jvmCommonMain/.../AesGcmSealer.kt`
  与 Go 的 `daemon/internal/crypto/sealer.go`。二者共用同一套参数（salt/info/nonce 长度/tag 位数/Base64），
  加密产物逐字节互通；Go 侧用 RFC 5869 官方向量 + 与 JVM 同构的 `SealedContent` 形状钉死对齐。
- 算法：配对密钥经 HKDF-SHA256 派生 256-bit 密钥；AES-256-GCM，12 字节随机 nonce，
  wire 格式为 `Base64(nonce || ciphertext)`。
- 统一入口（所有环境）：手机端任何 `Transport` 都会被
  `core/commonMain/.../EncryptedTransport.kt` 包裹，`send()` 一律 `seal()` 后再交给具体适配器。
  `WebSocketTransport` 与未来的 `CloudTransport` 都不持有 `Sealer`，只搬运密文；
  新增传输只要实现 `Transport`，加密自动生效，不需要在适配器里再写一遍。
- 调用点：手机 `EncryptedTransport.send()` 封装；桌面守护进程 `daemon/internal/ws` 的 `unseal()` 解封。
  `Sink` 与历史文件只看到明文，密文不落盘。
- 云端预留：中转服务只存储/转发 `(deviceId, seq, sealed)`，不接触配对密钥；
  桌面端的云端订阅实现与 `ws` 服务端一样，用注入的 `Sealer.Open()` 解封即可。
- 密钥一致性：两端用同一配对密钥构造，密钥本身不上网；解不开说明密钥不匹配或密文被篡改，
  桌面回 `stored=false`，手机留在队列重试。
- **兼容窗口**：`Envelope.VERSION = 2`，接收端认可 `{1, 2}`。v2 起正文可能只存在于 `sealed`，
  旧桌面不认 v2，解码即抛 `IllegalArgumentException` → 不回 ACK → 手机留队重试，不会静默丢正文。
  因此**发版顺序固定为先桌面后手机**：桌面先升到 v2（仍收 v1 明文），手机再升，期间旧手机照常工作。

### 3.3 控制帧与投递语义

`core/protocol/Frame.kt` 是唯一的帧定义，两端共用。

| 方向 | 帧 | 说明 |
|---|---|---|
| 手机→PC | `{"type":"auth","key":"…","deviceId":"…"}` | 配对密钥鉴权，常量时间比较 |
| PC→手机 | `{"type":"auth_ok","session":"…"}` / `{"type":"auth_err","reason":"…"}` | |
| 手机→PC | `{"type":"sms","envelope":{…}}` | |
| PC→手机 | `{"type":"ack","id":"…","stored":true,"mode":"CODE"}` | 落地后才回 ACK；`mode` 是实际复制的内容类型（`CODE` / `MESSAGE`，**空串表示未复制**） |

**没有 ping / pong 帧**：两端都不发起的控制帧是死协议面，保活由 OkHttp `pingInterval` 与 TCP
keepalive 承担。

`stored=false` 是一个**必须区分**的信号：对端收到了但没落地（磁盘满、剪贴板被占用）。手机端把它与
"连不上"同样对待——消息留在队列里重试，绝不因为"发出去了"就出队。一轮 ACK 会在循环结束后
批量出队、只重写一次 outbox 文件。

**无验证码的短信不复制**（也不回退复制整条正文），但仍回 `stored=true` + `mode=""`：手机端出队，
历史文件照常记录这条短信。是否复制由信封里的 `code` 决定，桌面端不做二次提取（ADR-001）。

### 3.4 采集新鲜度与判重

三短信源的采集新鲜度窗口 `FRESH_WINDOW_MS`（30 分钟）与 `Deduplicator` 判重窗口同值：

- 通知监听在 `onListenerConnected` 时会重放全部存量通知，窗口外的直接丢弃；
- 断连期间刚到的新通知必须放行，否则监听重连就把它们永久吞掉；
- 重放与启动补收的消息靠同窗判重收敛，跨来源不会重复落地；
- 更老的短信按「过期码无需补收」跳过，不做 24 小时补拉。

## 4. 架构决策（ADR）

### ADR-001 业务只在手机端，桌面端是无状态 Sink

- **决策**：验证码提取、去重、编号全部在手机完成并固化进 `Envelope`；桌面端不再做二次提取。
- **取舍**：桌面端离线时无法"本地兜底"，但换来零重复逻辑。若两端各维护一份提取正则，两份实现
  迟早漂移，最终没人能说清哪份是准的——这正是要避免的。
- **后果**：提取规则变更只需发一次手机端更新；桌面端可以是极薄的落地器，甚至未来的浏览器扩展 / CLI。

### ADR-002 传输是端口，LAN 与云端平级

- **决策**：`interface Transport` 定义 `connect() / send() / isOpen() / close()`，LAN WebSocket 与
  云端中转都是它的实现。
- **取舍**：多一层间接。但云端接入时**核心零改动**，只新增一个适配器。注意网络拓扑是反的——
  局域网里 PC 是服务端（监听 8870），云端里 PC 是客户端（连出去订阅），所以绝不能把
  "服务端/客户端"写死进核心。
- **后果**：可以用同一套 conformance 测试跑两个适配器。`TransportFactory` 是唯一的分叉点：
  `ws://` / `wss://` 走 `WebSocketTransport`；`winping-cloud://` 是预留点，当前保存校验与组装根
  都会拒绝，待 `CloudTransport` 实现后再接回。换传输不改 `core`，也不改其它适配器。
  所有适配器都会被 `EncryptedTransport` 包裹，云端接回后自动获得与局域网相同的端到端加密。

### ADR-003 不引入第三方框架与中间件

- **决策**：核心只用 kotlinx-coroutines + kotlinx-serialization；Android 端加 OkHttp；
  Go 守护进程加一个 WebSocket 库（`coder/websocket`）与 `x/sys/windows`（托盘/剪贴板 Win32 直调）。
  UI 用 Compose Material 3。不引入 Spring / Kafka / Redis / 跨端框架。
- **取舍**：没有分布式能力，无法秒级扩展到百万设备。但当前是个人工具，**架构复杂度必须匹配业务规模**。
- **后果**：真要上量时，是加一个 `CloudTransport` 适配器 + 一个中转服务，而不是重写。
  Compose 与 WebSocket 库不算「中间件」。

### ADR-004 用 Kotlin Multiplatform，而不是双端各自实现

- **决策**：`core` 放进 `commonMain`，Android 与桌面共用同一份领域代码。
- **取舍**：比"Android 用 Kotlin、桌面用 Go"多一套 KMP Gradle 配置；桌面界面进程要带 JVM 运行时
  （jlink app-image 约 128MB），但常驻的守护进程是 Go 静态二进制（约 7.4MB），托盘态不再被 JVM 撑大。
- **后果**：协议、提取规则、队列语义、持久化语义**只有一份**，端口抽象的收益真正落地。
  新增平台（iOS / CLI）只需补适配器，`core` 原样复用。桌面常驻侧按 ADR-005 换成了 Go 守护进程，
  但 `core` 的接口边界不变；Go 侧 `internal/` 只重写了收码/落地胶水，业务规则仍归 `core`（手机端）。

### ADR-005 桌面端双进程：Go 守护进程常驻 + Compose UI 按需启动

- **决策**：桌面收码/落地职责全部下沉到 Go 编写的原生守护进程（托盘、WS 服务端、信标、剪贴板、
  历史、单实例、自启、端口切换、本机 IPC 服务端）；Compose 界面（`WinPingUI.exe`）只在需要时被
  拉起，经本机 TCP 短连接 IPC（随机端口 + 随机 token，落盘 `ipc.txt`）拿快照、回发操作。
  守护进程启动即拉起一次 UI，保留「双击 → 见窗」的体验。
- **取舍**：多一个进程、多一套 IPC 协议要维护；单实例锁从进程锁收敛为「守护进程锁」（UI 不再各自抢锁）。
  但换来常驻内存从 JVM 的百 MB 级降到原生二进制的约 20MB，且平台差异（托盘/剪贴板用 Win32 直调）
  不再拖累 UI 进程。
- **后果**：UI 进程变纯展示壳，`desktopApp` 删除了 `transport/`、`sink/`、`discovery/`、
  `SingleInstance`、`TrayNotifier`、`AutoStart`（逻辑迁入 daemon）；`daemon/internal/crypto` 与
  `daemon/internal/proto` 必须与 `core` 的加密与协议**逐字节对齐**，对齐由 Go 侧单测
  （RFC 5869 官方向量 + 封解往返 + WS 集成测）锁定。

## 5. 扩展点与改动范围

| 需求变化 | 需要改动 | 核心是否变 |
|---|---|---|
| 接入云端服务器 | 新增 `CloudTransport` + 云端中转服务 | 否（加密由 `EncryptedTransport` 自动覆盖） |
| 新增短信来源（RCS、应用号、通知） | 新增一个 `SmsSource` 实现 | 否 |
| 存储升级（JSONL → SQLite） | 替换 `JsonlOutboxStore` / `TextFile` 实现 | 否 |
| 桌面端形态（窗口 → 托盘 → CLI） | 改 `desktopApp/ui`（界面）+ `daemon/internal/app`（托盘/进程形态） | 否 |
| 新增平台（iOS / 浏览器扩展） | 补适配器，`core` 直接复用 | 否 |
| 协议升级 | `Envelope.v` 递增，适配器内协商 | 否（仅 `Envelope`） |
| 双通道路由（LAN 优先，失败回落云） | 核心里的一个选择策略 | 是，但只此一处 |

## 6. 安全边界

- 局域网：配对密钥（PSK）+ `MessageDigest.isEqual` 常量时间比较，全程不联网。
- 发现只认握手：UDP 信标谁都能伪造，`BeaconDiscovery` 只返回**用配对密钥握手成功**的桌面端；
  界面「自动发现」与 `SyncService` 自动重发现走同一条 `discoverMatching()`，只有握手通过才改 endpoint。
- 明文目标：保存前由 `EndpointPolicy` 做三层判定 —— scheme 白名单、回环拦截、明文 `ws://` 只放行
  RFC 1918 与 `.local`。组装根再按 scheme 兜底一次：未知 scheme 直接拒绝并保留原管道
  （`TransportFactory` 返回 `null`）。
- 端到端加密与版本兼容窗口见 §3.2。
- `seq` + `id` 的设计让中转服务不需要理解短信内容就能存储转发，配合加密可以做到"中转不可读"。
- 桌面端单实例锁 + 端口占用弹窗：不允许静默失败，也不允许残留实例占着端口。
