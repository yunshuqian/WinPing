package io.winping.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * 判重被拆成「查询 [Deduplicator.contains]」与「标记 [Deduplicator.remember]」两步，
 * 于是调用方可以把落盘成功夹在中间 —— 落盘失败时判重不生效，来源重放仍会再试（见审查 R-04）。
 *
 * 时间一律来自 [Clock]（这里注入可变时钟），不再取来源给的 `receivedAt` —— 三个来源的
 * 时间基准本来就不一致（见审查 R-31②）。
 */
class DeduplicatorTest {

    private fun raw(
        from: String = "1069000",
        body: String = "code 123456",
        at: Long = 1_000L,
    ) = RawSms(from = from, body = body, receivedAt = at)

    /** 可变时钟：测试自己推进 now，不依赖来源时间戳。 */
    private class Tick(var now: Long = 1_000L) : Clock {
        override fun now(): Long = now
    }

    /** 走一遍「真实调用顺序」：先查，不重复则标记。 */
    private suspend fun admit(dedup: Deduplicator, raw: RawSms): Boolean {
        if (dedup.contains(raw)) return false
        dedup.remember(raw)
        return true
    }

    @Test
    fun 同一内容在时间窗内只放行一次() = runTest {
        val dedup = Deduplicator(windowMs = 60_000, clock = Tick())

        assertTrue(admit(dedup, raw()))
        assertFalse(admit(dedup, raw()))
        // 查询与标记是分开的：重复项在标记之前就能查到
        assertTrue(dedup.contains(raw()))
    }

    @Test
    fun 超出时间窗后允许再次出现() = runTest {
        val clock = Tick(1_000L)
        val dedup = Deduplicator(windowMs = 60_000, clock = clock)

        assertTrue(admit(dedup, raw()))
        clock.now = 62_000L
        assertTrue(admit(dedup, raw()))
    }

    @Test
    fun 窗口按时钟推进而不是按消息时间戳() = runTest {
        val clock = Tick(1_000L)
        val dedup = Deduplicator(windowMs = 60_000, clock = clock)

        // 消息自带的时间戳很旧，但「现在」还早 —— 老实现用消息时间戳当 now，会把窗口判反。
        assertTrue(admit(dedup, raw(at = 999_999_999_999L)))
        clock.now = 70_000L
        assertTrue(admit(dedup, raw(at = 999_999_999_999L)))
    }

    @Test
    fun 发件人不同视为不同消息() = runTest {
        val dedup = Deduplicator(clock = Tick())

        assertTrue(admit(dedup, raw(from = "A")))
        assertTrue(admit(dedup, raw(from = "B")))
    }

    @Test
    fun 正文不同视为不同消息() = runTest {
        val dedup = Deduplicator(clock = Tick())

        assertTrue(admit(dedup, raw(body = "code 111111")))
        assertTrue(admit(dedup, raw(body = "code 222222")))
    }

    @Test
    fun 容量上限会淘汰最老的条目() = runTest {
        val dedup = Deduplicator(windowMs = Long.MAX_VALUE, capacity = 2, clock = Tick())

        assertTrue(admit(dedup, raw(body = "1")))
        assertTrue(admit(dedup, raw(body = "2")))
        assertTrue(admit(dedup, raw(body = "3")))
        // body=1 已被淘汰，可再次放行
        assertTrue(admit(dedup, raw(body = "1")))
    }

    @Test
    fun 容量为一的边界不会立刻淘汰刚插入的条目() = runTest {
        // 审查 R-31① 曾判断「capacity=1 时会立刻淘汰刚插入项」，实测与代码都不是这样：
        // 先插入、再按「超出容量」裁剪，所以容量 1 恰好保留一条。这条用例把边界钉住。
        val dedup = Deduplicator(windowMs = Long.MAX_VALUE, capacity = 1, clock = Tick())

        assertTrue(admit(dedup, raw(body = "1")))
        assertFalse(admit(dedup, raw(body = "1")))
    }

    @Test
    fun 同文重发会被吞掉这是有意的取舍() = runTest {
        // 产品语义：用户连着点两次「获取验证码」，两条短信正文一字不差，
        // 第二条会被判成重复而丢掉。判重必须发生在业务加工之前，此时拿不到
        // 服务端生成的一次性口令，只能按「发件人 + 正文」收敛（见审查 R-31③）。
        val dedup = Deduplicator(clock = Tick())

        assertTrue(admit(dedup, raw(body = "验证码 888888")))
        assertFalse(admit(dedup, raw(body = "验证码 888888")))
    }
}
