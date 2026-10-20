package io.winping.data

/** 平台无关的文本文件端口。持久化语义在 [JsonlOutboxStore]，实现只做 I/O。 */
interface TextFile {
    fun readLines(): List<String>
    fun appendLine(line: String)

    /** 整体重写。实现应尽量原子，避免写一半被强杀导致文件损坏。 */
    fun rewrite(lines: List<String>)
}
