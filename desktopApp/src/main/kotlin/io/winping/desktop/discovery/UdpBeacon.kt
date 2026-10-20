package io.winping.desktop.discovery

import io.winping.core.ProtocolDefaults
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

/**
 * UDP 广播信标：让手机在局域网自动发现桌面端（可选便利层）。
 * 接收方在手机端 `BeaconDiscovery`（按需监听，见审查 R-10）。
 */
class UdpBeacon(
    private val port: Int,
    private val payload: String,
    everyMs: Long = ProtocolDefaults.BEACON_INTERVAL_MS,
    private val log: (String) -> Unit = {},
) {

    /** 广播间隔，低占用模式下由上层调慢；[run] 每轮重取，改完下一轮即生效。 */
    @Volatile
    private var intervalMs: Long = everyMs

    fun setIntervalMs(ms: Long) {
        intervalMs = ms
    }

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
     * 停止广播。**必须真的打断阻塞**（close socket + interrupt）：只置标志位会让线程
     * 睡满 sleep 才退出、socket 一直不释放（见审查 R-10 附注）。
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
                // 目标列表在启动时算一次：网卡拓扑变化极少，逐轮遍历不值得。
                val targets = broadcastTargets()

                while (running) {
                    for (target in targets) {
                        runCatching {
                            s.send(DatagramPacket(bytes, bytes.size, target))
                        }.onFailure {
                            // 主动 stop() 时 socket 已关闭会抛异常，不是故障，不该刷日志。
                            if (running) log("discovery: broadcast failed: ${it.message}")
                        }
                    }

                    try {
                        Thread.sleep(intervalMs)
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
     * 各网卡的子网定向广播地址（如 `192.168.31.255`，直接取 `InterfaceAddress.broadcast`）。
     * 不用全局广播 `255.255.255.255`：部分路由器/交换机会丢弃，Windows 防火墙还会按「入站」记一笔（见审查 R-37）。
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
