package io.winping.desktop.sink

import io.winping.core.Envelope

/**
 * 「落地」端口：信封到达后写到哪里去。
 *
 * 桌面端是无状态落地端（ADR-001），不做任何业务判断 —— 验证码已在手机端
 * 提取并固化进 [Envelope.code]。这里只决定"复制什么"和"记在哪里"。
 */
interface Sink {
    val name: String
    fun deliver(envelope: Envelope): LandResult
}

/** 一次落地的结果，回传给手机端写进 ACK。 */
data class LandResult(
    /** 是否真的写进了剪贴板。 */
    val copied: Boolean,
    /** CODE 或 MESSAGE。 */
    val mode: String,
    /** 非空表示失败原因。 */
    val error: String? = null,
) {
    val ok: Boolean get() = error == null

    companion object {
        fun failed(reason: String) = LandResult(copied = false, mode = "", error = reason)
    }
}

/**
 * 依次调用多个落地器。全部失败才算失败 —— 历史写失败不该让剪贴板白白写了。
 * 回传给手机的 [LandResult] 优先取真正写了剪贴板的那个，避免 ACK 里的 mode 失真。
 *
 * 但**部分失败必须可见**：之前剪贴板成功就直接吞掉历史写失败，日志里毫无痕迹，
 * 线上查"为什么历史没记录"时会一无所获。
 *
 * 另一种必须可见的情况：**没有任何落地器报告 `copied = true`**。此时 ACK 仍会回
 * `stored = true`，手机端据此出队 —— 也就是说消息被「确认落地」了，却没进剪贴板。
 */
class CompositeSink(
    private val sinks: List<Sink>,
    private val log: (String) -> Unit = {},
) : Sink {

    override val name: String = "composite"

    override fun deliver(envelope: Envelope): LandResult {
        if (sinks.isEmpty()) return LandResult.failed("no sink configured")

        var clipboardResult: LandResult? = null
        var fallback: LandResult? = null
        var firstError: String? = null

        for (sink in sinks) {
            val result = sink.deliver(envelope)
            if (!result.ok) {
                if (firstError == null) firstError = "${sink.name}: ${result.error}"
                log("sink/${sink.name} failed: ${result.error}")
                continue
            }
            fallback = result
            if (result.copied && clipboardResult == null) clipboardResult = result
        }

        val result = clipboardResult ?: fallback ?: LandResult.failed(firstError ?: "all sinks failed")

        // 成功但没人真正复制：ACK 会让手机端出队，而用户拿不到验证码。至少要留下痕迹。
        if (result.ok && clipboardResult == null) {
            log(
                "sink/composite: no sink reported copied=true " +
                    "(mode=${result.mode}); ACK stored=true will dequeue a message that never reached the clipboard"
            )
        }
        return result
    }
}

/**
 * 按 [Envelope.id] 的幂等闸门 —— 兑现 ARCHITECTURE §4.1「多通道并存时落地端按 id 幂等去重」。
 *
 * 存在的理由：ACK 可能在「桌面已落地、连接先断」时丢失，手机会重发同一条信封。
 * 没有这层就会写两次剪贴板、历史里多出一条重复记录。
 *
 * 重复 id **不重复落地，但仍然回「已存储」** —— 手机端要的是「这条已经安全落地」这个事实，
 * 它据此出队；再回一次失败只会让它永远重发。
 *
 * `seenIds` 用历史记录预热：进程重启、内存被清空之后，早先已落地的 id 仍然记得。
 */
class DuplicateGuardSink(
    private val delegate: Sink,
    seenIds: Collection<String> = emptyList(),
    private val capacity: Int = DEFAULT_CAPACITY,
    private val log: (String) -> Unit = {},
) : Sink {

    override val name: String = "dedup"

    // 多连接可能并发投递，而 LinkedHashSet 不是线程安全的。
    private val lock = Any()
    private val seen = LinkedHashSet<String>()

    init {
        seenIds.forEach { remember(it) }
    }

    override fun deliver(envelope: Envelope): LandResult = synchronized(lock) {
        if (!remember(envelope.id)) {
            log("sink/dedup: duplicate id ${envelope.id}, skipping (already landed)")
            return LandResult(copied = false, mode = "")
        }

        val result = delegate.deliver(envelope)
        // 落地失败不算「已处理」：把 id 放回去，后续重试仍会正常走一遍落地。
        if (!result.ok) seen.remove(envelope.id)
        result
    }

    /** 返回 true 表示首次见到，false 表示重复。容量到时淘汰最旧的记录。 */
    private fun remember(id: String): Boolean {
        if (!seen.add(id)) return false
        while (seen.size > capacity) {
            val iterator = seen.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
        return true
    }

    private companion object {
        const val DEFAULT_CAPACITY = 1_024
    }
}
