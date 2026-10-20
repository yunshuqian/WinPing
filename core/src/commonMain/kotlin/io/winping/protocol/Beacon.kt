package io.winping.protocol

import io.winping.core.WIRE_JSON
import kotlinx.serialization.Serializable

/**
 * UDP 发现信标的载荷（wire 契约，与 [Frame] 同放 core/protocol/）。只带定位信息，绝不含短信内容。
 * 接收方只把载荷当参考，主机一律取数据报的源地址 —— 桌面端绑 `0.0.0.0` 时载荷里的 `host` 是通配地址。
 */
@Serializable
data class Beacon(
    val app: String,
    val host: String,
    val port: Int,
    val path: String,
) {
    companion object {
        fun encode(beacon: Beacon): String = WIRE_JSON.encodeToString(Beacon.serializer(), beacon)

        /** 收方容忍坏数据：信标丢了不该让接收进程崩掉。 */
        fun decode(raw: String): Beacon? = runCatching { WIRE_JSON.decodeFromString(Beacon.serializer(), raw) }.getOrNull()
    }
}
