# WinPing 架构

手机收到验证码，经局域网自动同步到电脑剪贴板。本项目是**端口-适配器（六边形）**架构的一次独立实现。

## 1. 一句话原则

> **手机是唯一的业务所有者，电脑是无状态落地端，传输是可插拔的。**

这句话决定了所有边界划分。手机端完成提取、去重、编号、排队；电脑端只把信封写进剪贴板和历史文件，不做任何业务决策；两端之间的一切通信都通过 `Transport` 端口，局域网 WebSocket 和未来的云端中转是这个端口的两个平级实现。

## 2. 模块结构

```
WinPing/
├── core/          Kotlin Multiplatform（commonMain + androidMain + jvmMain）
│                  Envelope  Ports  Outbox  Deduplicator  ScoringCodeExtractor
│                  protocol/Frame  data/JsonlOutboxStore
├── androidApp/    Android 应用（Compose Material 3）
│                  SmsBroadcastSource  InboxPollSource
│                  WebSocketTransport  CloudTransport(预留)  SyncService
├── desktopApp/    JVM 桌面应用（Compose Desktop Material 3）
│                  BridgeServer  ClipboardSink  HistorySink  UdpBeacon
└── protocol/      envelope.schema.json —— 跨语言 wire 契约
```

**`core` 是 `commonMain`，两端共用同一份实现。** 这是选 Kotlin Multiplatform 的全部理由：业务规则（提取、判重、编号、队列语义、JSONL 持久化）只有一份，不存在"两端各写一份然后漂移"的问题。

## 3. 分层

```
┌─────────────────────────────────────────────────────────┐
│ 入站适配器        androidApp/source/                      │
│   SmsBroadcastSource   InboxPollSource   NotificationSmsSource│
└───────────────────────────┬─────────────────────────────┘
                            │ RawSms
┌───────────────────────────▼─────────────────────────────┐
│ 核心（commonMain，零平台依赖）        core/               │
│   Deduplicator   ScoringCodeExtractor   Outbox           │
│   Envelope   protocol/Frame   data/JsonlOutboxStore      │
│   ports: SmsSource / Transport / OutboxStore / Clock     │
└───────────────────────────┬─────────────────────────────┘
                            │ Envelope
┌───────────────────────────▼─────────────────────────────┐
│ 出站适配器     androidApp/transport   desktopApp/sink     │
│   WebSocketTransport   CloudTransport(预留)              │
│   BridgeServer   ClipboardSink   HistorySink             │
└─────────────────────────────────────────────────────────┘
```


平台差异收敛到一个共享源集 `core/src/jvmCommonMain/` —— Android 与桌面两个 target 都是 JVM，共用同一份实现：

| 文件 | 作用 |
|---|---|
| `jvmCommonMain/.../Time.jvmCommon.kt` | `systemTimeMillis()` 一行，一个 `actual` 服务两个 target |
| `jvmCommonMain/.../JvmTextFile.kt` | `java.io.File` 版 `TextFile` 适配器，纯 I/O |

`androidMain` 与 `jvmMain` 目前为空，只在需要真正分化时才往里放代码。持久化语义（JSONL 编解码、坏行容错、裁剪）在 `data/EnvelopeLines.kt` 与 `data/JsonlOutboxStore.kt`，两端共用一份。

## 4. 核心契约

### 4.1 Envelope

```json
{
  "v": 1,
  "id": "android-8f2a-42",
  "deviceId": "android-8f2a",
  "seq": 42,
  "sentAt": 1760000000000,
  "from": "1069000xxxx",
  "body": "您的验证码是 123456，5 分钟内有效",
  "code": "123456",
  "route": "lan"
}
```

`id` 与 `seq` 是演进的关键：

- `id` 由 `deviceId + seq` 组成，天然全局唯一。将来 LAN 与云端同时在线，同一条短信可能从两条通道各到达一次，落地端按 `id` 幂等去重。
- `seq` 设备维度单调递增。云端中转只需存 `(deviceId, seq)` 就能做缺口检测和断线补发，不需要额外的队列协议。

### 4.2 控制帧

`core/protocol/Frame.kt` 是唯一的帧定义，两端共用。

| 方向 | 帧 | 说明 |
|---|---|---|
| 手机→PC | `{"type":"auth","key":"…","deviceId":"…"}` | 配对密钥鉴权，常量时间比较 |
| PC→手机 | `{"type":"auth_ok","session":"…"}` / `{"type":"auth_err","reason":"…"}` | |
| 手机→PC | `{"type":"sms","envelope":{…}}` | |
| PC→手机 | `{"type":"ack","id":"…","stored":true,"mode":"CODE"}` | 落地成功后才回 ACK；`mode` 是桌面端实际复制的内容类型 |

**没有 ping / pong 帧**：两端都不发起的控制帧是死协议面，保活由 OkHttp `pingInterval` 与 TCP keepalive 承担。

`stored=false` 是一个**必须区分**的信号：对端收到了但没落地（磁盘满、剪贴板被占用）。手机端把它与"连不上"同样对待——消息留在队列里重试，绝不因为"发出去了"就出队。

## 5. 四个刻意的架构决策（ADR）

### ADR-001 业务只在手机端，桌面端是无状态 Sink

- **决策**：验证码提取、去重、编号全部在手机完成并固化进 `Envelope`；桌面端不再做二次提取。
- **取舍**：桌面端离线时无法"本地兜底"，但换来零重复逻辑。若两端各维护一份提取正则，两份实现迟早漂移，最终没人能说清哪份是准的——这正是要避免的。
- **后果**：提取规则变更只需发一次手机端更新；桌面端可以是极薄的落地器，甚至未来的浏览器扩展 / CLI。

### ADR-002 传输是端口，LAN 与云端平级

- **决策**：`interface Transport` 定义 `connect() / send() / isOpen() / close()`，LAN WebSocket 与云端中转都是它的实现。
- **取舍**：多一层间接。但云端接入时**核心零改动**，只新增一个适配器。注意网络拓扑是反的——局域网里 PC 是服务端（监听 8870），云端里 PC 是客户端（连出去订阅），所以绝不能把"服务端/客户端"写死进核心。
- **后果**：可以用同一套 conformance 测试跑两个适配器。组装根 `SyncService.transportFor()` 是唯一的分叉点：`ws://` 走局域网，`winping-cloud://` 走云端；换传输不改 `core`，也不改其它适配器。

### ADR-003 不引入第三方框架与中间件

- **决策**：核心只用 kotlinx-coroutines + kotlinx-serialization；Android 端加 OkHttp；桌面端加一个 WebSocket 库。UI 用 Compose Material 3。不引入 Spring / Kafka / Redis / 跨端框架。
- **取舍**：没有分布式能力，无法秒级扩展到百万设备。但当前是个人工具，**架构复杂度必须匹配业务规模**。
- **后果**：真要上量时，是加一个 `CloudTransport` 适配器 + 一个中转服务，而不是重写。Compose 与 WebSocket 库不算「中间件」。

### ADR-004 用 Kotlin Multiplatform，而不是双端各自实现

- **决策**：`core` 放进 `commonMain`，Android 与桌面共用同一份领域代码。
- **取舍**：比"Android 用 Kotlin、桌面用 Go"多一套 KMP Gradle 配置；桌面端要带 JVM 运行时（`jpackage` 打包约 40-60MB），不再是单个静态二进制。
- **后果**：协议、提取规则、队列语义、持久化语义**只有一份**，端口抽象的收益真正落地。新增平台（iOS / CLI）只需补适配器，`core` 原样复用。如果哪天体积成为硬指标，`core` 的接口边界还在，把桌面端换回 Go 只动适配器层。

## 6. 扩展点与改动范围

| 需求变化 | 需要改动 | 核心是否变 |
|---|---|---|
| 接入云端服务器 | 新增 `CloudTransport` + 云端中转服务 | 否 |
| 新增短信来源（RCS、应用号、通知） | 新增一个 `SmsSource` 实现 | 否 |
| 存储升级（JSONL → SQLite） | 替换 `JsonlOutboxStore` / `TextFile` 实现 | 否 |
| 桌面端形态（窗口 → 托盘 → CLI） | 替换 `desktopApp/ui` | 否 |
| 新增平台（iOS / 浏览器扩展） | 补适配器，`core` 直接复用 | 否 |
| 协议升级 | `Envelope.v` 递增，适配器内协商 | 否（仅 `Envelope`） |
| 双通道路由（LAN 优先，失败回落云） | 核心里的一个选择策略 | 是，但只此一处 |

## 7. 安全

- 局域网：配对密钥（PSK）+ `MessageDigest.isEqual` 常量时间比较，全程不联网。
- **云端接入前必须补端到端加密**。当前信封是明文 JSON，局域网可以接受，跨公网不行。
- `seq` + `id` 的设计让中转服务不需要理解短信内容就能存储转发，配合加密可以做到"中转不可读"。

## 8. 明确不做的事

- 不上微服务。Android、桌面、云端各自是**模块化单体**。
- 不做 UDP 剪贴板嗅探、二维码配对等仪式感功能。配对 = 双端手动填同一个密钥。
- 不给局域网加重试队列。现有"落盘 → 发送 → ACK 才出队"已足够。
- 不为云端写业务实现。`CloudTransport` 只是一个抛 `UnsupportedOperationException` 的空壳，但**已经接进组装根**（按 endpoint scheme 路由），是可达的扩展点而不是死代码。

## 9. UI 约定

面向所有 UI 表面（Android 客户端、桌面端状态窗口、后续控制台）的硬性约定：

| 约定 | 要求 |
|---|---|
| 组件来源 | **Compose Material 3**（Android 用 `compose-bom`，桌面用 JetBrains Compose） |
| 图标 | 一律 `Icons.Outlined.*`。Android 可用 Material Icons Extended；桌面端只用 `material-icons-core` 自带图标——extended 是 36MB 全集 jar，桌面端没有 R8 可裁 |
| 主题 | `MaterialTheme` 设计变量，业务组件里不出现色值常量 |
| 页面承载 | 不用 WebView / H5 页面承载主交互 |

**四条禁令**：

1. **不手写 CSS / 不手绘样式**。设计变量走 `MaterialTheme.colorScheme`，业务代码里不出现 `Color(0x…)` 这类硬编码。
2. **禁止 emoji 充当图标**。按钮、状态位、空态、列表前缀一律用 `Icons.Outlined.*`；emoji 在不同平台渲染不一致、无法换色、无法承载可访问性语义。
3. **不用 WebView / H5 页面承载主交互**。能用 Compose 组件表达的就不要套网页。
4. **新 UI 面先看 Material 3 组件够不够**。够就直接拼，不够才考虑自定义，且自定义必须复用 `MaterialTheme` 的设计变量。

两端统一用 Compose，是因为 ADR-004 已经把技术栈收到 Kotlin 单语言了——再引第二套 GUI 框架是自找麻烦。

## 10. 代码规范

规范的**可执行真源是仓库根的 `.editorconfig` + ktlint**（`./gradlew ktlintCheck`，已进 CI），本节只是它的文字说明。两者不一致时以 `.editorconfig` 为准，并回头修订本节。

| 项 | 约定 |
|---|---|
| 代码风格 | IntelliJ IDEA 风格（`kotlin.code.style=official`），4 空格缩进、UTF-8、行宽 140。ktlint 规则调整改 `.editorconfig`，不逐处手改格式 |
| 注释 | **点到为止**：一句功能定位即可，能快速定位功能就行。避坑警告（删了会踩坑的）与语义契约压成一行保留；禁止历史沿革（"老实现…"）与大段设计动机叙事——动机归本文档 |
| 注释语言 | 中文 |
| 测试命名 | 描述式命名（反引号/中文方法名）允许，不受驼峰命名约束 |
| Source set | `commonMain` 零平台 import（不得出现 `java.*` / `android.*`）；平台差异只进 `jvmCommonMain`；`androidMain` / `jvmMain` 保持空，直到真正分化 |
| 契约唯一 | wire 结构（`Envelope` / `Frame` / `Beacon`）只在 `core/protocol` 定义一次；业务规则只在 `core`，适配器层不得二次实现（ADR-001） |
