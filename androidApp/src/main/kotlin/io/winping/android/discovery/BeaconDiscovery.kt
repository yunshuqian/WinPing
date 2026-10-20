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
 * 局域网自动发现：按需监听桌面端 UDP 信标，收到可信信标即返回（审查 R-10）。
 * 主机取数据报源地址，不采信载荷里的 `host` —— 桌面端绑 0.0.0.0，照着通配地址连不上。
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

        /** 信标一帧远小于此值，超大数据报直接丢弃。 */
        const val MAX_PACKET_BYTES = 1024
    }
}
