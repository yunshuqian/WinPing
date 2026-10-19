package io.winping.data

import io.winping.core.Envelope

/**
 * [Envelope] 与 JSONL 文本行之间的转换。
 *
 * 抽出来的理由：`JsonlOutboxStore`（手机端队列）和桌面端的 `HistorySink` 都要把
 * 信封写成 JSONL、都要容忍坏行，两处逐字重复的解码逻辑迟早会漂移。
 * 语义只此一份，任何一方单独改都改不了。
 */
object EnvelopeLines {

    /** 解码并跳过坏行。进程被强杀写坏一行时，历史文件不至于整体不可读。 */
    fun decodeAll(lines: List<String>): List<Envelope> =
        lines.asSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line -> runCatching { Envelope.decode(line) }.getOrNull() }
            .toList()

    fun encodeAll(envelopes: List<Envelope>): List<String> =
        envelopes.map { Envelope.encode(it) }
}
