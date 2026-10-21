package io.winping.core

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EncryptedTransportTest {

    private class RecordingTransport : Transport {
        var sent: Envelope? = null
        var connected = false
        var closed = false

        override val name: String = "recording"

        override val route: String = Envelope.ROUTE_CLOUD

        override suspend fun connect() {
            connected = true
        }

        override suspend fun send(envelope: Envelope): SendResult {
            sent = envelope
            return SendResult.Acked(copiedMode = "code")
        }

        override fun isOpen(): Boolean = connected && !closed

        override fun close() {
            closed = true
        }
    }

    /** 只替换敏感字段，便于断言「先封装、再交给适配器」。 */
    private object FakeSealer : Sealer {
        override fun seal(envelope: Envelope): Envelope =
            envelope.copy(body = "", code = null, sealed = "cipher-${envelope.seq}")

        override fun open(envelope: Envelope): Envelope =
            envelope.copy(body = "plain", code = "123456", sealed = null)
    }

    @Test
    fun 任意传输发送前都先加密() = runTest {
        val delegate = RecordingTransport()
        val transport = EncryptedTransport(delegate, FakeSealer)

        transport.connect()
        val result = transport.send(sample(seq = 7))

        assertEquals("cipher-7", delegate.sent?.sealed)
        assertEquals("", delegate.sent?.body)
        assertNull(delegate.sent?.code)
        assertEquals(7, delegate.sent?.seq)
        assertEquals("id-7", delegate.sent?.id)
        assertEquals(SendResult.Acked(copiedMode = "code"), result)
    }

    @Test
    fun 路由与生命周期透传() = runTest {
        val delegate = RecordingTransport()
        val transport = EncryptedTransport(delegate, FakeSealer)

        assertEquals(Envelope.ROUTE_CLOUD, transport.route)
        assertEquals("recording+e2e", transport.name)

        transport.connect()
        assertTrue(transport.isOpen())

        transport.close()
        assertTrue(delegate.closed)
        assertFalse(transport.isOpen())
    }

    private fun sample(seq: Long) = Envelope(
        id = "id-$seq",
        deviceId = "dev",
        seq = seq,
        sentAt = 0,
        from = "1069000",
        body = "验证码 123456",
        code = "123456",
    )
}
