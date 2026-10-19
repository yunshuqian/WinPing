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

        return clipboardResult ?: fallback ?: LandResult.failed(firstError ?: "all sinks failed")
    }
}
