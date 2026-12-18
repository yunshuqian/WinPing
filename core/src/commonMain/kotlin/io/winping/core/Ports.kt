package io.winping.core

data class RawSms(
    val from: String,
    val body: String,
    val receivedAt: Long,
)

/** 入站来源端口。适配器只把外部事件翻译成 [RawSms]，不做业务判断。 */
interface SmsSource {
    val name: String
    fun start(onMessage: (RawSms) -> Unit)
    fun stop()
}

/** 一次发送的结果。三种语义互斥，调用方必须逐分支处理，不可只看外层类型。 */
sealed interface SendResult {
    /** 对端已确认落地，消息可以出队。[copiedMode] 是桌面端实际复制的内容类型。 */
    data class Acked(val copiedMode: String = "") : SendResult

    /** 对端收到了但没落地（磁盘满、剪贴板被占用等）。消息必须留在队列里重试。 */
    data class Rejected(val reason: String, val retryable: Boolean = true) : SendResult

    /** 当前不可达。消息必须留在队列里稍后重试。 */
    data class Unavailable(val reason: String) : SendResult
}

/**
 * 出站传输端口。局域网 WebSocket 与云端中转平级。
 * 两者拓扑相反（LAN 桌面是服务端、云端是客户端），故不假设谁监听谁。
 */
interface Transport {
    val name: String

    /** 本适配器实际走的通道，写进 [Envelope.route]。由适配器自己声明。 */
    val route: String

    suspend fun connect()

    suspend fun send(envelope: Envelope): SendResult

    fun isOpen(): Boolean

    fun close()
}

/**
 * 出站队列的持久化端口。
 * [loadSeq] / [saveSeq] 是 seq 高水位，刻意独立于队列内容：队列清空后仍须保留，否则重启 seq 归零、`id` 复用。
 */
interface OutboxStore {
    suspend fun load(): List<Envelope>
    suspend fun append(envelope: Envelope)

    /** 批量移除已 ACK 的信封：实现必须只做一次落盘，避免一轮补发产生 O(N²) 写放大。 */
    suspend fun removeAll(ids: Collection<String>)

    suspend fun loadSeq(): Long

    /** 推进高水位。只在信封确实落盘成功后调用。 */
    suspend fun saveSeq(seq: Long)
}

fun interface Clock {
    fun now(): Long
}

fun interface CodeExtractor {
    fun extract(body: String): String?
}
