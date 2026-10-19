package io.winping.data

import java.io.File

/**
 * JVM 侧的 [TextFile] 适配器。纯 I/O，不含任何业务语义。
 *
 * 放在 `jvmCommonMain`，Android 与桌面两个目标共用同一份 —— 两者都是 JVM。
 * 持久化语义在 [JsonlOutboxStore] / [io.winping.data.EnvelopeLines]，这里只碰磁盘。
 */
class JvmTextFile(path: String) : TextFile {

    private val file = File(path)

    override fun readLines(): List<String> {
        if (!file.exists()) return emptyList()
        return file.readLines()
    }

    override fun appendLine(line: String) {
        file.parentFile?.mkdirs()
        file.appendText(line + "\n")
    }

    override fun rewrite(lines: List<String>) {
        file.parentFile?.mkdirs()
        val suffix = if (lines.isEmpty()) "" else "\n"
        // 原子替换，避免写一半被强杀导致队列损坏。
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(lines.joinToString(separator = "\n", postfix = suffix))
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }
}
