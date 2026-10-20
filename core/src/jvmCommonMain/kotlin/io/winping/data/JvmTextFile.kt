package io.winping.data

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * JVM 侧的 [TextFile] 适配器。纯 I/O，不含任何业务语义。
 *
 * 放在 `jvmCommonMain`，Android 与桌面两个目标共用同一份 —— 两者都是 JVM。
 * 持久化语义在 [JsonlOutboxStore] / [EnvelopeLines]，这里只碰磁盘。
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
        try {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            fallbackRename(tmp)
        }
    }

    /**
     * 平台不支持原子移动时的退路。
     *
     * **两次 rename 的返回值都必须检查**：老实现忽略第二次的返回值，一旦失败就是
     * 「旧文件已删、新文件没上位」—— 整份 outbox / history 静默清空，
     * 而调用方因为外面套着 runCatching，看到的是成功。
     */
    private fun fallbackRename(tmp: File) {
        if (tmp.renameTo(file)) return
        file.delete()
        if (!tmp.renameTo(file)) {
            throw IOException("failed to replace ${file.path} with ${tmp.path}")
        }
    }
}
