package io.winping.core

import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * 锁定 wire 契约。schema 只是参考文档，真正可执行的约束在本测试里；
 * 「文档与代码必须一致的数值」在此显式声明，改任一边须同步另一边。
 */
class EnvelopeTest {

    private fun envelope(
        v: Int = Envelope.VERSION,
        id: String = "d-1",
        seq: Long = 1,
        body: String = "验证码 111111",
        route: String = Envelope.ROUTE_LAN,
    ) = Envelope(
        v = v,
        id = id,
        deviceId = "d",
        seq = seq,
        sentAt = 1_760_000_000_000L,
        from = "106",
        body = body,
        code = "111111",
        route = route,
    )

    @Test
    fun 正文字符上限与schema的maxLength一致() {
        // schema: body.maxLength = 4096
        assertEquals(4096, Envelope.MAX_BODY_LENGTH)
        // 恰好到上限是合法的
        envelope(body = "1".repeat(Envelope.MAX_BODY_LENGTH))
    }

    @Test
    fun 超长正文被拒() {
        assertFailsWith<IllegalArgumentException> {
            envelope(body = "1".repeat(Envelope.MAX_BODY_LENGTH + 1))
        }
    }

    @Test
    fun 发送版本为2且接收端兼容v1() {
        // 加密改动后必须递增版本：旧桌面不认 v2 会整帧拒绝，手机留队重试而不是静默丢正文
        assertEquals(2, Envelope.VERSION)
        // 旧手机发来的 v1 明文仍要收得下（发版顺序：先桌面后手机）
        envelope(v = 1)
        assertFailsWith<IllegalArgumentException> { envelope(v = 3) }
        assertFailsWith<IllegalArgumentException> { envelope(v = 0) }
    }

    @Test
    fun 旧版明文本仍可解码() {
        val legacy = """{"v":1,"id":"d-1","deviceId":"d","seq":1,"sentAt":1760000000000,""" +
            """"from":"106","body":"验证码 111111","code":"111111","route":"lan"}"""

        val decoded = Envelope.decode(legacy)

        assertEquals(1, decoded.v)
        assertEquals("111111", decoded.code)
        assertNull(decoded.sealed)
    }

    @Test
    fun route取值与schema的enum一致() {
        assertEquals(setOf("lan", "cloud"), setOf(Envelope.ROUTE_LAN, Envelope.ROUTE_CLOUD))
        envelope(route = Envelope.ROUTE_CLOUD)
        assertFailsWith<IllegalArgumentException> { envelope(route = "carrier-pigeon") }
    }

    @Test
    fun id不能为空() {
        assertFailsWith<IllegalArgumentException> { envelope(id = "") }
    }

    @Test
    fun seq必须为正() {
        assertFailsWith<IllegalArgumentException> { envelope(seq = 0) }
    }

    @Test
    fun 星平面字符按码点计数与Go一致() {
        Envelope(
            id = "android-1",
            deviceId = "android",
            seq = 1,
            sentAt = 1,
            from = "106",
            body = "😀".repeat(Envelope.MAX_BODY_LENGTH),
            code = "123456",
        )
        assertFailsWith<IllegalArgumentException> {
            Envelope(
                id = "android-1",
                deviceId = "android",
                seq = 1,
                sentAt = 1,
                from = "106",
                body = "😀".repeat(Envelope.MAX_BODY_LENGTH + 1),
                code = "123456",
            )
        }
    }

    @Test
    fun 编解码往返一致() {
        val original = envelope()

        assertEquals(original, Envelope.decode(Envelope.encode(original)))
    }

    @Test
    fun 未知字段被容忍而不报错() {
        // 与 schema 的 `additionalProperties: false` 有意不一致：契约对发送方严格、对接收方宽容，否则新增字段会打挂旧版本。
        val raw = Envelope.encode(envelope()).dropLast(1) + ",\"futureField\":123}"

        assertEquals("d-1", Envelope.decode(raw).id)
    }

    @Test
    fun 畸形json被拒() {
        assertFailsWith<SerializationException> { Envelope.decode("{ not json") }
        assertNull(runCatching { Envelope.decode("{}") }.getOrNull())
    }
}
