package io.winping.android.transport

import io.winping.core.Envelope
import io.winping.core.SendResult
import io.winping.core.Transport
import io.winping.protocol.Frame
import io.winping.protocol.Protocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 出站适配器之一：局域网 WebSocket 客户端。
 *
 * 职责只有三件：**建连并鉴权、发信封、等 ACK**。
 * 任何业务判断（提取 / 判重 / 顺序）都不在这里 —— 那是 `core` 的事。
 */
class WebSocketTransport(
    private val url: String,
    private val pairingKey: String,
    private val deviceId: String,
) : Transport {

    override val name: String = "lan-websocket"

    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val open = AtomicBoolean(false)

    /** 对端 ACK 的最小载体。 */
    private data class Ack(val stored: Boolean, val mode: String)

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var authResult: CompletableDeferred<Boolean> = CompletableDeferred()

    private val pendingAcks = ConcurrentHashMap<String, CompletableDeferred<Ack>>()

    override suspend fun connect() {
        authResult = CompletableDeferred()
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, Listener())

        val ok = withTimeoutOrNull(AUTH_TIMEOUT_MS) { authResult.await() } ?: false
        if (!ok) {
            close()
            throw IllegalStateException("pairing rejected or unreachable: $url")
        }
    }

    override suspend fun send(envelope: Envelope): SendResult {
        val socket = this.socket
        if (socket == null || !open.get()) return SendResult.Unavailable("not connected")

        val deferred = CompletableDeferred<Ack>()
        pendingAcks[envelope.id] = deferred

        if (!socket.send(Protocol.encode(Frame.Sms(envelope)))) {
            pendingAcks.remove(envelope.id)
            return SendResult.Unavailable("socket refused payload")
        }

        val ack = withTimeoutOrNull(ACK_TIMEOUT_MS) { deferred.await() }
        pendingAcks.remove(envelope.id)

        // 三种结果语义互斥，杜绝"发成功了但没落地"被当成成功。
        return when {
            ack == null -> SendResult.Unavailable("ack timeout")
            ack.stored -> SendResult.Acked(copiedMode = ack.mode)
            else -> SendResult.Rejected("peer did not store message")
        }
    }

    override fun isOpen(): Boolean = open.get()

    override fun close() {
        open.set(false)
        socket?.close(CLOSE_NORMAL, "client closing")
        socket = null
        failPending("transport closed")
    }

    private fun failPending(reason: String) {
        for (id in pendingAcks.keys.toList()) {
            // 以"未落地"收尾，调用方会留在队列里重试。
            // 不能用 cancel()：那会让 await() 抛 CancellationException 并掀翻调用方协程。
            pendingAcks.remove(id)?.complete(Ack(stored = false, mode = ""))
        }
        if (reason.isNotEmpty() && !authResult.isCompleted) {
            authResult.complete(false)
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            open.set(true)
            webSocket.send(Protocol.encode(Frame.Auth(key = pairingKey, deviceId = deviceId)))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = runCatching { Protocol.decode(text) }.getOrNull() ?: return
            when (frame) {
                is Frame.AuthOk -> authResult.complete(true)
                is Frame.AuthErr -> authResult.complete(false)
                is Frame.Ack -> {
                    pendingAcks.remove(frame.id)
                        ?.complete(Ack(stored = frame.stored, mode = frame.mode))
                }
                is Frame.Ping -> webSocket.send(Protocol.encode(Frame.Pong(frame.at)))
                else -> Unit
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            open.set(false)
            failPending("connection closed: $reason")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            open.set(false)
            failPending("connection failed: ${t.message.orEmpty()}")
        }
    }

    private companion object {
        const val AUTH_TIMEOUT_MS = 10_000L
        const val ACK_TIMEOUT_MS = 8_000L
        const val CLOSE_NORMAL = 1000
    }
}
