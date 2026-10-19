package io.winping.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * UDP 发现信标的载荷。
 *
 * 属于 wire 契约，所以和 [Frame] 一样放在 `core/protocol/` —— 谁发谁收都用同一份定义。
 * 只带定位所需的最少信息，**绝不含短信内容**。
 */
@Serializable
data class Beacon(
    val app: String,
    val host: String,
    val port: Int,
    val path: String,
) {
    companion object {
        private val json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }

        fun encode(beacon: Beacon): String =
            json.encodeToString(Beacon.serializer(), beacon)

        /** 收方容忍坏数据：信标丢了不该让接收进程崩掉。 */
        fun decode(raw: String): Beacon? =
            runCatching { json.decodeFromString(Beacon.serializer(), raw) }.getOrNull()
    }
}
