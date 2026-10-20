package io.winping.core

/**
 * 两端共享的协议级常量。
 *
 * 端口、路径、应用目录这类值原本在 Android 与桌面各硬编码一份，
 * 改一端忘另一端就会漂移。提到这里，只此一份。
 */
object ProtocolDefaults {

    /** 局域网 WebSocket 端口。 */
    const val PORT = 8870

    /** WebSocket 路径。 */
    const val PATH = "/sms"

    /** UDP 发现信标端口。 */
    const val BEACON_PORT = 8871

    /** 信标广播间隔（毫秒）。 */
    const val BEACON_INTERVAL_MS = 2_000L

    /** 应用数据目录名（相对用户主目录）。 */
    const val APP_DIR = ".winping"

    /** 手机端待发队列文件名。 */
    const val OUTBOX_FILE = "outbox.jsonl"

    /**
     * 手机端 seq 高水位文件名。**刻意与 [OUTBOX_FILE] 分开**：
     * 队列 ACK 完会被重写成空文件，高水位必须留在别处，否则重启后 seq 归零、`id` 复用。
     */
    const val OUTBOX_SEQ_FILE = "outbox.seq"

    /** 桌面端落地历史文件名。 */
    const val HISTORY_FILE = "history.jsonl"

    /** 信标载荷里的应用标识。 */
    const val APP_ID = "winping"

    /**
     * 日志 TAG。原本是三个 `"WinPing"` 字面量散在 Android 侧，
     * 统一到这里，`adb logcat -s WinPing` 才不会被哪天的手滑改字打空。
     */
    const val LOG_TAG = "WinPing"

    /** 默认连回本机的 endpoint。由端口与路径派生，不在两端各写一份。 */
    val DEFAULT_ENDPOINT: String = "ws://127.0.0.1:$PORT$PATH"
}
