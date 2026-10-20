package io.winping.desktop.transport

import java.util.concurrent.ConcurrentHashMap

/** 按来源地址统计鉴权失败次数，超限后临时锁定 —— 防止同网段无限次试配对密钥。 */
class AttemptTracker(
    private val maxFailures: Int = DEFAULT_MAX_FAILURES,
    private val lockoutMs: Long = DEFAULT_LOCKOUT_MS,
) {
    private val failures = ConcurrentHashMap<String, Int>()
    private val lockedUntil = ConcurrentHashMap<String, Long>()

    fun isLocked(key: String, now: Long): Boolean {
        val until = lockedUntil[key] ?: return false
        if (until > now) return true
        // 锁定期已过就顺手清掉，否则这张表会随来源数无限增长（每个新 IP 一条永久记录）。
        lockedUntil.remove(key, until)
        return false
    }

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
