package io.winping.data

import io.winping.core.Envelope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JsonlOutboxStoreTest {

    private class FakeTextFile : TextFile {
        val lines = mutableListOf<String>()
        var rewrites = 0

        override fun readLines(): List<String> = lines.toList()

        override fun appendLine(line: String) {
            lines += line
        }

        override fun rewrite(newLines: List<String>) {
            rewrites++
            lines.clear()
            lines += newLines
        }
    }

    private class Files(val queue: FakeTextFile, val seq: FakeTextFile, val state: FakeTextFile = FakeTextFile()) {
        fun store() = JsonlOutboxStore(queue, seq, state)
    }

    private fun envelope(seq: Long, id: String = "d-$seq") = Envelope(
        id = id,
        deviceId = "d",
        seq = seq,
        sentAt = 1_760_000_000_000L,
        from = "106",
        body = "验证码 111111",
        code = "111111",
    )

    @Test
    fun 追加后可读回() = runTest {
        val store = Files(FakeTextFile(), FakeTextFile()).store()
        store.append(envelope(1))
        store.append(envelope(2))

        assertEquals(listOf(1L, 2L), store.load().map { it.seq })
    }

    @Test
    fun 移除指定条目且保持其余不变() = runTest {
        val store = Files(FakeTextFile(), FakeTextFile()).store()
        store.append(envelope(1))
        store.append(envelope(2))
        store.append(envelope(3))

        store.removeAll(listOf("d-2"))

        assertEquals(listOf(1L, 3L), store.load().map { it.seq })
    }

    @Test
    fun 移除未命中的id不会重写文件() = runTest {
        val files = Files(FakeTextFile(), FakeTextFile())
        val store = files.store()
        store.append(envelope(1))
        store.append(envelope(2))
        store.removeAll(listOf("d-2")) // 命中一次，重写计数 +1
        val afterHit = files.queue.rewrites

        store.removeAll(listOf("d-2")) // 再删同一条：已经没有了

        assertEquals(afterHit, files.queue.rewrites)
        assertEquals(listOf(1L), store.load().map { it.seq })
    }

    @Test
    fun 批量移除只重写一次文件() = runTest {
        // N 条 ACK 合并成一次重写，避免一轮补发产生 N 次全量写。
        val files = Files(FakeTextFile(), FakeTextFile())
        val store = files.store()
        store.append(envelope(1))
        store.append(envelope(2))
        store.append(envelope(3))
        val before = files.queue.rewrites

        store.removeAll(listOf("d-1", "d-3"))

        assertEquals(before + 1, files.queue.rewrites)
        assertEquals(listOf(2L), store.load().map { it.seq })
    }

    @Test
    fun 空ACK列表不触发重写() = runTest {
        val files = Files(FakeTextFile(), FakeTextFile())
        val store = files.store()
        store.append(envelope(1))
        val before = files.queue.rewrites

        store.removeAll(emptyList())

        assertEquals(before, files.queue.rewrites)
    }

    @Test
    fun seq高水位独立于队列内容持久化() = runTest {
        // 队列 ACK 完后为空，高水位必须留在另一个文件里。
        val files = Files(FakeTextFile(), FakeTextFile())
        val first = files.store()
        first.append(envelope(1))
        first.saveSeq(1)
        first.removeAll(listOf("d-1"))
        assertTrue(first.load().isEmpty())

        // 模拟进程重启：同一个目录、新的 store 实例
        val second = files.store()

        assertEquals(1L, second.loadSeq())
        assertTrue(second.load().isEmpty())
    }

    @Test
    fun 未发放过seq时高水位为零() = runTest {
        val store = Files(FakeTextFile(), FakeTextFile()).store()

        assertEquals(0L, store.loadSeq())
    }

    @Test
    fun 坏行被跳过不影响整体() = runTest {
        val files = Files(FakeTextFile(), FakeTextFile())
        files.queue.lines += "not a valid json"
        files.queue.lines += Envelope.encode(envelope(7))
        files.queue.lines += "{ broken"

        assertEquals(listOf(7L), files.store().load().map { it.seq })
    }

    @Test
    fun 高水位文件内容损坏时按零处理() = runTest {
        val files = Files(FakeTextFile(), FakeTextFile())
        files.seq.lines += "not-a-number"

        assertEquals(0L, files.store().loadSeq())
    }

    @Test
    fun 判重与永久失败跨存储实例恢复且不改旧队列格式() = runTest {
        val files = Files(FakeTextFile(), FakeTextFile())
        val first = files.store()
        val item = envelope(1)
        first.append(item)
        first.rememberMessage(io.winping.core.RawSms("106", item.body, 1_000L))
        first.quarantine(item.id, "decrypt")

        val second = files.store()
        assertEquals(1, second.failedCount())
        assertEquals(1, second.recentMessages().size)
        assertEquals(item.body, second.recentMessages().single().body)
        assertTrue(second.load().isEmpty())
        assertEquals("decrypt", second.lastFailure())
        assertEquals(1, second.retryFailed())
        assertEquals(listOf(item.id), second.load().map { it.id })
        assertEquals(0, second.failedCount())
        assertEquals(0, second.discardFailed())
    }

    @Test
    fun 丢弃永久失败后不再回到队列() = runTest {
        val files = Files(FakeTextFile(), FakeTextFile())
        val store = files.store()
        store.append(envelope(1))
        store.quarantine("d-1", "decrypt")
        assertEquals(1, store.discardFailed())
        assertEquals(0, store.failedCount())
        assertEquals(0, store.retryFailed())
    }

    @Test
    fun 重试永久失败时队列已有同id条目不重复写入() = runTest {
        // quarantine 落失败状态后、删队列前崩溃：队列文件原条目还在，重试不能写成两份
        val files = Files(FakeTextFile(), FakeTextFile())
        val first = files.store()
        val item = envelope(1)
        first.append(item)
        first.quarantine(item.id, "decrypt")
        files.queue.lines += Envelope.encode(item) // 模拟崩溃残留

        val second = files.store()
        assertTrue(second.load().isEmpty()) // 失败状态仍把它挡在可见队列外
        assertEquals(1, second.retryFailed())

        assertEquals(listOf(item.id), second.load().map { it.id })
        assertEquals(1, EnvelopeLines.decodeAll(files.queue.lines).count { it.id == item.id })
        assertEquals(0, second.failedCount())
    }

    @Test
    fun 空文件返回空列表() = runTest {
        val store = Files(FakeTextFile(), FakeTextFile()).store()
        assertTrue(store.load().isEmpty())
    }
}
