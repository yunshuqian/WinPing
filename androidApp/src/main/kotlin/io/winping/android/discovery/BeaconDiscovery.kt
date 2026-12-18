package io.winping.android.discovery

import io.winping.android.transport.KeyRejectedException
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

internal fun endpointForHost(host: String, port: Int, path: String): String {
    val formattedHost = if (host.contains(':')) "[$host]" else host
    return "ws://$formattedHost:$port$path"
}

/** 按密钥匹配桌面端的发现结果：区分「没人广播」「连不上」与「有桌面端但密钥都对不上」。 */
sealed interface DiscoveryResult {
    data class Found(val endpoint: String) : DiscoveryResult

    data object NoDesktop : DiscoveryResult

    /** 听到了信标但握手连不上（网络/防火墙），与密钥无关。 */
    data object Unreachable : DiscoveryResult

    data object KeyMismatch : DiscoveryResult
}

/**
 * 局域网自动发现：按需监听桌面端 UDP 信标，收到可信信标即返回。
 * 主机取数据报源地址，不采信载荷里的 `host` —— 桌面端绑 0.0.0.0，照着通配地址连不上。
 */
class BeaconDiscovery(
    private val port: Int = ProtocolDefaults.BEACON_PORT,
    private val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
) {

    /**
     * 只返回**能用 [pairingKey] 握手成功**的桌面端：发现不止一台时逐个试，
     * 有对端明确拒密钥才算密钥错，全部连不上则报不可达。密钥本身不广播，只能靠一次真实握手验证。
     */
    suspend fun discoverMatching(pairingKey: String, deviceId: String): DiscoveryResult =
        withContext(Dispatchers.IO) {
            val probed = mutableSetOf<String>()
            var sawKeyReject = false
            val matched = try {
                listen { endpoint ->
                    if (!probed.add(endpoint)) {
                        false
                    } else {
                        when (authenticates(endpoint, pairingKey, deviceId)) {
                            Probe.Matched -> true
                            Probe.KeyRejected -> {
                                sawKeyReject = true
                                false
                            }
                            Probe.Unreachable -> false
                        }
                    }
                }
            } catch (e: CancellationException) {
                // 取消必须透传，否则界面关闭/服务销毁要拖到监听超时才结束。
                throw e
            } catch (_: Exception) {
                null
            }

            when {
                matched != null -> DiscoveryResult.Found(matched)
                probed.isEmpty() -> DiscoveryResult.NoDesktop
                sawKeyReject -> DiscoveryResult.KeyMismatch
                else -> DiscoveryResult.Unreachable
            }
        }

    private enum class Probe { Matched, KeyRejected, Unreachable }

    private suspend fun authenticates(endpoint: String, pairingKey: String, deviceId: String): Probe {
        val transport = WebSocketTransport(endpoint, pairingKey, deviceId, authTimeoutMs = PROBE_TIMEOUT_MS)
        return try {
            transport.connect()
            Probe.Matched
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is KeyRejectedException) Probe.KeyRejected else Probe.Unreachable
        } finally {
            transport.close()
        }
    }

    private suspend fun listen(accept: suspend (String) -> Boolean): String? {
        // 必须绑到信标端口：绑随机端口收不到发往 8871 的广播。
        DatagramSocket(null as SocketAddress?).use { socket ->
            socket.reuseAddress = true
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
        return endpointForHost(host, beacon.port, beacon.path)
    }

    private companion object {
        const val POLL_TIMEOUT_MS = 500

        /** 无对端时桌面端信标 10s 一发，窗口留 2s 余量，保证单次发现必能听到。 */
        const val DEFAULT_TOTAL_TIMEOUT_MS = 12_000L

        /** 探测握手只用于判断密钥是否匹配，不需要等满业务连接的超时。 */
        const val PROBE_TIMEOUT_MS = 3_000L

        /** 信标一帧远小于此值，超大数据报直接丢弃。 */
        const val MAX_PACKET_BYTES = 1024
    }
}
