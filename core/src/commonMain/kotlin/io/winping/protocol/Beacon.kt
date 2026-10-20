package io.winping.protocol

import io.winping.core.WIRE_JSON
import kotlinx.serialization.Serializable

/**
 * UDP 发现信标的载荷。
 *
 * 属于 wire 契约，所以和 [Frame] 一样放在 `core/protocol/` —— 谁发谁收都用同一份定义。
 * 只带定位所需的最少信息，**绝不含短信内容**。
 *
 * 现状（审查 R-10 / R-37 已闭环）：桌面端 [io.winping.desktop.discovery.UdpBeacon] 用 [encode]
 * 发子网定向广播（默认开启，`-beacon false` 可关）；
 * 手机端 `io.winping.android.discovery.BeaconDiscovery` 用 [decode] 按需监听，实现「自动发现」。
 * 注意接收方只把载荷当参考，主机一律取**数据报的源地址** —— 桌面端默认绑 `0.0.0.0`，
 * 载荷里的 `host` 是通配地址，照着连必然连不上。
 */
@Serializable
data class Beacon(
    val app: String,
    val host: String,
    val port: Int,
    val path: String,
) {
    companion object {
        fun encode(beacon: Beacon): String =
            WIRE_JSON.encodeToString(Beacon.serializer(), beacon)

        /** 收方容忍坏数据：信标丢了不该让接收进程崩掉。 */
        fun decode(raw: String): Beacon? =
            runCatching { WIRE_JSON.decodeFromString(Beacon.serializer(), raw) }.getOrNull()
    }
}
