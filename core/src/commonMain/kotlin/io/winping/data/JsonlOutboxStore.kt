package io.winping.data

import io.winping.core.Envelope
import io.winping.core.OutboxStore
import io.winping.core.RawSms
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 出站队列 JSONL；可选状态文件保存有界判重和永久失败记录，旧队列格式不变。 */
class JsonlOutboxStore(
    private val file: TextFile,
    private val seqFile: TextFile,
    private val stateFile: TextFile? = null,
) : OutboxStore {
    private var cache: MutableList<Envelope>? = null
    private val json = Json { ignoreUnknownKeys = true }
    private var state: PersistentState? = null

    override suspend fun load(): List<Envelope> = activeEntries().toList()

    override suspend fun append(envelope: Envelope) {
        val entries = entries()
        file.appendLine(Envelope.encode(envelope))
        entries += envelope
    }

    override suspend fun removeAll(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val targets = ids.toHashSet()
        val entries = entries()
        if (!entries.removeAll { it.id in targets }) return
        file.rewrite(EnvelopeLines.encodeAll(entries))
    }

    override suspend fun loadSeq(): Long = seqFile.readLines().firstOrNull()?.trim()?.toLongOrNull() ?: 0L

    override suspend fun saveSeq(seq: Long) {
        seqFile.rewrite(listOf(seq.toString()))
    }

    /** 用原始内容恢复手机侧判重，防止进程重启后旧验证码再次复制。 */
    suspend fun recentMessages(): List<RawSms> = persistent().recent.map {
        RawSms(from = it.from, body = it.body, receivedAt = it.recordedAt)
    }

    suspend fun rememberMessage(raw: RawSms) {
        val current = persistent()
        val recent = current.recent.filterNot { it.from == raw.from && it.body == raw.body } +
            RecentMessage(raw.from, raw.body, System.currentTimeMillis())
        persist(current.copy(recent = recent.takeLast(RECENT_CAPACITY)))
    }

    suspend fun forgetMessage(from: String, body: String) {
        val current = persistent()
        persist(current.copy(recent = current.recent.filterNot { it.from == from && it.body == body }))
    }

    /** 永久拒绝不再自动发送，但保留原始信封供用户重试或明确丢弃。 */
    suspend fun quarantine(id: String, reason: String) {
        val current = persistent()
        val item = entries().find { it.id == id } ?: return
        // 队列先保留到失败状态安全落盘；崩溃时宁可重发，也不能静默丢消息。
        val failed = current.failed.filterNot { it.envelope.id == id } +
            FailedMessage(item, reason, System.currentTimeMillis())
        persist(current.copy(failed = failed))
        removeAll(listOf(id))
    }

    suspend fun failedCount(): Int = persistent().failed.size

    suspend fun lastFailure(): String? = persistent().failed.maxByOrNull { it.failedAt }?.reason

    suspend fun retryFailed(): Int {
        val current = persistent()
        val count = current.failed.size
        if (count == 0) return 0
        val entries = entries()
        // quarantine 先落失败状态再删队列，中途崩溃时原条目可能仍在队列里，必须按 id 去重。
        val known = entries.mapTo(HashSet()) { it.id }
        val restored = current.failed.map { it.envelope }.filterNot { it.id in known }
        if (restored.isNotEmpty()) {
            val next = (entries + restored).toMutableList()
            // 先写回队列再清失败状态：中途失败最多多留一份失败记录，不会静默丢消息。
            file.rewrite(EnvelopeLines.encodeAll(next))
            cache = next
        }
        persist(current.copy(failed = emptyList()))
        return count
    }

    suspend fun discardFailed(): Int {
        val current = persistent()
        val count = current.failed.size
        if (count == 0) return 0
        persist(current.copy(failed = emptyList()))
        return count
    }

    private fun entries(): MutableList<Envelope> = cache ?: EnvelopeLines.decodeAll(file.readLines()).toMutableList().also { cache = it }

    private fun activeEntries(): MutableList<Envelope> {
        val failedIds = persistent().failed.mapTo(HashSet()) { it.envelope.id }
        return entries().filterNot { it.id in failedIds }.toMutableList()
    }

    private fun persistent(): PersistentState = state ?: stateFile?.readLines()?.lastOrNull { it.isNotBlank() }
        ?.let { runCatching { json.decodeFromString<PersistentState>(it) }.getOrNull() }
        .let { it ?: PersistentState() }
        .also { state = it }

    private fun persist(next: PersistentState) {
        stateFile?.rewrite(listOf(json.encodeToString(PersistentState.serializer(), next)))
        state = next
    }

    @Serializable
    private data class PersistentState(
        val recent: List<RecentMessage> = emptyList(),
        val failed: List<FailedMessage> = emptyList(),
    )

    @Serializable
    private data class RecentMessage(val from: String, val body: String, val recordedAt: Long)

    @Serializable
    private data class FailedMessage(val envelope: Envelope, val reason: String, val failedAt: Long)

    private companion object {
        const val RECENT_CAPACITY = 512
    }
}
