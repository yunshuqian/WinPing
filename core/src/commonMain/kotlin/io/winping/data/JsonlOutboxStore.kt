package io.winping.data

import io.winping.core.Envelope
import io.winping.core.OutboxStore

/**
 * 出站队列的 JSONL 持久化：追加写，删除时整体重写。
 *
 * 验证码短信体量很小（每天几条到几十条），不需要数据库。
 * 真要升级就把这一个类换成 SQLite 实现，[io.winping.core.Outbox] 完全不用动。
 */
class JsonlOutboxStore(private val file: TextFile) : OutboxStore {

    override suspend fun load(): List<Envelope> =
        EnvelopeLines.decodeAll(file.readLines())

    override suspend fun append(envelope: Envelope) {
        file.appendLine(Envelope.encode(envelope))
    }

    override suspend fun remove(id: String) {
        val kept = load().filterNot { it.id == id }
        file.rewrite(EnvelopeLines.encodeAll(kept))
    }
}
