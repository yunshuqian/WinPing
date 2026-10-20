package io.winping.desktop.discovery

import io.winping.core.ProtocolDefaults
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

/**
 * 让手机在局域网里自动找到桌面端。
 *
 * 这是一个可选的便利层 —— 拿掉它，手动填 IP 也完全能跑。
 * 接收方在手机端的 `io.winping.android.discovery.BeaconDiscovery`（按需监听，见审查 R-10）。
 */
class UdpBeacon(
    private val port: Int,
    private val payload: String,
    private val everyMs: Long = ProtocolDefaults.BEACON_INTERVAL_MS,
    private val log: (String) -> Unit = {},
) {

    @Volatile
    private var running = false

    @Volatile
    private var socket: DatagramSocket? = null

    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread(::run, "winping-beacon").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 停止广播。**必须真的打断阻塞**：老实现只把标志位置 false，
     * 线程还要把 `Thread.sleep(2s)` 睡满才肯退出，socket 也一直不释放（见审查 R-10 附注）。
     */
    fun stop() {
        running = false
        socket?.let { runCatching { it.close() } }
        thread?.interrupt()
        thread = null
    }

    private fun run() {
        runCatching {
            DatagramSocket().use { s ->
                socket = s
                s.broadcast = true
                val bytes = payload.encodeToByteArray()
                // 目标列表在启动时算一次：网卡拓扑变化极少，逐轮遍历网卡不值得。
                val targets = broadcastTargets()

                while (running) {
                    for (target in targets) {
                        runCatching {
                            s.send(DatagramPacket(bytes, bytes.size, target))
                        }.onFailure {
                            // 主动 stop() 时会因 socket 已关闭而抛异常，这不是故障，不该刷日志。
                            if (running) log("discovery: broadcast failed: ${it.message}")
                        }
                    }

                    try {
                        Thread.sleep(everyMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }.onFailure {
            log("discovery: stopped: ${it.message}")
        }
        socket = null
    }

    /**
     * 定向广播目标列表。
     *
     * 老实现固定发 `255.255.255.255`：部分路由器 / 交换机会丢弃全局广播，
     * 而且 Windows 防火墙会把它按「入站」记一笔（见审查 R-37）。
     * 现在遍历网卡取各自的**子网定向广播地址**（如 `192.168.31.255`）——
     * 这正是 `InterfaceAddress.broadcast` 直接给出的值，不用手算掩码。
     * 一个都取不到时（网卡枚举受限 / 只有回环）退回全局广播兜底。
     */
    private fun broadcastTargets(): List<InetSocketAddress> {
        val directed = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }
                .mapNotNull { it.broadcast }
                .filterIsInstance<Inet4Address>()
                .distinct()
        }.getOrDefault(emptyList())

        val addresses = directed.ifEmpty { listOf(InetAddress.getByName(GLOBAL_BROADCAST)) }
        return addresses.map { InetSocketAddress(it, port) }
    }

    private companion object {
        const val GLOBAL_BROADCAST = "255.255.255.255"
    }
}
