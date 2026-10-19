package io.winping.desktop.discovery

import io.winping.core.ProtocolDefaults
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * 让手机在局域网里自动找到桌面端。
 *
 * 这是一个可选的便利层 —— 拿掉它，手动填 IP 也完全能跑。
 */
class UdpBeacon(
    private val port: Int,
    private val payload: String,
    private val everyMs: Long = ProtocolDefaults.BEACON_INTERVAL_MS,
    private val log: (String) -> Unit = {},
) {

    @Volatile
    private var running = false

    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread(::run, "winping-beacon").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread = null
    }

    private fun run() {
        runCatching {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                val bytes = payload.encodeToByteArray()
                val target = InetSocketAddress(BROADCAST_ADDR, port)

                while (running) {
                    runCatching {
                        socket.send(DatagramPacket(bytes, bytes.size, target))
                    }.onFailure {
                        log("discovery: broadcast failed: ${it.message}")
                    }

                    try {
                        Thread.sleep(everyMs)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
            }
        }.onFailure {
            log("discovery: stopped: ${it.message}")
        }
    }

    private companion object {
        const val BROADCAST_ADDR = "255.255.255.255"
    }
}
