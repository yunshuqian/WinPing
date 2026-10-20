package io.winping.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.serialization.SerializationException

/**
 * 锁定 wire 契约。
 *
 * `protocol/envelope.schema.json` 不是 Gradle 模块、也没被构建引用（见审查 R-07），
 * 它只能是**参考文档**；真正可执行的约束在这份代码里。于是这里显式声明
 * 「文档与代码必须一致的那几个数」，改任何一边都得同时改另一边。
 *
 * 刻意不引入 JSON Schema 校验库：ADR-003 不引入第三方框架，为了校验一个文档
 * 而新增依赖与收益不成比例。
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
    fun 版本必须匹配() {
        assertEquals(1, Envelope.VERSION)
        assertFailsWith<IllegalArgumentException> { envelope(v = 2) }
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
    fun 编解码往返一致() {
        val original = envelope()

        assertEquals(original, Envelope.decode(Envelope.encode(original)))
    }

    @Test
    fun 未知字段被容忍而不报错() {
        // 与 schema 的 `additionalProperties: false` 有意不一致：
        // 契约对发送方严格、对接收方宽容，否则新增字段会打挂旧版本（Envelope / Frame 共用一份 JSON 配置）
        val raw = Envelope.encode(envelope()).dropLast(1) + ",\"futureField\":123}"

        assertEquals("d-1", Envelope.decode(raw).id)
    }

    @Test
    fun 畸形json被拒() {
        assertFailsWith<SerializationException> { Envelope.decode("{ not json") }
        assertNull(runCatching { Envelope.decode("{}") }.getOrNull())
    }
}
