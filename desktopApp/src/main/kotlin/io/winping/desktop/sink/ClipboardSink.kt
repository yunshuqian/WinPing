package io.winping.desktop.sink

import io.winping.core.Envelope
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

/** 把验证码写进系统剪贴板：[MODE_MESSAGE] 复制整条正文，[MODE_CODE]（默认）只复制验证码、无码直接跳过。 */
class ClipboardSink(private val mode: String = MODE_CODE) : Sink {

    override val name: String = "clipboard"

    override fun deliver(envelope: Envelope): LandResult {
        val code = envelope.code
        val text: String
        val usedMode: String
        if (mode == MODE_MESSAGE) {
            text = envelope.body
            usedMode = MODE_MESSAGE
        } else {
            // 非验证码：不复制也不回退正文，剪贴板保持原样。ok=true 让手机端正常出队（历史仍有记录）。
            if (code.isNullOrBlank()) return LandResult(copied = false, mode = "")
            text = code
            usedMode = MODE_CODE
        }

        return runCatching {
            val clipboard = Toolkit.getDefaultToolkit().systemClipboard
            clipboard.setContents(StringSelection(text), null)
            LandResult(copied = true, mode = usedMode)
        }.getOrElse {
            LandResult(copied = false, mode = usedMode, error = "clipboard: ${it.message}")
        }
    }

    companion object {
        const val MODE_CODE = "CODE"
        const val MODE_MESSAGE = "MESSAGE"
    }
}
