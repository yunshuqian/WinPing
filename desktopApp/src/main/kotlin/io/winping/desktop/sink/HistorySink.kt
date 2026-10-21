package io.winping.desktop.sink

import io.winping.core.Envelope
import io.winping.data.EnvelopeLines
import io.winping.data.TextFile

/**
 * 把信封追加进 JSONL 历史文件，并按 [limit] 裁掉最老的条目。
 * 历史常驻内存，写入走「改内存 → 整体重写」（裁剪本来就要重写，追加写保证不了上限）。
 */
class HistorySink(
    private val file: TextFile,
    private val limit: Int = DEFAULT_LIMIT,
) : Sink {

    override val name: String = "history"

    private val lock = Any()

    /** 惰性加载；本进程是唯一写方，所以缓存不会失效。 */
    private var cache: MutableList<Envelope>? = null

    override fun deliver(envelope: Envelope): LandResult {
        return runCatching {
            synchronized(lock) {
                val entries = loadLocked()
                entries += envelope
                if (limit > 0 && entries.size > limit) {
                    entries.subList(0, entries.size - limit).clear()
                }
                file.rewrite(EnvelopeLines.encodeAll(entries))
            }
            // 历史不碰剪贴板：copied=false、mode 留空，不冒领剪贴板的结果。
            LandResult(copied = false, mode = "")
        }.getOrElse {
            LandResult.failed("history: ${it.message}")
        }
    }

    /** 当前历史，最新在前。 */
    fun entries(): List<Envelope> = synchronized(lock) {
        loadLocked().asReversed().toList()
    }

    /** 清空历史（落盘与内存）。先写文件、成功后换缓存，失败时旧数据仍可继续用。 */
    fun clear(): Boolean = runCatching {
        synchronized(lock) {
            file.rewrite(emptyList())
            cache = mutableListOf()
        }
    }.isSuccess

    /** 调用方必须持有 [lock]。 */
    private fun loadLocked(): MutableList<Envelope> = cache ?: EnvelopeLines.decodeAll(file.readLines()).toMutableList().also { cache = it }

    companion object {
        const val DEFAULT_LIMIT = 300
    }
}
