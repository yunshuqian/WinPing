package io.winping.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AckCompatibilityTest {
    @Test
    fun `旧桌面缺省 retryable 时仍按可重试处理`() {
        val ack = Protocol.decode("""{"type":"ack","id":"phone-1","stored":false,"mode":""}""") as Frame.Ack
        assertTrue(ack.retryable)
        assertEquals("", ack.reason)
    }

    @Test
    fun `永久拒绝带机器可读原因`() {
        val encoded = Protocol.encode(Frame.Ack("phone-1", stored = false, retryable = false, reason = "decrypt"))
        val ack = Protocol.decode(encoded) as Frame.Ack
        assertFalse(ack.retryable)
        assertEquals("decrypt", ack.reason)
    }
}
