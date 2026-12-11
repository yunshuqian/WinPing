package io.winping.desktop.ui

/** 桌面端界面与状态文案，集中一处便于国际化，避免同一词多处拼写不一致。 */
object Strings {

    const val APP_TITLE = "WinPing 桌面端"

    const val LABEL_LISTEN = "监听地址"
    const val LABEL_PAIRING_KEY = "配对密钥"
    const val LABEL_MAX_CONNECTIONS = "最大连接数"
    const val SECTION_RECENT = "最近同步"

    const val ACTION_REFRESH = "刷新"
    const val ACTION_REFRESH_KEY = "刷新密钥"
    const val ACTION_CHANGE_PORT = "修改端口"
    const val ACTION_CHANGE_MAX_CONNECTIONS = "修改上限"
    const val ACTION_CLEAR_HISTORY = "清空历史"
    const val ACTION_APPLY = "应用"
    const val ACTION_CANCEL = "取消"
    const val ACTION_CLEAR = "清空"
    const val ACTION_OK = "知道了"

    /** 运行中修改监听端口的对话框。 */
    const val PORT_EDIT_TITLE = "修改监听端口"
    const val PORT_EDIT_LABEL = "端口"
    const val PORT_EDIT_HINT = "改完立即生效并记住；手机端「桌面端地址」需同步改成新端口，或重新点一次自动发现。"

    fun portChangeFailed(reason: String): String = "无法改用该端口：$reason"

    /** 运行中修改连接上限的对话框（审查 R-53(10-21)）。 */
    const val MAX_CONN_EDIT_TITLE = "修改最大连接数"
    const val MAX_CONN_EDIT_LABEL = "上限"
    const val MAX_CONN_EDIT_HINT = "同时在线的手机连接数上限（含未鉴权连接），改完立即生效并记住；多台手机或频繁重连时可调大。"

    fun maxConnInvalid(raw: String): String = "「$raw」不是有效上限，请输入 ≥ 1 的数字。"

    /** 清空历史前的确认弹窗。 */
    const val CLEAR_HISTORY_TITLE = "清空历史记录"
    const val CLEAR_HISTORY_BODY = "将删除桌面端保存的全部验证码历史，此操作不可撤销。"

    /** 右上角主题切换的三个选项。 */
    const val THEME_SYSTEM = "跟随系统"
    const val THEME_LIGHT = "浅色"
    const val THEME_DARK = "深色"

    /** 端口被占用时的交互式对话框。 */
    const val PORT_DIALOG_TITLE = "监听端口被占用"
    const val PORT_DIALOG_LABEL = "新端口"
    const val PORT_DIALOG_ACTION_USE = "使用新端口重启"
    const val PORT_DIALOG_ACTION_EXIT = "不用了，退出"

    fun portOccupied(addr: String, reason: String): String = "无法监听 $addr。\n原因：$reason\n请输入一个未被占用的新端口，桌面端会用它重启。\n" +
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

    const val BLANK = "—"

    fun running(listen: String, uptimeSeconds: Long): String = "$STATUS_RUNNING · $STATUS_LISTEN $listen · $STATUS_UPTIME ${uptimeSeconds}s"

    fun historyItem(seq: Long, from: String): String = "#$seq  $from"

    /** 托盘气泡。不带验证码原文，与日志同口径（敏感内容只留形态）。 */
    const val NOTIFY_LANDED_TITLE = "WinPing"
    fun notifyLanded(seq: Long): String = "验证码已复制到剪贴板（#$seq）"

    const val NOTIFY_HIDE_HINT_TITLE = "WinPing 已最小化到托盘"
    const val NOTIFY_HIDE_HINT_BODY = "程序仍在后台收码；点托盘图标回到主窗口，退出请右键选「退出」"

    /** 托盘菜单与界面开关行。 */
    const val TRAY_SHOW_WINDOW = "显示主窗口"
    const val TRAY_AUTO_START = "开机自动启动"
    const val TRAY_EXIT = "退出"
    const val LABEL_AUTO_START = "开机自动启动"
    const val LABEL_TRAY_RESIDENT = "关闭窗口时最小化到托盘"
}
