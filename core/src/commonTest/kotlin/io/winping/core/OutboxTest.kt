package io.winping.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * 这些用例只依赖 [OutboxStore] / [CodeExtractor] / [Clock] 三个端口，
 * 不碰 Android、不碰网络、不碰文件 —— 这就是核心层必须"零平台依赖"的直接回报。
 */
class OutboxTest {

    private class InMemoryStore : OutboxStore {
        val items = LinkedHashMap<String, Envelope>()
        override suspend fun load(): List<Envelope> = items.values.toList()
        override suspend fun append(envelope: Envelope) {
            items[envelope.id] = envelope
        }

        override suspend fun remove(id: String) {
            items.remove(id)
        }
    }

    private val store = InMemoryStore()

    private fun outbox(deviceId: String = "android-1") = Outbox(
        store = store,
        extractor = ScoringCodeExtractor(),
        dedup = Deduplicator(),
        clock = Clock { 1_760_000_000_000L },
        deviceId = deviceId,
    )

    @Test
    fun 入队即落盘并分配递增seq() = runTest {
        val outbox = outbox()

        val first = outbox.ingest(RawSms("106", "验证码 111111", 1_000L))
        val second = outbox.ingest(RawSms("106", "验证码 222222", 2_000L))

        assertNotNull(first)
        assertNotNull(second)
        assertEquals(1L, first!!.seq)
        assertEquals(2L, second!!.seq)
        assertEquals(2, store.items.size)
    }

    @Test
    fun 判重后不入队() = runTest {
        val outbox = outbox()

        assertNotNull(outbox.ingest(RawSms("106", "验证码 111111", 1_000L)))
        assertNull(outbox.ingest(RawSms("106", "验证码 111111", 1_500L)))
        assertEquals(1, store.items.size)
    }

    @Test
    fun seq跨重启继续递增() = runTest {
        outbox().ingest(RawSms("106", "验证码 111111", 1_000L))
        outbox().ingest(RawSms("106", "验证码 222222", 2_000L))

        // 模拟进程重启：新的 Outbox 读同一个 store
        val third = outbox().ingest(RawSms("106", "验证码 333333", 3_000L))

        assertEquals(3L, third!!.seq)
    }

    @Test
    fun 消息id由deviceId与seq组成() = runTest {
        val envelope = outbox(deviceId = "android-xyz")
            .ingest(RawSms("106", "验证码 111111", 1_000L))

        assertEquals("android-xyz-1", envelope!!.id)
    }

    @Test
    fun ACK后从队列移除() = runTest {
        val outbox = outbox()
        val envelope = outbox.ingest(RawSms("106", "验证码 111111", 1_000L))!!

        outbox.ack(envelope.id)

        assertTrue(outbox.pending().isEmpty())
        assertEquals(0, store.items.size)
    }

    @Test
    fun pending按seq升序() = runTest {
        val outbox = outbox()
        // 乱序入队
        outbox.ingest(RawSms("106", "验证码 333333", 3_000L))
        outbox.ingest(RawSms("106", "验证码 111111", 1_000L))
        outbox.ingest(RawSms("106", "验证码 222222", 2_000L))

        assertEquals(listOf(1L, 2L, 3L), outbox.pending().map { it.seq })
    }

    @Test
    fun 验证码在手机端提取并固化进信封() = runTest {
        val envelope = outbox().ingest(RawSms("106", "您的验证码是 654321", 1_000L))!!

        assertEquals("654321", envelope.code)
        assertEquals("您的验证码是 654321", envelope.body)
    }

    @Test
    fun 识别不到验证码时code为null() = runTest {
        val envelope = outbox().ingest(RawSms("106", "您的订单 2024031812345 已发货", 1_000L))!!

        assertNull(envelope.code)
    }

    @Test
    fun deviceId贯穿所有信封() = runTest {
        val envelope = outbox(deviceId = "android-xyz")
            .ingest(RawSms("106", "验证码 111111", 1_000L))!!

        assertEquals("android-xyz", envelope.deviceId)
    }
}
