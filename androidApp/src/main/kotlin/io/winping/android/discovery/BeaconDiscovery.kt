package io.winping.android.discovery

import io.winping.android.transport.WebSocketTransport
import io.winping.core.ProtocolDefaults
import io.winping.protocol.Beacon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException

/** 按密钥匹配桌面端的发现结果：区分「没人广播」与「有桌面端但密钥都对不上」。 */
sealed interface DiscoveryResult {
    data class Found(val endpoint: String) : DiscoveryResult

    data object NoDesktop : DiscoveryResult

    data object KeyMismatch : DiscoveryResult
}

/**
 * 局域网自动发现：按需监听桌面端 UDP 信标，收到可信信标即返回（审查 R-10）。
 * 主机取数据报源地址，不采信载荷里的 `host` —— 桌面端绑 0.0.0.0，照着通配地址连不上。
 */
class BeaconDiscovery(
    private val port: Int = ProtocolDefaults.BEACON_PORT,
    private val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
) {

    /** 返回信标给出的 endpoint（不校验密钥）；超时或没有可信信标时返回 null。 */
    suspend fun discover(): String? = withContext(Dispatchers.IO) {
        runCatching { listen(accept = null) }.getOrNull()
    }

    /**
     * 只返回**能用 [pairingKey] 握手成功**的桌面端：发现不止一台时逐个试，
     * 全部被拒才算密钥错。密钥本身不广播，只能靠一次真实握手验证。
     */
    suspend fun discoverMatching(pairingKey: String, deviceId: String): DiscoveryResult =
        withContext(Dispatchers.IO) {
            val probed = mutableSetOf<String>()
            val matched = runCatching {
                listen { endpoint ->
                    // 同一台设备会反复广播，只试一次；已试过且没成就不再重复握手。
                    if (!probed.add(endpoint)) {
                        false
                    } else {
                        authenticates(endpoint, pairingKey, deviceId)
                    }
                }
            }.getOrNull()

            when {
                matched != null -> DiscoveryResult.Found(matched)
                probed.isEmpty() -> DiscoveryResult.NoDesktop
                else -> DiscoveryResult.KeyMismatch
            }
        }

    /** 单次握手探活：鉴权帧被拒会立刻失败，超时多半是防火墙/不同网段。 */
    private suspend fun authenticates(endpoint: String, pairingKey: String, deviceId: String): Boolean {
        val transport = WebSocketTransport(endpoint, pairingKey, deviceId, authTimeoutMs = PROBE_TIMEOUT_MS)
        return try {
            transport.connect()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        } finally {
            transport.close()
        }
    }

    /** 收信标：没有 [accept] 时收到第一个就返回；否则每个**新**地址交给它判定，命中即返回。 */
    private suspend fun listen(accept: (suspend (String) -> Boolean)?): String? {
        // 必须绑到信标端口：绑随机端口收不到发往 8871 的广播。
        DatagramSocket(null as SocketAddress?).use { socket ->
            socket.reuseAddress = true
            // 单次 receive 的超时，只为让循环能定期回头检查总超时。
            socket.soTimeout = POLL_TIMEOUT_MS
            socket.bind(InetSocketAddress(port))

            val buffer = ByteArray(MAX_PACKET_BYTES)
            var deadline = System.currentTimeMillis() + totalTimeoutMs

            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }

                val endpoint = endpointOf(packet) ?: continue
                if (accept == null) return endpoint

                // 握手探活要几秒，不能算进「听信标的窗口」，否则多台桌面时后几台会被提前截断。
                val startedAt = System.currentTimeMillis()
                val ok = accept(endpoint)
                deadline += System.currentTimeMillis() - startedAt
                if (ok) return endpoint
            }
            return null
        }
    }

    private fun endpointOf(packet: DatagramPacket): String? {
        val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
        val beacon = Beacon.decode(text) ?: return null
        if (beacon.app != ProtocolDefaults.APP_ID) return null

        val host = packet.address?.hostAddress ?: return null
        return "ws://$host:${beacon.port}${beacon.path}"
    }

    private companion object {
        const val POLL_TIMEOUT_MS = 500
        const val DEFAULT_TOTAL_TIMEOUT_MS = 5_000L

        /** 探测握手只用于判断密钥是否匹配，不需要等满业务连接的超时。 */
        const val PROBE_TIMEOUT_MS = 3_000L

        /** 信标一帧远小于此值，超大数据报直接丢弃。 */
        const val MAX_PACKET_BYTES = 1024
    }
}
