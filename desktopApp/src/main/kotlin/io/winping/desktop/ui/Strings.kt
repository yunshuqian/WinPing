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
    const val ACTION_REFRESH_KEY = "刷新密钥"
    const val ACTION_OK = "知道了"

    /** 端口被占用时的交互式对话框。 */
    const val PORT_DIALOG_TITLE = "监听端口被占用"
    const val PORT_DIALOG_LABEL = "新端口"
    const val PORT_DIALOG_ACTION_USE = "使用新端口重启"
    const val PORT_DIALOG_ACTION_EXIT = "不用了，退出"

    fun portOccupied(addr: String, reason: String): String =
        "无法监听 $addr。\n原因：$reason\n请输入一个未被占用的新端口，桌面端会用它重启。\n" +
            "注意：换端口后手机端「桌面端地址」也要同步改（或重新点一次自动发现）。"

    fun portInvalid(raw: String): String = "「$raw」不是有效端口，请输入 1–65535 的数字。"
    const val PORT_STILL_OCCUPIED = "该端口也被占用，请换一个。"

    const val EMPTY_HISTORY = "暂无同步记录"

    const val STATUS_NOT_STARTED = "未启动"
    const val STATUS_RUNNING = "运行中"
    const val STATUS_LISTEN = "监听"
    const val STATUS_UPTIME = "已运行"

    const val NOTICE_ALREADY_RUNNING_TITLE = "WinPing 已在运行"
    const val NOTICE_ALREADY_RUNNING_BODY =
        "检测到已有一个 WinPing 桌面端实例在运行，本次启动已退出。\n" +
            "请在任务栏切到已有窗口，或先关闭它再重新启动。"

    /** 空值占位符。 */
    const val BLANK = "—"

    fun running(listen: String, uptimeSeconds: Long): String =
        "$STATUS_RUNNING · $STATUS_LISTEN $listen · $STATUS_UPTIME ${uptimeSeconds}s"

    fun historyItem(seq: Long, from: String): String = "#$seq  $from"
}
