package io.winping.desktop.ui

/**
 * 桌面端界面与状态文案。
 *
 * 集中一处，而不是散在 Composable 里当字面量 —— 便于后续国际化，
 * 也避免同一个词在多个地方拼写不一致。
 */
object Strings {

    const val APP_TITLE = "WinPing 桌面端"

    const val LABEL_LISTEN = "监听地址"
    const val LABEL_PAIRING_KEY = "配对密钥"
    const val SECTION_RECENT = "最近同步"

    const val ACTION_REFRESH = "刷新"
    const val ACTION_OK = "知道了"

    const val EMPTY_HISTORY = "暂无同步记录"

    const val STATUS_NOT_STARTED = "未启动"
    const val STATUS_RUNNING = "运行中"
    const val STATUS_LISTEN = "监听"
    const val STATUS_UPTIME = "已运行"

    const val NOTICE_ALREADY_RUNNING_TITLE = "WinPing 已在运行"
    const val NOTICE_ALREADY_RUNNING_BODY =
        "检测到已有一个 WinPing 桌面端实例在运行，本次启动已退出。\n" +
            "请在任务栏切到已有窗口，或先关闭它再重新启动。"

    const val NOTICE_BIND_FAILED_TITLE = "监听端口被占用，WinPing 未启动"

    /** 绑定失败（多为端口被别的程序占用）的说明。 */
    fun bindFailed(addr: String, reason: String): String =
        "无法监听 $addr，本次启动已退出。\n原因：$reason\n" +
            "请先关闭占用该端口的程序，或用 -port 换一个端口后重试。"

    /** 空值占位符。 */
    const val BLANK = "—"

    fun running(listen: String, uptimeSeconds: Long): String =
        "$STATUS_RUNNING · $STATUS_LISTEN $listen · $STATUS_UPTIME ${uptimeSeconds}s"

    fun recentSection(limit: Int): String = "$SECTION_RECENT（最多 $limit 条）"

    fun historyItem(seq: Long, from: String): String = "#$seq  $from"
}
