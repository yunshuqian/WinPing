package io.winping.desktop.transport

import io.winping.core.Envelope
import io.winping.desktop.sink.LandResult
import io.winping.desktop.sink.Sink
import io.winping.protocol.Frame
import io.winping.protocol.Protocol
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.InetSocketAddress
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 局域网 WebSocket 入站适配器。
 *
 * 拓扑注意（ADR-002）：局域网里桌面是**服务端**，被手机连进来；
 * 将来的云端中转里桌面是**客户端**，主动连出去订阅。所以这里只负责
 * "收帧 → 交给 Sink → 回 ACK"，不把任何拓扑假设泄漏到 sink 或上层。
 */
class BridgeServer(
    private val bindAddress: InetSocketAddress,
    private val path: String,
    private val pairingKey: String,
    private val sink: Sink,
    private val log: (String) -> Unit = {},
) : WebSocketServer(bindAddress) {

    private class Session(var authed: Boolean = false)

    private val sessions = ConcurrentHashMap<WebSocket, Session>()
    private val secureRandom = SecureRandom()
    private val attempts = AttemptTracker()

    /** 监听就绪信号：onStart 成功则放行，服务器级错误（典型是端口绑定失败）则记下原因后放行。 */
    private val startLatch = CountDownLatch(1)

    @Volatile
    private var startFailure: Exception? = null

    /** 预计算摘要：比较时两侧都是定长 32 字节，不再泄露密钥长度。运行中可被 [updatePairingKey] 更换。 */
    @Volatile
    private var expectedKeyDigest: ByteArray = sha256(pairingKey)

    /**
     * 运行中更换配对密钥（界面「刷新密钥」）。新密钥立即对**后续握手**生效；
     * 已鉴权的既有连接不受影响，直到它们断开重连 —— 这是刻意的：刷新不该把正在用的手机踢下线，
     * 而是让「用户主动换钥匙」之后的新配对走新密钥。
     */
    fun updatePairingKey(newKey: String) {
        require(newKey.isNotEmpty()) { "pairing key must not be empty" }
        expectedKeyDigest = sha256(newKey)
    }

    override fun onStart() {
        log("transport/lan: listening on ${bindAddress.hostString}:${bindAddress.port}$path")
        startLatch.countDown()
    }

    /**
     * 等待监听就绪。成功返回 null；绑定失败或超时返回原因。
     *
     * `WebSocketServer.start()` 是异步的：绑定失败只会在 onError 里被回调，因此
     * 组装根必须等这个信号，否则会得到「窗口开着、却永远不监听」的假象（见进度 10-20 A.1）。
     */
    fun awaitReady(timeoutMs: Long): Exception? {
        if (!startLatch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            return SocketException("bind not ready within ${timeoutMs}ms")
        }
        return startFailure
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        if (handshake.resourceDescriptor != path) {
            log("transport/lan: rejected path ${handshake.resourceDescriptor}")
            conn.close()
            return
        }
        sessions[conn] = Session()
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
        sessions.remove(conn)
    }

    override fun onMessage(conn: WebSocket, message: String) {
        // 帧长上限是第一道防线，防止被当成大块数据通道耗内存。
        if (message.length > MAX_FRAME_CHARS) {
            log("transport/lan: frame too large (${message.length}), closing")
            conn.close()
            return
        }

        val frame = runCatching { Protocol.decode(message) }.getOrElse {
            log("transport/lan: bad frame: ${it.message}")
            return
        }
        val session = sessions[conn] ?: return

        when (frame) {
            is Frame.Auth -> handleAuth(conn, session, frame)
            is Frame.Sms -> handleSms(conn, session, frame)
            // 未知帧类型直接忽略，保证向前兼容。鉴权前没有别的可分支类型，
            // 这是**唯一**的入口守卫，任何新帧都不可能在未鉴权时被执行（见审查 R-30）。
            else -> Unit
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        log("transport/lan: socket error: ${ex.message}")
        // conn == null 是服务器级错误（端口绑定失败最常见）。启动尚未完成时记下原因，
        // 交给组装根决定报错退出；否则只是运行期的一次连接异常。
        if (conn == null) {
            if (startLatch.count > 0) startFailure = ex
            startLatch.countDown()
            return
        }
        sessions.remove(conn)
    }

    private fun handleAuth(conn: WebSocket, session: Session, frame: Frame.Auth) {
        val origin = remoteOrigin(conn)
        val now = System.currentTimeMillis()

        if (attempts.isLocked(origin, now)) {
            log("transport/lan: auth throttled from $origin")
            send(conn, Frame.AuthErr(reason = "too many attempts, try again later"))
            conn.close()
            return
        }

        if (!authorize(frame.key)) {
            attempts.recordFailure(origin, now)
            log("transport/lan: auth failed from $origin")
            send(conn, Frame.AuthErr(reason = "pairing key rejected"))
            conn.close()
            return
        }

        attempts.recordSuccess(origin)
        session.authed = true
        send(conn, Frame.AuthOk(session = newSessionId()))
        log("transport/lan: device ${frame.deviceId} authenticated")
    }

    private fun handleSms(conn: WebSocket, session: Session, frame: Frame.Sms) {
        // Frame.Sms.envelope 是非空类型，缺失字段会在 decode 阶段就被拒，这里不再做空判断。
        if (!session.authed) {
            conn.close()
            return
        }
        val envelope = frame.envelope

        val result = runCatching { sink.deliver(envelope) }
            .getOrElse { LandResult.failed(it.message ?: "deliver failed") }

        if (result.ok) {
            // 日志只留形态不留内容：正文里的验证码和发件人号码都是敏感信息。
            log(
                "transport/lan: seq=${envelope.seq} route=${envelope.route} " +
                    "from=${maskSender(envelope.from)} code=${describeCode(envelope.code)} " +
                    "body=${envelope.body.length}ch mode=${result.mode}"
            )
        } else {
            log("transport/lan: deliver failed: ${result.error}")
        }

        // 落地成功才回 ACK，手机端据此出队 —— 这是可靠性的全部来源。
        send(conn, Frame.Ack(id = envelope.id, stored = result.ok, mode = result.mode))
    }

    /** 常量时间比较，避免时序侧信道。两侧先摘要成定长，长度差异也不泄露。 */
    private fun authorize(key: String): Boolean =
        MessageDigest.isEqual(expectedKeyDigest, sha256(key))

    private fun send(conn: WebSocket, frame: Frame) {
        runCatching { conn.send(Protocol.encode(frame)) }
            .onFailure { log("transport/lan: write failed: ${it.message}") }
    }

    private fun newSessionId(): String {
        val bytes = ByteArray(SESSION_BYTES)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    private fun remoteOrigin(conn: WebSocket): String =
        conn.remoteSocketAddress?.address?.hostAddress ?: UNKNOWN_ORIGIN

    private companion object {
        const val SESSION_BYTES = 16

        /** JSON 字符串的最坏膨胀倍数：控制字符会被写成 `\uXXXX`，1 个字符变 6 个。 */
        const val JSON_MAX_ESCAPE_EXPANSION = 6

        /** 信封其余字段（id / deviceId / from / code …）与格式开销的余量。 */
        const val FRAME_OVERHEAD_CHARS = 512

        /**
         * 单帧字符上限。**从正文上限派生**，不再各自拍一个数：
         * `Envelope.MAX_BODY_LENGTH × 最坏转义膨胀 + 信封开销`。
         *
         * 老实现写死 8×1024，比「合法正文最坏展开后的大小」还小，会把合法信封误拒（见审查 R-08）。
         */
        const val MAX_FRAME_CHARS =
            Envelope.MAX_BODY_LENGTH * JSON_MAX_ESCAPE_EXPANSION + FRAME_OVERHEAD_CHARS

        const val UNKNOWN_ORIGIN = "?"

        fun sha256(value: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())

        /** 只保留后 4 位，足以区分号码又不泄露完整身份。 */
        fun maskSender(from: String): String =
            if (from.length <= 4) "*".repeat(4) else "*".repeat(from.length - 4) + from.takeLast(4)

        /** 只报位数，绝不写验证码本身。 */
        fun describeCode(code: String?): String =
            if (code.isNullOrEmpty()) "-" else "${code.length}d"
    }
}
