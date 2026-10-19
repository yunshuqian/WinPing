package io.winping.data

import io.winping.core.Envelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * 持久化语义在 commonTest 里被完整验证，两端只提供 15 行 I/O 胶水。
 * 这是 ADR-001「零重复逻辑」在存储侧的兑现。
 */
class JsonlOutboxStoreTest {

    /** 内存版 TextFile，测试不用碰真实磁盘。 */
    private class FakeTextFile : TextFile {
        val lines = mutableListOf<String>()
        override fun readLines(): List<String> = lines.toList()
        override fun appendLine(line: String) {
            lines += line
        }

        override fun rewrite(newLines: List<String>) {
            lines.clear()
            lines += newLines
        }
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
        val store = JsonlOutboxStore(FakeTextFile())
        store.append(envelope(1))
        store.append(envelope(2))

        assertEquals(listOf(1L, 2L), store.load().map { it.seq })
    }

    @Test
    fun 移除指定条目且保持其余不变() = runTest {
        val store = JsonlOutboxStore(FakeTextFile())
        store.append(envelope(1))
        store.append(envelope(2))
        store.append(envelope(3))

        store.remove("d-2")

        assertEquals(listOf(1L, 3L), store.load().map { it.seq })
    }

    @Test
    fun 坏行被跳过不影响整体() = runTest {
        val file = FakeTextFile()
        file.lines += "not a valid json"
        file.lines += Envelope.encode(envelope(7))
        file.lines += "{ broken"

        val store = JsonlOutboxStore(file)

        assertEquals(listOf(7L), store.load().map { it.seq })
    }

    @Test
    fun 空文件返回空列表() = runTest {
        val store = JsonlOutboxStore(FakeTextFile())
        assertTrue(store.load().isEmpty())
    }
}
