package io.winping.data

/**
 * 平台无关的文本文件端口。
 *
 * 持久化语义（JSONL 追加、删除时重写、坏行容错）全部在 [JsonlOutboxStore] 里，
 * 平台侧只提供这层薄薄的 I/O 胶水 —— 两端各自 15 行，且没有任何业务逻辑可漂移。
 */
interface TextFile {
    fun readLines(): List<String>
    fun appendLine(line: String)

    /** 整体重写。实现应尽量原子，避免写一半被强杀导致文件损坏。 */
    fun rewrite(lines: List<String>)
}
