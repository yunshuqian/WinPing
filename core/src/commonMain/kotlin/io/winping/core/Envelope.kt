package io.winping.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 全项目唯一的 wire JSON 配置：`Envelope` / `Frame` / `Beacon` 共用这一份。
 *
 * 三处各写一份配置的后果是悄悄漂移 —— 例如只在一个地方调了 `isLenient`，
 * 或只在一处关掉 `ignoreUnknownKeys`，于是「同一个契约」在三处行为不同。
 *
 * `ignoreUnknownKeys = true` 是**刻意**的前向兼容：新增字段不应打挂旧版本。
 * 注意它与 `protocol/envelope.schema.json` 的 `additionalProperties: false` 有意不一致 ——
 * 契约对发送方严格、对接收方宽容。
 */
internal val WIRE_JSON = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    isLenient = false
}

/**
 * 端到端消息信封 —— 手机与桌面端之间唯一的业务数据结构。
 *
 * 设计要点见 ARCHITECTURE.md：
 *  - [id] 全局唯一，多通道并存时用于幂等去重；
 *  - [seq] 设备维度单调递增，云端中转据此做缺口检测与补发；
 *  - [code] 由手机端提取并固化，桌面端不再做二次识别（ADR-001）。
 *
 * 这个类在 `commonMain`，两端共用同一份实现 —— 这正是 KMP 存在的理由：
 * 没有第二份镜像，也就没有镜像漂移。
 */
@Serializable
data class Envelope(
    val v: Int = VERSION,
    val id: String,
    val deviceId: String,
    val seq: Long,
    val sentAt: Long,
    val from: String,
    val body: String,
    val code: String? = null,
    val route: String = ROUTE_LAN,
) {
    init {
        require(v == VERSION) { "unsupported envelope version: $v" }
        require(id.isNotBlank()) { "envelope id must not be blank" }
        require(seq > 0) { "seq must be positive" }
        require(body.length <= MAX_BODY_LENGTH) {
            "body too long: ${body.length} > $MAX_BODY_LENGTH"
        }
        // 与 schema 的 `route: enum [lan, cloud]` 对齐。老实现完全不校验 route，
        // 于是「跨语言 wire 契约」在代码侧没有任何约束（见审查 R-07）。
        require(route == ROUTE_LAN || route == ROUTE_CLOUD) {
            "unsupported route: $route"
        }
    }

    companion object {
        const val VERSION = 1

        /**
         * 正文长度上限。必须与 `protocol/envelope.schema.json` 的 `body.maxLength` 保持一致 ——
         * 两边不一是契约漂移，且会让「帧上限」缺乏可信的推导来源（见 R-08）。
         */
        const val MAX_BODY_LENGTH = 4096

        /** 消息实际走的传输适配器，仅用于可观测性。 */
        const val ROUTE_LAN = "lan"
        const val ROUTE_CLOUD = "cloud"

        fun encode(envelope: Envelope): String =
            WIRE_JSON.encodeToString(Envelope.serializer(), envelope)

        fun decode(raw: String): Envelope =
            WIRE_JSON.decodeFromString(Envelope.serializer(), raw)
    }
}
