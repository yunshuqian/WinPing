package io.winping.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 按「发件人 + 正文」做时间窗去重。
 *
 * 同一条短信可能被多个来源适配器各报一次（例如系统广播和收件箱观察者同时触发），
 * 也可能是补发时重复到达。这里统一收敛，避免同一条验证码被写两次剪贴板。
 *
 * 查询与标记刻意拆成 [contains] / [remember] 两步：调用方可以把「落盘成功」放在两者之间，
 * 于是落盘失败时判重不生效，来源重放同一条短信仍会再试一次（而不是被静默吞掉）。
 *
 * 时间一律取自 [Clock]，不用来源给的 `receivedAt` —— 三个来源的时间基准并不一致
 * （广播用的是系统时刻、通知用的是 `postTime`、轮询用的是读取时刻）。
 *
 * 已知取舍：同一发件人在窗口内重复发送**内容完全相同**的短信（用户点两次「获取验证码」）
 * 会被当作重复丢掉。这是刻意的 —— 判重必须发生在业务加工之前，而此刻还拿不到
 * 服务端生成的一次性口令，只能按「发件人 + 正文」收敛。
 *
 * 用 [Mutex] 而不是平台锁，保证 common 代码可在协程环境下安全调用。
 */
class Deduplicator(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val clock: Clock = SystemClock,
) {
    /** 用结构化 key 而不是字符串拼接，天然避免分隔符歧义。 */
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
