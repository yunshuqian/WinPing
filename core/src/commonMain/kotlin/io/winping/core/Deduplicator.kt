package io.winping.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 按「发件人 + 正文」做时间窗去重，收敛多来源重复上报。
 * [contains] / [remember] 刻意拆两步：调用方把落盘放在中间，落盘失败时判重不生效，来源可重放。
 * 时间取自 [Clock]（各来源时间基准不一致）。
 * 已知取舍：窗口内内容完全相同的重复短信会被丢弃 —— 判重发生在业务加工之前，只能按此收敛。
 */
class Deduplicator(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val clock: Clock = SystemClock,
) {
    /** 结构化 key，避免拼接分隔符歧义。 */
    private data class Key(val from: String, val body: String)

    private val seen = LinkedHashMap<Key, Long>(capacity, 0.75f, true)
    private val mutex = Mutex()

    /** 只查询，不改变「已处理」状态。 */
    suspend fun contains(raw: RawSms): Boolean = mutex.withLock {
        val now = clock.now()
        evictExpired(now)
        seen.containsKey(Key(raw.from, raw.body))
    }

    /** 标记为已处理。调用方必须确认这条消息已经安全落地后再调。 */
    suspend fun remember(raw: RawSms): Unit = mutex.withLock {
        val now = clock.now()
        evictExpired(now)
        seen[Key(raw.from, raw.body)] = now
        while (seen.size > capacity) {
            val iterator = seen.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    private fun evictExpired(now: Long) {
        val iterator = seen.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value > windowMs) iterator.remove()
        }
    }

    private companion object {
        const val DEFAULT_WINDOW_MS = 5 * 60_000L
        const val DEFAULT_CAPACITY = 512
    }
}
