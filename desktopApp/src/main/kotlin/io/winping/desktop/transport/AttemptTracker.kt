package io.winping.desktop.transport

import java.util.concurrent.ConcurrentHashMap

/**
 * 按来源地址统计鉴权失败次数，超限后临时锁定。
 *
 * 没有它的话，同一网段的人可以无限次试配对密钥 —— 再长的密钥也扛不住字典爆破。
 * 这里用最朴素的滑动计数 + 定长锁定期，够用且不引入额外依赖。
 */
class AttemptTracker(
    private val maxFailures: Int = DEFAULT_MAX_FAILURES,
    private val lockoutMs: Long = DEFAULT_LOCKOUT_MS,
) {
    private val failures = ConcurrentHashMap<String, Int>()
    private val lockedUntil = ConcurrentHashMap<String, Long>()

    fun isLocked(key: String, now: Long): Boolean = (lockedUntil[key] ?: 0L) > now

    fun recordFailure(key: String, now: Long) {
        val count = failures.merge(key, 1, Int::plus) ?: 1
        if (count >= maxFailures) {
            lockedUntil[key] = now + lockoutMs
            failures.remove(key)
        }
    }

    /** 成功一次即清零，避免正常用户被历史失败拖累。 */
    fun recordSuccess(key: String) {
        failures.remove(key)
        lockedUntil.remove(key)
    }

    companion object {
        const val DEFAULT_MAX_FAILURES = 5
        const val DEFAULT_LOCKOUT_MS = 60_000L
    }
}
