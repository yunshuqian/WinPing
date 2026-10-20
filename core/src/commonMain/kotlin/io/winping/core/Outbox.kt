package io.winping.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 出站队列 —— 手机端的可靠性中枢。
 *
 * 流程：**先落盘，再发送，收到 ACK 才出队**。电脑离线时消息留在队列里，
 * 重连后按 [Envelope.seq] 升序补发。
 *
 * `seq` 由本类统一发放，保证设备维度单调递增。将来云端中转只要存 `(deviceId, seq)`
 * 就能做缺口检测，不需要再定义额外的队列协议（ADR-002）。
 *
 * 消息 id 直接由 `deviceId + seq` 组成：seq 的高水位由 [OutboxStore] 独立持久化，
 * **不随队列清空而归零**，因此 id 天然全局唯一，不需要额外的随机数发生器。
 */
class Outbox(
    private val store: OutboxStore,
    private val extractor: CodeExtractor,
    private val dedup: Deduplicator,
    private val clock: Clock,
    private val deviceId: String,
    /** 本设备实际使用的传输通道，由组装根按选定的适配器给出；仅用于可观测性。 */
    private val route: String = Envelope.ROUTE_LAN,
) {
    private val mutex = Mutex()
    private var nextSeq: Long = UNINITIALIZED

    /** 加工一条原始消息并入队；被判重时返回 null。 */
    suspend fun ingest(raw: RawSms): Envelope? = mutex.withLock {
        if (dedup.contains(raw)) return@withLock null

        val seq = allocateSeq()
        val envelope = Envelope(
            id = "$deviceId-$seq",
            deviceId = deviceId,
            seq = seq,
            sentAt = if (raw.receivedAt > 0) raw.receivedAt else clock.now(),
            from = raw.from,
            body = raw.body,
            code = extractor.extract(raw.body),
            route = route,
        )
        // 顺序即正确性：先落盘成功，再推进 seq 高水位，最后才记判重。
        // 任一步失败都不会留下「判重已记、消息却没落盘」的静默丢失（R-04），
        // 也不会产生 seq 空洞或被复用（R-01）。
        store.append(envelope)
        nextSeq = seq
        store.saveSeq(seq)
        dedup.remember(raw)
        envelope
    }

    /** 待发送列表，按 seq 升序。 */
    suspend fun pending(): List<Envelope> = mutex.withLock {
        store.load().sortedBy { it.seq }
    }

    /** 对端确认落地后移除。 */
    suspend fun ack(id: String): Unit = mutex.withLock {
        store.remove(id)
    }

    /**
     * 计算下一个可用 seq，**不改变任何状态**（调用方必须持有 [mutex]）。
     *
     * 取值取「持久化高水位」与「现存条目最大 seq」的较大者：前者保证队列清空后不归零，
     * 后者兼容高水位文件缺失（老版本升级上来的队列）。
     */
    private suspend fun allocateSeq(): Long {
        if (nextSeq == UNINITIALIZED) {
            nextSeq = maxOf(store.loadSeq(), store.load().maxOfOrNull { it.seq } ?: 0L)
        }
        return nextSeq + 1
    }

    private companion object {
        const val UNINITIALIZED = -1L
    }
}
