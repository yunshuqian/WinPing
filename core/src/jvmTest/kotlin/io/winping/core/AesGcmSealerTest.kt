package io.winping.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AesGcmSealerTest {

    private fun envelope(code: String?, body: String = "您的验证码是 123456") = Envelope(
        id = "d-1",
        deviceId = "d",
        seq = 1,
        sentAt = 1_760_000_000_000L,
        from = "106900",
        body = body,
        code = code,
    )

    private val sealer = AesGcmSealer("ABC23456")

    @Test
    fun 封解往返还原正文与验证码() {
        val sealed = sealer.seal(envelope("123456"))

        assertNotNull(sealed.sealed)
        assertEquals("", sealed.body)
        assertNull(sealed.code)

        val opened = sealer.open(sealed)
        assertEquals("您的验证码是 123456", opened.body)
        assertEquals("123456", opened.code)
        assertNull(opened.sealed)
    }

    @Test
    fun 无验证码短信同样往返() {
        val sealed = sealer.seal(envelope(null, body = "您的快递已到驿站"))
        val opened = sealer.open(sealed)

        assertEquals("您的快递已到驿站", opened.body)
        assertNull(opened.code)
    }

    @Test
    fun 明文信封原样透传() {
        val plain = envelope("123456")
        assertEquals(plain, sealer.open(plain))
    }

    @Test
    fun 篡改密文会抛异常() {
        val sealed = sealer.seal(envelope("123456"))
        val tampered = sealed.copy(sealed = flipLastByte(sealed.sealed!!))

        assertFailsWith<Exception> { sealer.open(tampered) }
    }

    @Test
    fun 密钥不同解不开() {
        val sealed = sealer.seal(envelope("123456"))
        val other = AesGcmSealer("XYZ98765")

        assertFailsWith<Exception> { other.open(sealed) }
    }

    @Test
    fun 明文实现遇密文抛异常() {
        val sealed = sealer.seal(envelope("123456"))

        assertFailsWith<Exception> { PlainSealer.open(sealed) }
    }

    @Test
    fun hkdf匹配rfc5869向量() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = byteArrayOf(
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c,
        )
        val info = byteArrayOf(
            0xf0.toByte(), 0xf1.toByte(), 0xf2.toByte(), 0xf3.toByte(), 0xf4.toByte(),
            0xf5.toByte(), 0xf6.toByte(), 0xf7.toByte(), 0xf8.toByte(), 0xf9.toByte(),
        )

        val okm = Hkdf.derive(ikm, salt, info, 42)

        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            okm.joinToString("") { "%02x".format(it.toInt() and 0xff) },
        )
    }

    private fun flipLastByte(b64: String): String {
        val raw = java.util.Base64.getDecoder().decode(b64)
        raw[raw.size - 1] = (raw[raw.size - 1].toInt() xor 0x01).toByte()
        return java.util.Base64.getEncoder().encodeToString(raw)
    }
}
