package io.winping.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 按「发件人 + 正文」做时间窗去重。
 *
 * 同一条短信可能被多个来源适配器各报一次（例如系统广播和收件箱观察者同时触发），
 * 也可能是补发时重复到达。这里统一收敛，避免同一条验证码被写两次剪贴板。
 *
 * 用 [Mutex] 而不是平台锁，保证 common 代码可在协程环境下安全调用。
 */
class Deduplicator(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    /** 用结构化 key 而不是字符串拼接，天然避免分隔符歧义。 */
    private data class Key(val from: String, val body: String)

    private val seen = LinkedHashMap<Key, Long>(capacity, 0.75f, true)
    private val mutex = Mutex()

    suspend fun isDuplicate(raw: RawSms): Boolean = mutex.withLock {
        val now = raw.receivedAt
        evictExpired(now)

        val key = Key(raw.from, raw.body)
        if (seen.containsKey(key)) return@withLock true

        seen[key] = now
        while (seen.size > capacity) {
            val iterator = seen.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
        false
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
