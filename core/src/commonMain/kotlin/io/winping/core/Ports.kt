package io.winping.core

/**
 * 核心层对外声明的端口（依赖倒置）。
 *
 * `commonMain` 不依赖任何平台 API，因此下面这些接口可以被纯单元测试直接实现；
 * 具体技术细节（Android 广播、JVM 剪贴板、文件 I/O）全部在适配器层补齐。
 */

/** 一条尚未加工的外部消息（短信 / 通知 / 收件箱条目）。 */
data class RawSms(
    val from: String,
    val body: String,
    val receivedAt: Long,
)

/**
 * 入站来源端口。广播、收件箱、通知读取等都是它的适配器。
 * 适配器的唯一职责是「把外部事件翻译成 [RawSms]」，不做任何业务判断。
 */
interface SmsSource {
    val name: String
    fun start(onMessage: (RawSms) -> Unit)
    fun stop()
}

/**
 * 一次发送的结果。
 *
 * 刻意不设 `Sent(acked = false)` 这种自相矛盾的状态 —— 那正是丢消息的温床：
 * 调用方一旦只看外层类型就把它当成功处理，对端没落地的消息就被出队了。
 * 三种结果语义互斥，调用方必须逐个分支处理。
 */
sealed interface SendResult {
    /** 对端已确认落地，消息可以出队。[copiedMode] 是桌面端实际复制的内容类型。 */
    data class Acked(val copiedMode: String = "") : SendResult

    /** 对端收到了但没落地（磁盘满、剪贴板被占用等）。消息必须留在队列里重试。 */
    data class Rejected(val reason: String) : SendResult

    /** 当前不可达。消息必须留在队列里稍后重试。 */
    data class Unavailable(val reason: String) : SendResult
}

/**
 * 出站传输端口。局域网 WebSocket 与未来的云端中转都是它的适配器，彼此平级。
 *
 * 注意两者的网络拓扑是相反的：局域网里桌面是服务端，云端里桌面是客户端。
 * 因此这里只暴露「连上、发一条、关掉」的语义，绝不假设谁监听谁。
 */
interface Transport {
    val name: String

    /**
     * 本适配器实际走的通道（写进 [Envelope.route]）。由适配器自己声明，
     * 而不是让创建信封的一方去猜一个默认值 —— 否则云端落地时会静默说谎。
     */
    val route: String

    /** 建立连接并完成鉴权，失败抛异常。 */
    suspend fun connect()

    suspend fun send(envelope: Envelope): SendResult

    fun isOpen(): Boolean

    fun close()
}

/**
 * 出站队列的持久化端口。实现可以是 JSONL 文件 / SQLite / 纯内存。
 *
 * [loadSeq] / [saveSeq] 是 **seq 高水位**，刻意独立于队列内容：队列全部 ACK 后文件为空，
 * 若只能从「尚未 ACK 的条目」反推 seq，重启即归零 → `id` 复用 → 桌面端 key 冲突。
 */
interface OutboxStore {
    suspend fun load(): List<Envelope>
    suspend fun append(envelope: Envelope)
    suspend fun remove(id: String)

    /** 已发放过的最大 seq；从未发放过时返回 0。 */
    suspend fun loadSeq(): Long

    /** 推进高水位。只在信封确实落盘成功后调用。 */
    suspend fun saveSeq(seq: Long)
}

/** 时钟端口，便于测试注入固定时间。 */
fun interface Clock {
    fun now(): Long
}

/** 验证码提取端口。实现见 [ScoringCodeExtractor]。 */
fun interface CodeExtractor {
    fun extract(body: String): String?
}
