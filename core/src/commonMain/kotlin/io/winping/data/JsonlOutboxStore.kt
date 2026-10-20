package io.winping.data

import io.winping.core.Envelope
import io.winping.core.OutboxStore

/**
 * 出站队列的 JSONL 持久化：追加写，删除时整体重写。
 *
 * 验证码短信体量很小（每天几条到几十条），不需要数据库。
 * 真要升级就把这一个类换成 SQLite 实现，[io.winping.core.Outbox] 完全不用动。
 *
 * `seq` 高水位落在**另一个文件**（`ProtocolDefaults.OUTBOX_SEQ_FILE`）：
 * 队列全部 ACK 后这里会被重写成空文件，高水位必须留在别处。
 *
 * 队列内容常驻内存，否则每次 ACK 都要「全量读 + 全量重写」一次，N 条消息就是 O(N²)。
 * 线程安全由调用方 [io.winping.core.Outbox] 的互斥锁保证（它是唯一的调用者）。
 */
class JsonlOutboxStore(
    private val file: TextFile,
    private val seqFile: TextFile,
) : OutboxStore {

    private var cache: MutableList<Envelope>? = null

    override suspend fun load(): List<Envelope> = entries().toList()

    override suspend fun append(envelope: Envelope) {
        val entries = entries()
        // 先写文件、再改缓存：写失败时不会留下「文件里没有、内存里却有」的幽灵条目。
        file.appendLine(Envelope.encode(envelope))
        entries += envelope
    }

    override suspend fun remove(id: String) {
        val entries = entries()
        // 未命中就直接返回：老实现无论是否删掉都会重写一遍整份文件。
        if (!entries.removeAll { it.id == id }) return
        file.rewrite(EnvelopeLines.encodeAll(entries))
    }

    override suspend fun loadSeq(): Long =
        seqFile.readLines().firstOrNull()?.trim()?.toLongOrNull() ?: 0L

    override suspend fun saveSeq(seq: Long) {
        seqFile.rewrite(listOf(seq.toString()))
    }

    private fun entries(): MutableList<Envelope> =
        cache ?: EnvelopeLines.decodeAll(file.readLines()).toMutableList().also { cache = it }
}
