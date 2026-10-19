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
 * 消息 id 直接由 `deviceId + seq` 组成：seq 在本类内单调且持久延续，
 * 因此天然全局唯一，不需要额外的随机数发生器。
 */
class Outbox(
    private val store: OutboxStore,
    private val extractor: CodeExtractor,
    private val dedup: Deduplicator,
    private val clock: Clock,
    private val deviceId: String,
) {
    private val mutex = Mutex()
    private var nextSeq: Long = UNINITIALIZED

    /** 加工一条原始消息并入队；被判重时返回 null。 */
    suspend fun ingest(raw: RawSms): Envelope? = mutex.withLock {
        if (dedup.isDuplicate(raw)) return@withLock null

        val seq = allocateSeq()
        val envelope = Envelope(
            id = "$deviceId-$seq",
            deviceId = deviceId,
            seq = seq,
            sentAt = if (raw.receivedAt > 0) raw.receivedAt else clock.now(),
            from = raw.from,
            body = raw.body,
            code = extractor.extract(raw.body),
        )
        store.append(envelope)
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

    /** 调用方必须持有 [mutex]。 */
    private suspend fun allocateSeq(): Long {
        if (nextSeq == UNINITIALIZED) {
            nextSeq = store.load().maxOfOrNull { it.seq } ?: 0L
        }
        return ++nextSeq
    }

    private companion object {
        const val UNINITIALIZED = -1L
    }
}
