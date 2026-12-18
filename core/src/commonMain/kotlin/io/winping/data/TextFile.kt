package io.winping.data

/** 平台无关的文本文件端口。持久化语义在 [JsonlOutboxStore]，实现只做 I/O。 */
interface TextFile {
    fun readLines(): List<String>
    fun appendLine(line: String)

    fun rewrite(lines: List<String>)
}
