package io.winping.android.transport

import android.util.Log
import io.winping.android.config.EndpointPolicy
import io.winping.core.Envelope
import io.winping.core.ProtocolDefaults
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

/** 鉴权被对端明确拒绝：可达但配对密钥不对，应改配置。 */
class KeyRejectedException : IllegalStateException("pairing key rejected by desktop")

/** 鉴权窗口内未完成握手：多半是网络不通/防火墙，与密钥无关。 */
class UnreachableException(timeoutMs: Long) : IllegalStateException("unreachable within ${timeoutMs}ms")

/**
 * 出站适配器之一：局域网 WebSocket 客户端，负责建连鉴权、发信封、等 ACK。
 * 只搬运信封，不负责加密：加密封装由 core 的 `EncryptedTransport` 统一施加（见 README「架构设计」§3.2）。
 */
class WebSocketTransport(
    private val url: String,
    private val pairingKey: String,
    private val deviceId: String,
    /** 鉴权等待上限；发现流程的探活用更短的值，避免逐台等满业务超时。 */
    private val authTimeoutMs: Long = AUTH_TIMEOUT_MS,
) : Transport {

    override val name: String = "lan-websocket"

    override val route: String = Envelope.ROUTE_LAN

    /**
     * 逐 transport 新建会在配置重建/探活时累积线程与连接。
     */
    private val client: OkHttpClient = LanHttpClient.shared

    private val open = AtomicBoolean(false)

    private data class Ack(
        val stored: Boolean,
        val mode: String,
        val retryable: Boolean = true,
        val reason: String = "",
        val unavailable: Boolean = false,
    )

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var authResult: CompletableDeferred<Boolean> = CompletableDeferred()

    @Volatile
    private var authRejected = false

    /**
     * 连接代数，每次 [connect] 自增：旧 socket 的回调可能在途，
     * 用它判定归属，防止误 complete 新连接的 [authResult]。
     */
    @Volatile
    private var generation: Int = 0

    private val pendingAcks = ConcurrentHashMap<String, CompletableDeferred<Ack>>()

    override suspend fun connect() {
        // 先关旧连接再建新：否则旧 socket 回调在途，会污染新连接的鉴权结果。
        close()

        authResult = CompletableDeferred()
        authRejected = false
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, Listener(++generation))

        val ok = withTimeoutOrNull(authTimeoutMs) { authResult.await() } ?: false
        if (!ok) {
            close()
            if (authRejected) throw KeyRejectedException() else throw UnreachableException(authTimeoutMs)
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
            ack == null || ack.unavailable -> SendResult.Unavailable(ack?.reason ?: "ack timeout")
            ack.stored -> SendResult.Acked(copiedMode = ack.mode)
            else -> SendResult.Rejected(ack.reason.ifBlank { "peer did not store message" }, retryable = ack.retryable)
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
        if (pendingAcks.isNotEmpty()) {
            Log.i(TAG, "failPending: $reason（${pendingAcks.size} 条待 ACK）")
        }
        for (id in pendingAcks.keys.toList()) {
            // 以「未落地」收尾让调用方留队重试；不能用 cancel()，那会抛 CancellationException 掀翻调用方协程。
            pendingAcks.remove(id)?.complete(Ack(stored = false, mode = "", reason = reason, unavailable = true))
        }
        if (reason.isNotEmpty() && !authResult.isCompleted) {
            authResult.complete(false)
        }
    }

    private inner class Listener(private val gen: Int) : WebSocketListener() {

        private fun stale(): Boolean = gen != generation

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (stale()) return
            open.set(true)
            webSocket.send(Protocol.encode(Frame.Auth(key = pairingKey, deviceId = deviceId)))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (stale()) return
            val frame = runCatching { Protocol.decode(text) }.getOrElse { cause ->
                // 解码错误要留日志，不能静默吞掉；只记帧长，绝不记正文 —— 正文里有验证码原文。
                Log.w(TAG, "drop undecodable frame (${text.length}ch): ${cause.message}")
                return
            }
            when (frame) {
                is Frame.AuthOk -> authResult.complete(true)
                is Frame.AuthErr -> {
                    Log.w(TAG, "pairing rejected: ${frame.reason}")
                    authRejected = true
                    authResult.complete(false)
                }
                is Frame.Ack -> {
                    pendingAcks.remove(frame.id)
                        ?.complete(
                            Ack(
                                stored = frame.stored,
                                mode = frame.mode,
                                retryable = frame.retryable,
                                reason = frame.reason,
                            ),
                        )
                }
                else -> Log.i(TAG, "ignore unsupported frame: ${frame::class.simpleName}")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (stale()) return
            open.set(false)
            failPending("connection closed: $reason")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (stale()) return
            open.set(false)
            failPending("connection failed: ${t.message.orEmpty()}")
        }
    }

    private companion object {
        const val TAG = ProtocolDefaults.LOG_TAG

        const val AUTH_TIMEOUT_MS = 10_000L
        const val ACK_TIMEOUT_MS = 8_000L
        const val CLOSE_NORMAL = 1000
    }
}

/**
 * 局域网 WebSocket 共用的 OkHttpClient，必须进程内单例。
 * 单个 WebSocket 关闭只该关 socket，不该销毁 client。
 */
internal object LanHttpClient {
    val shared: OkHttpClient = OkHttpClient.Builder()
        // 心跳仅兜底探活（断链靠 ACK 超时发现），60s 足够；太频在空闲期白耗电。
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> {
                val addresses = okhttp3.Dns.SYSTEM.lookup(hostname)
                if (addresses.isEmpty() || addresses.any { !EndpointPolicy.isLocalInetAddress(it) }) {
                    throw java.net.UnknownHostException("not a local network address")
                }
                return addresses
            }
        })
        .pingInterval(60, TimeUnit.SECONDS)
        // 短信连接靠 ACK 判断存活，读超时必须关闭，否则长空闲会被 OkHttp 误杀。
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
}
