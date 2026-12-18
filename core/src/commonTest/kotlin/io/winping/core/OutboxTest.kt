package io.winping.core

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OutboxTest {

    /**
     * append 语义（不是按 id 覆盖）：真实实现是盲目追加行，测试替身必须一致，否则会掩盖 `id` 复用问题。
     * `seqHigh` 独立于队列内容，对应真实实现的 `outbox.seq` 高水位文件。
     */
    private class InMemoryStore : OutboxStore {
        val items = mutableListOf<Envelope>()
        var seqHigh: Long = 0L

        override suspend fun load(): List<Envelope> = items.toList()

        override suspend fun append(envelope: Envelope) {
            items += envelope
        }

        override suspend fun removeAll(ids: Collection<String>) {
            val targets = ids.toHashSet()
            items.removeAll { it.id in targets }
        }

        override suspend fun loadSeq(): Long = seqHigh

        override suspend fun saveSeq(seq: Long) {
            seqHigh = seq
        }
    }

    /** 可以在下一次 append 时抛异常的替身，用来验证「落盘失败」这条路径。 */
    private class FailingStore(
        private val delegate: OutboxStore,
        var failNextAppend: Boolean = false,
    ) : OutboxStore {
        override suspend fun load() = delegate.load()

        override suspend fun append(envelope: Envelope) {
            if (failNextAppend) throw IllegalStateException("simulated disk failure")
            delegate.append(envelope)
        }

        override suspend fun removeAll(ids: Collection<String>) = delegate.removeAll(ids)

        override suspend fun loadSeq() = delegate.loadSeq()

        override suspend fun saveSeq(seq: Long) = delegate.saveSeq(seq)
    }

    private val store = InMemoryStore()

    private fun outbox(deviceId: String = "android-1", target: OutboxStore = store) = Outbox(
        store = target,
        extractor = ScoringCodeExtractor(),
        dedup = Deduplicator(),
        clock = Clock { 1_760_000_000_000L },
        deviceId = deviceId,
    )

    @Test
    fun 持久化判重失败时不入队也不占seq() = runTest {
        val isolatedStore = InMemoryStore()
        val outbox = outbox(target = isolatedStore)
        assertFailsWith<IllegalStateException> {
            outbox.ingest(
                RawSms("106", "验证码 111111", 1_000L),
                beforeEnqueue = { throw IllegalStateException("state write failed") },
            )
        }
        assertTrue(isolatedStore.items.isEmpty())
        assertNotNull(outbox.ingest(RawSms("106", "验证码 111111", 1_000L)))
    }

    @Test
    fun 队列写失败回滚外部判重后允许重放() = runTest {
        val target = InMemoryStore()
        val failing = FailingStore(target, failNextAppend = true)
        val outbox = outbox(target = failing)
        var remembered = false
        assertFailsWith<IllegalStateException> {
            outbox.ingest(
                RawSms("106", "验证码 111111", 1_000L),
                beforeEnqueue = { remembered = true },
                rollbackEnqueue = { remembered = false },
            )
        }
        assertTrue(!remembered)
        failing.failNextAppend = false
        assertNotNull(outbox.ingest(RawSms("106", "验证码 111111", 1_000L)))
    }

    @Test
    fun 无验证码短信不触发判重落盘回调() = runTest {
        val outbox = outbox()
        var called = false
        assertNull(outbox.ingest(RawSms("106", "普通通知", 1_000L), beforeEnqueue = { called = true }))
        assertTrue(!called)
    }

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
    fun 队列清空后重启seq仍不归零() = runTest {
        val first = outbox().ingest(RawSms("106", "验证码 111111", 1_000L))!!
        outbox().ackAll(listOf(first.id))
        assertTrue(store.items.isEmpty())

        val second = outbox().ingest(RawSms("106", "验证码 222222", 2_000L))!!

        assertEquals(2L, second.seq)
        assertEquals("android-1-2", second.id)
    }

    @Test
    fun 落盘失败时不推进seq也不记判重() = runTest {
        val target = InMemoryStore()
        val failing = FailingStore(target)
        val outbox = outbox(target = failing)

        failing.failNextAppend = true
        assertFailsWith<IllegalStateException> {
            outbox.ingest(RawSms("106", "验证码 111111", 1_000L))
        }

        // 判重没有记下这条：来源重放同一条时会再试一次，而不是被静默吞掉
        failing.failNextAppend = false
        val retried = outbox.ingest(RawSms("106", "验证码 111111", 1_000L))

        assertNotNull(retried)
        assertEquals(1L, retried.seq)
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

        outbox.ackAll(listOf(envelope.id))

        assertTrue(outbox.pending().isEmpty())
        assertEquals(0, store.items.size)
    }

    @Test
    fun 批量ACK只移除命中项() = runTest {
        val outbox = outbox()
        val first = outbox.ingest(RawSms("106", "验证码 111111", 1_000L))!!
        val second = outbox.ingest(RawSms("107", "验证码 222222", 2_000L))!!

        outbox.ackAll(listOf(first.id, "android-1-999"))

        assertEquals(listOf(second.id), outbox.pending().map { it.id })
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
    fun 不是验证码短信不入队也不占seq() = runTest {
        val outbox = outbox()

        assertNull(outbox.ingest(RawSms("106", "【汕尾市民政局】政府出资买保险，无需个人缴费，详情咨询村（居）委会。", 1_000L)))
        assertTrue(store.items.isEmpty())

        assertEquals(1L, outbox.ingest(RawSms("106", "验证码 111111", 2_000L))!!.seq)
    }

    @Test
    fun deviceId贯穿所有信封() = runTest {
        val envelope = outbox(deviceId = "android-xyz")
            .ingest(RawSms("106", "验证码 111111", 1_000L))!!

        assertEquals("android-xyz", envelope.deviceId)
    }

    @Test
    fun route由组装根按选中的传输写入() = runTest {
        // `route` 不再由 Envelope 的默认值假定，而是由实际适配器决定
        val envelope = Outbox(
            store = store,
            extractor = ScoringCodeExtractor(),
            dedup = Deduplicator(),
            clock = Clock { 1_760_000_000_000L },
            deviceId = "android-1",
            route = Envelope.ROUTE_CLOUD,
        ).ingest(RawSms("106", "验证码 111111", 1_000L))!!

        assertEquals(Envelope.ROUTE_CLOUD, envelope.route)
    }
}
