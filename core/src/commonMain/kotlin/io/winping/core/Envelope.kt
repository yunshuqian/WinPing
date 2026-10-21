package io.winping.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 全项目唯一的 wire JSON 配置，`Envelope` / `Frame` / `Beacon` 共用。
 * `ignoreUnknownKeys = true` 刻意做前向兼容；与 schema 的 `additionalProperties: false`
 * 有意不一致 —— 契约对发送方严格、对接收方宽容。
 */
internal val WIRE_JSON = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    isLenient = false
}

/**
 * 端到端消息信封 —— 手机与桌面之间唯一的业务数据结构（设计要点见 ARCHITECTURE.md）。
 * [id] 全局唯一做幂等去重；[seq] 单调递增供缺口检测；[code] 由手机端提取固化（ADR-001）。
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
    /** 端到端密文（base64），非空表示 body/code 已加密、两字段为占位空值；见 [Sealer]。 */
    val sealed: String? = null,
) {
    init {
        require(v in SUPPORTED_VERSIONS) { "unsupported envelope version: $v" }
        require(id.isNotBlank()) { "envelope id must not be blank" }
        require(seq > 0) { "seq must be positive" }
        require(body.length <= MAX_BODY_LENGTH) {
            "body too long: ${body.length} > $MAX_BODY_LENGTH"
        }
        // 与 schema 的 `route: enum [lan, cloud]` 对齐（审查 R-07）。
        require(route == ROUTE_LAN || route == ROUTE_CLOUD) {
            "unsupported route: $route"
        }
    }

    companion object {
        /** 当前发送版本。v2 起正文可能只存在于 `sealed` 里；旧端不认 v2 会整帧拒绝、手机留队重试（审查 R-39）。 */
        const val VERSION = 2

        /**
         * 接收端认可的版本。仍收 v1（旧手机明文）：发版顺序必须先桌面后手机，
         * 桌面升级后旧手机还能继续用；反过来新手机撞旧桌面会被拒收，不丢数据。
         */
        val SUPPORTED_VERSIONS = setOf(1, VERSION)

        /** 正文长度上限，必须与 `protocol/envelope.schema.json` 的 `body.maxLength` 一致（R-08）。 */
        const val MAX_BODY_LENGTH = 4096

        /** 消息实际走的传输适配器，仅用于可观测性。 */
        const val ROUTE_LAN = "lan"
        const val ROUTE_CLOUD = "cloud"

        fun encode(envelope: Envelope): String = WIRE_JSON.encodeToString(Envelope.serializer(), envelope)

        fun decode(raw: String): Envelope = WIRE_JSON.decodeFromString(Envelope.serializer(), raw)
    }
}
