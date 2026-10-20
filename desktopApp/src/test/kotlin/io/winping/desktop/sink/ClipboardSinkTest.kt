package io.winping.desktop.sink

import io.winping.core.Envelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * CODE 模式下非验证码短信的跳过契约（进度 10-21）：不复制、不回退正文。
 * 回 ok=true 而不是失败 —— ACK 依赖 ok 让手机端出队，回失败它会永远重发。
 * 跳过发生在碰 AWT 之前，CI 可稳定运行。
 */
class ClipboardSinkTest {

    private fun envelope(code: String?) = Envelope(
        id = "d-1",
        deviceId = "d",
        seq = 1,
        sentAt = 1_760_000_000_000L,
        from = "106",
        body = "您的快递已到驿站，取件码 334455",
        code = code,
    )

    @Test
    fun 非验证码短信直接跳过不复制也不回退正文() {
        val result = ClipboardSink().deliver(envelope(code = null))

        assertFalse(result.copied)
        assertTrue(result.ok)
        assertEquals("", result.mode)
    }

    @Test
    fun 空白验证码同样跳过() {
        val result = ClipboardSink().deliver(envelope(code = "   "))

        assertFalse(result.copied)
        assertTrue(result.ok)
    }
}
