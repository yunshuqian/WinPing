package io.winping.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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
    }

    companion object {
        const val VERSION = 1

        /** 消息实际走的传输适配器，仅用于可观测性。 */
        const val ROUTE_LAN = "lan"
        const val ROUTE_CLOUD = "cloud"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            isLenient = false
        }

        fun encode(envelope: Envelope): String =
            json.encodeToString(Envelope.serializer(), envelope)

        fun decode(raw: String): Envelope =
            json.decodeFromString(Envelope.serializer(), raw)
    }
}
