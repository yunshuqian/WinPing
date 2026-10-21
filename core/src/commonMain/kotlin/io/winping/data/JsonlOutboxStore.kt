package io.winping.data

import io.winping.core.Envelope
import io.winping.core.OutboxStore

/**
 * 出站队列的 JSONL 持久化：追加写，删除时整体重写。`seq` 高水位在另一文件（队列清空后仍须保留）。
 * 队列内容常驻内存缓存；线程安全由调用方 [io.winping.core.Outbox] 的互斥锁保证。
 */
class JsonlOutboxStore(
    private val file: TextFile,
    private val seqFile: TextFile,
) : OutboxStore {

    private var cache: MutableList<Envelope>? = null

    override suspend fun load(): List<Envelope> = entries().toList()

    override suspend fun append(envelope: Envelope) {
        val entries = entries()
        // 先写文件、再改缓存：写失败时不留下幽灵条目。
        file.appendLine(Envelope.encode(envelope))
        entries += envelope
    }

    override suspend fun removeAll(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val targets = ids.toHashSet()
        val entries = entries()
        // 未命中直接返回，避免无谓地重写整份文件。
        if (!entries.removeAll { it.id in targets }) return
        // 整份文件只重写一次：一轮补发 N 条 ACK 不会变成 N 次全量重写（审查 R-48）。
        file.rewrite(EnvelopeLines.encodeAll(entries))
    }

    override suspend fun loadSeq(): Long = seqFile.readLines().firstOrNull()?.trim()?.toLongOrNull() ?: 0L

    override suspend fun saveSeq(seq: Long) {
        seqFile.rewrite(listOf(seq.toString()))
    }

    private fun entries(): MutableList<Envelope> = cache ?: EnvelopeLines.decodeAll(file.readLines()).toMutableList().also { cache = it }
}
