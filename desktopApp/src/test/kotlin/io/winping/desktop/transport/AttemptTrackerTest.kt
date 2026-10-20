package io.winping.desktop.transport

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 锁定语义：没有它，同网段的人可以无限次试配对密钥 —— 再长的密钥也扛不住字典爆破。
 *
 * 这块同样属于「事故高发却零用例」的区域（见审查 R-17）。
 */
class AttemptTrackerTest {

    private fun tracker(maxFailures: Int = 3, lockoutMs: Long = 60_000L) =
        AttemptTracker(maxFailures = maxFailures, lockoutMs = lockoutMs)

    @Test
    fun 未达上限不锁定() {
        val attempts = tracker(maxFailures = 3)

        attempts.recordFailure("10.0.0.9", now = 1_000)
        attempts.recordFailure("10.0.0.9", now = 1_100)

        assertFalse(attempts.isLocked("10.0.0.9", now = 1_200))
    }

    @Test
    fun 达到上限即锁定() {
        val attempts = tracker(maxFailures = 3)

        repeat(3) { attempts.recordFailure("10.0.0.9", now = 1_000) }

        assertTrue(attempts.isLocked("10.0.0.9", now = 1_000))
    }

    @Test
    fun 锁定与来源地址绑定() {
        val attempts = tracker(maxFailures = 2)

        repeat(2) { attempts.recordFailure("10.0.0.9", now = 1_000) }

        assertTrue(attempts.isLocked("10.0.0.9", now = 1_000))
        // 邻居不该被牵连
        assertFalse(attempts.isLocked("10.0.0.10", now = 1_000))
    }

    @Test
    fun 锁定期过后自动解除() {
        val attempts = tracker(maxFailures = 2, lockoutMs = 60_000L)

        repeat(2) { attempts.recordFailure("10.0.0.9", now = 1_000) }

        assertTrue(attempts.isLocked("10.0.0.9", now = 60_999))
        assertFalse(attempts.isLocked("10.0.0.9", now = 61_000))
        // 过期条目被顺手清掉：再查一次仍应是「未锁定」（不会因为换了 now 又变回锁定）
        assertFalse(attempts.isLocked("10.0.0.9", now = 61_001))
    }

    @Test
    fun 锁定计数在锁定时被清零下次从零开始() {
        val attempts = tracker(maxFailures = 2, lockoutMs = 60_000L)
        repeat(2) { attempts.recordFailure("10.0.0.9", now = 1_000) }

        // 锁定期已过，一次新的失败不应立刻再次触发锁定
        attempts.recordFailure("10.0.0.9", now = 100_000)

        assertFalse(attempts.isLocked("10.0.0.9", now = 100_000))
    }

    @Test
    fun 成功一次即清零() {
        val attempts = tracker(maxFailures = 3)

        repeat(2) { attempts.recordFailure("10.0.0.9", now = 1_000) }
        attempts.recordSuccess("10.0.0.9")
        attempts.recordFailure("10.0.0.9", now = 1_100)

        // 正常用户不该被历史失败拖累
        assertFalse(attempts.isLocked("10.0.0.9", now = 1_200))
    }
}
