package io.winping.data

import io.winping.core.Envelope

/** [Envelope] 与 JSONL 文本行的转换。供队列与桌面端历史共用，坏行容错只此一份。 */
object EnvelopeLines {

    /** 解码并跳过坏行。进程被强杀写坏一行时，历史文件不至于整体不可读。 */
    fun decodeAll(lines: List<String>): List<Envelope> = lines.asSequence()
        .filter { it.isNotBlank() }
        .mapNotNull { line -> runCatching { Envelope.decode(line) }.getOrNull() }
        .toList()

    fun encodeAll(envelopes: List<Envelope>): List<String> = envelopes.map { Envelope.encode(it) }
}
