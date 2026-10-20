package io.winping.desktop.sink

import io.winping.core.Envelope
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 落地链的三态聚合 —— 这块是「事故已经真实发生过」又完全没有用例的部分（见审查 R-17）：
 * 手机端靠 `stored` 出队，所以「什么时候算成功」必须被钉死。
 *
 * 全部纯逻辑，不碰 AWT 剪贴板、不碰 socket，因此可在 CI 里稳定运行。
 */
class CompositeSinkTest {

    private fun envelope(id: String = "d-1") = Envelope(
        id = id,
        deviceId = "d",
        seq = 1,
        sentAt = 1_760_000_000_000L,
        from = "106",
        body = "验证码 111111",
        code = "111111",
    )

    private class FakeSink(
        override val name: String,
        private val copied: Boolean = false,
        private val mode: String = "",
        private val error: String? = null,
        /** 每次投递后自增，用来断言「重复 id 没有真的走落地」。 */
        val delivered: MutableList<String> = mutableListOf(),
    ) : Sink {
        override fun deliver(envelope: Envelope): LandResult {
            delivered += envelope.id
            return if (error != null) {
                LandResult.failed(error)
            } else {
                LandResult(copied = copied, mode = mode)
            }
        }
    }

    @Test
    fun 剪贴板成功时ACK的mode取自剪贴板而不是历史() {
        val clipboard = FakeSink("clipboard", copied = true, mode = "CODE")
        val history = FakeSink("history", copied = false, mode = "")
        val sink = CompositeSink(listOf(clipboard, history))

        val result = sink.deliver(envelope())

        assertTrue(result.ok)
        assertTrue(result.copied)
        assertEquals("CODE", result.mode)
        // 两个 sink 都要真的被调用过：历史写失败不该让剪贴板白白写了
        assertEquals(listOf("d-1"), clipboard.delivered)
        assertEquals(listOf("d-1"), history.delivered)
    }

    @Test
    fun 剪贴板成功而历史失败时整体仍算成功但留下日志() {
        val logs = mutableListOf<String>()
        val sink = CompositeSink(
            sinks = listOf(
                FakeSink("clipboard", copied = true, mode = "CODE"),
                FakeSink("history", error = "disk full"),
            ),
            log = logs::add,
        )

        val result = sink.deliver(envelope())

        assertTrue(result.ok)
        // 部分失败必须可见：以前这里被静默吞掉，线上查"历史为什么没记录"一无所获
        assertContains(logs, "sink/history failed: disk full")
    }

    @Test
    fun 全部失败才算失败() {
        val sink = CompositeSink(
            sinks = listOf(
                FakeSink("clipboard", error = "clipboard busy"),
                FakeSink("history", error = "disk full"),
            ),
        )

        val result = sink.deliver(envelope())

        assertFalse(result.ok)
        assertFalse(result.copied)
        // 第一个失败原因被带出来，ACK 里 stored=false → 手机端留在队列里重试
        assertContains(result.error.orEmpty(), "clipboard busy")
    }

    @Test
    fun 全ok但无人复制时仍返回成功同时留下告警() {
        // R-34：`ok` 与 `copied` 解耦前，这条路径会让手机端出队，而用户根本拿不到验证码。
        // 现在至少留下可查的痕迹。
        val logs = mutableListOf<String>()
        val sink = CompositeSink(
            sinks = listOf(FakeSink("history", copied = false)),
            log = logs::add,
        )

        val result = sink.deliver(envelope())

        assertTrue(result.ok)
        assertFalse(result.copied)
        assertTrue(logs.any { it.contains("no sink reported copied=true") }, "缺少告警日志：$logs")
    }

    @Test
    fun 没有配置任何sink时直接失败() {
        val result = CompositeSink(emptyList()).deliver(envelope())

        assertFalse(result.ok)
        assertEquals("no sink configured", result.error)
    }
}

/**
 * 幂等闸门：兑现 ARCHITECTURE §4.1「多通道并存时落地端按 id 幂等去重」（见审查 R-02）。
 */
class DuplicateGuardSinkTest {

    private fun envelope(id: String) = Envelope(
        id = id,
        deviceId = "d",
        seq = 1,
        sentAt = 1_760_000_000_000L,
        from = "106",
        body = "验证码 111111",
        code = "111111",
    )

    private class FakeSink(
        override val name: String = "delegate",
        private val error: String? = null,
    ) : Sink {
        val delivered = mutableListOf<String>()

        override fun deliver(envelope: Envelope): LandResult {
            delivered += envelope.id
            return error?.let { LandResult.failed(it) } ?: LandResult(copied = true, mode = "CODE")
        }
    }

    @Test
    fun 重复id不再落地但仍回已存储() {
        val delegate = FakeSink()
        val sink = DuplicateGuardSink(delegate)

        val first = sink.deliver(envelope("d-1"))
        val again = sink.deliver(envelope("d-1"))

        assertTrue(first.ok)
        // ACK 丢失导致的重发：不重复落地，但必须回 stored=true，否则手机端会永远重发
        assertTrue(again.ok)
        assertEquals(listOf("d-1"), delegate.delivered)
    }

    @Test
    fun 不同id各自落地一次() {
        val delegate = FakeSink()
        val sink = DuplicateGuardSink(delegate)

        sink.deliver(envelope("d-1"))
        sink.deliver(envelope("d-2"))

        assertEquals(listOf("d-1", "d-2"), delegate.delivered)
    }

    @Test
    fun 用历史记录预热后重启也不会重复落地() {
        // 桌面端进程重启、内存被清空之后，早先已落地的 id 仍要认得出来
        val delegate = FakeSink()
        val sink = DuplicateGuardSink(delegate, seenIds = listOf("d-1"))

        val result = sink.deliver(envelope("d-1"))

        assertTrue(result.ok)
        assertTrue(delegate.delivered.isEmpty())
    }

    @Test
    fun 落地失败时id被放回后续重试仍会落地() {
        val flaky = object : Sink {
            override val name = "flaky"
            var attempts = 0
            override fun deliver(envelope: Envelope): LandResult {
                attempts++
                return if (attempts == 1) LandResult.failed("disk full")
                else LandResult(copied = true, mode = "CODE")
            }
        }
        val sink = DuplicateGuardSink(flaky)

        val first = sink.deliver(envelope("d-1"))
        val retry = sink.deliver(envelope("d-1"))

        assertFalse(first.ok)
        // 失败不算「已处理」，第二次必须真的再走一遍落地
        assertTrue(retry.ok)
        assertEquals(2, flaky.attempts)
    }

    @Test
    fun 超出容量后最旧的id被淘汰() {
        val delegate = FakeSink()
        val sink = DuplicateGuardSink(delegate, capacity = 2)

        sink.deliver(envelope("d-1"))
        sink.deliver(envelope("d-2"))
        sink.deliver(envelope("d-3"))
        sink.deliver(envelope("d-1"))

        // d-1 被淘汰后应当重新走落地
        assertEquals(listOf("d-1", "d-2", "d-3", "d-1"), delegate.delivered)
    }
}
