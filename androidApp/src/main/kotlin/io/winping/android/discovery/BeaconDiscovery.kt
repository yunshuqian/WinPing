package io.winping.android.discovery

import io.winping.core.ProtocolDefaults
import io.winping.protocol.Beacon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException

/**
 * 局域网自动发现 —— 桌面端 UDP 信标的接收方（审查 R-10 里缺的那一半）。
 *
 * 只做**按需监听**：用户点「自动发现」时开一次 socket，收到一个可信信标就立刻收工。
 * 不做常驻监听 —— 常驻要么挂在前台服务里、要么自起后台线程，都不是这个便利层配付的成本。
 *
 * 主机一律取**数据报的源地址**，不采信载荷里的 `host`：桌面端默认绑 `0.0.0.0`，
 * 载荷里就是个通配地址，照着连必然连不上。
 */
class BeaconDiscovery(
    private val port: Int = ProtocolDefaults.BEACON_PORT,
    private val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
) {

    /** 返回可直接填入「桌面端地址」的 endpoint；超时或没有可信信标时返回 null。 */
    suspend fun discover(): String? = withContext(Dispatchers.IO) {
        runCatching { listen() }.getOrNull()
    }

    private fun listen(): String? {
        // 必须绑到信标端口：绑随机端口收不到发往 8871 的广播。
        DatagramSocket(null as SocketAddress?).use { socket ->
            socket.reuseAddress = true
            // 单次 receive 的超时，只为让循环能定期回头检查总超时。
            socket.soTimeout = POLL_TIMEOUT_MS
            socket.bind(InetSocketAddress(port))

            val buffer = ByteArray(MAX_PACKET_BYTES)
            val deadline = System.currentTimeMillis() + totalTimeoutMs

            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }

                val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                val beacon = Beacon.decode(text) ?: continue
                if (beacon.app != ProtocolDefaults.APP_ID) continue

                val host = packet.address?.hostAddress ?: continue
                return "ws://$host:${beacon.port}${beacon.path}"
            }
            return null
        }
    }

    private companion object {
        const val POLL_TIMEOUT_MS = 500
        const val DEFAULT_TOTAL_TIMEOUT_MS = 5_000L

        /** 信标只带定位信息，一帧远小于这个值；超出的数据报直接丢弃。 */
        const val MAX_PACKET_BYTES = 1024
    }
}
