package io.winping.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 出站队列 —— 手机端的可靠性中枢。流程：先落盘，再发送，收到 ACK 才出队；离线后按 [Envelope.seq] 升序补发。
 * `seq` 由本类统一发放并由 [OutboxStore] 独立持久化高水位（不随队列清零），故 `deviceId + seq` 即全局唯一 id。
 */
class Outbox(
    private val store: OutboxStore,
    private val extractor: CodeExtractor,
    private val dedup: Deduplicator,
    private val clock: Clock,
    private val deviceId: String,
    private val route: String = Envelope.ROUTE_LAN,
) {
    private val mutex = Mutex()
    private var nextSeq: Long = UNINITIALIZED

    /** 加工一条原始消息并入队；被判重或不是验证码短信时返回 null。 */
    suspend fun ingest(
        raw: RawSms,
        beforeEnqueue: (suspend () -> Unit)? = null,
        rollbackEnqueue: (suspend () -> Unit)? = null,
    ): Envelope? = mutex.withLock {
        if (dedup.contains(raw)) return@withLock null

        // 只收验证码短信：提不出码的通知/营销直接丢弃，不占 seq、不落盘、不上桌面。
        val code = extractor.extract(raw.body) ?: return@withLock null
        beforeEnqueue?.invoke()

        val seq = allocateSeq()
        val envelope = Envelope(
            id = "$deviceId-$seq",
            deviceId = deviceId,
            seq = seq,
            sentAt = if (raw.receivedAt > 0) raw.receivedAt else clock.now(),
            from = raw.from,
            body = raw.body,
            code = code,
            route = route,
        )
        // 顺序即正确性：先落盘、再推进 seq、最后记判重。
        try {
            store.append(envelope)
            nextSeq = seq
            store.saveSeq(seq)
            dedup.remember(raw)
        } catch (e: Exception) {
            // 已通过 contains 的新消息没有旧记录；只回滚 beforeEnqueue 本次写入，失败重放不会被吞。
            rollbackEnqueue?.invoke()
            throw e
        }
        envelope
    }

    suspend fun pending(): List<Envelope> = mutex.withLock {
        store.load().sortedBy { it.seq }
    }

    suspend fun ackAll(ids: Collection<String>): Unit = mutex.withLock {
        store.removeAll(ids)
    }

    /**
     * 计算下一个可用 seq，不改变任何状态（调用方须持有 [mutex]）。
     * 取「持久化高水位」与「现存条目最大 seq」的较大者：前者防队列清空后归零，后者兼容高水位文件缺失。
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
