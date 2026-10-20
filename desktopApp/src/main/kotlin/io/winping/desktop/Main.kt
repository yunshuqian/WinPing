package io.winping.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberDialogState
import androidx.compose.ui.window.rememberWindowState
import io.winping.core.ProtocolDefaults
import io.winping.desktop.sink.ClipboardSink
import io.winping.desktop.sink.HistorySink
import io.winping.desktop.ui.App
import io.winping.desktop.ui.AppText
import io.winping.desktop.ui.Strings
import io.winping.desktop.ui.SystemTheme
import io.winping.desktop.ui.WinPingTheme
import io.winping.desktop.ui.cjkSerifFamilyName
import kotlinx.coroutines.delay
import java.awt.Color
import java.awt.Font
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.ItemEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.net.InetSocketAddress
import java.net.ServerSocket
import javax.swing.BorderFactory
import javax.swing.JCheckBoxMenuItem
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JWindow
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.border.EmptyBorder
import kotlin.system.exitProcess

/**
 * WinPing 桌面端入口：无状态落地端（ADR-001），收信封 → 写剪贴板 + 历史 → 回 ACK。
 * 启动前置：先取单实例锁，再等监听就绪；任一失败都用窗口告知并退出，避免「窗口开着却永不监听」。
 */
fun main(args: Array<String>) {
    val options = parseArgs(args)

    // 密钥优先级：命令行 > 环境变量 > 已落盘（没有就首次生成）。
    // 显式给的也落盘，避免「-key 调试完、改双击就配不上手机」（进度 10-20 §九#6）。
    val pairingKey = Config.resolvePairingKey(options[OPT_KEY] ?: System.getenv(ENV_KEY))

    val cfg = Config(
        listenHost = options[OPT_HOST] ?: Config.DEFAULT_HOST,
        listenPort = options.int(OPT_PORT, ProtocolDefaults.PORT),
        path = options[OPT_PATH] ?: ProtocolDefaults.PATH,
        pairingKey = pairingKey,
        // 统一用协议值（CODE / MESSAGE），命令行大小写不敏感。
        clipboardMode = resolveClipboardMode(options[OPT_CLIPBOARD]),
        historyPath = options[OPT_HISTORY] ?: Config.defaultHistoryPath(),
        historyLimit = options.int(OPT_HISTORY_LIMIT, HistorySink.DEFAULT_LIMIT),
        enableBeacon = options[OPT_BEACON]?.toBoolean() ?: true,
        beaconPort = options.int(OPT_BEACON_PORT, ProtocolDefaults.BEACON_PORT),
    )

    // 单实例锁必须先于端口绑定：拿不到锁说明已有实例在运行，直接退出。
    val lockResult = acquireLock()
    if (lockResult is LockResult.Duplicate) {
        println("winping: 检测到已有实例在运行，本次启动退出")
        showNotice(Strings.NOTICE_ALREADY_RUNNING_TITLE, Strings.NOTICE_ALREADY_RUNNING_BODY)
        return
    }
    val instanceLock = (lockResult as? LockResult.Held)?.lock

    // 绑定失败不直接退出：弹窗让用户输入可用新端口并用它重启；单实例锁全程持有到真正退出。
    // 重试循环必须由 main 自己驱动：application{} 的事件循环在「窗口数为 0」时就会结束（Compose 1.7），
    // 启动/换端口的空窗期会误触发退出；弹窗轮次用 exitProcessOnExit = false，关窗只结束那一轮循环、不杀进程。
    // 落地事件打点 + 托盘提示：码一到就刷新界面、弹气泡，不等轮询。
    val landedTick = mutableStateOf(0)
    // 关窗隐藏到托盘后窗口只是不可见（不销毁），常驻靠的就是这面状态。
    val windowVisible = mutableStateOf(true)
    val autoStart = AutoStart { message -> println("winping: $message") }
    val autoStartEnabled = mutableStateOf(autoStart.isEnabled())
    val setAutoStart: (Boolean) -> Unit = { enabled ->
        autoStart.setEnabled(enabled)
        autoStartEnabled.value = autoStart.isEnabled()
    }
    // 托盘常驻偏好（落盘）：开 = 关窗隐藏到托盘；关 = 点 X 彻底退出，且不建托盘图标。
    val trayResident = mutableStateOf(Config.loadTrayResident())
    var exitTarget: DesktopApp? = null
    val tray = TrayNotifier(
        log = { message -> println("winping: $message") },
        isAutoStartEnabled = { autoStartEnabled.value },
        onShowWindow = { windowVisible.value = true },
        onToggleAutoStart = setAutoStart,
        onExit = {
            exitTarget?.stop()
            instanceLock?.release()
            exitProcess(0)
        },
    )
    val setTrayResident: (Boolean) -> Unit = { enabled ->
        Config.saveTrayResident(enabled)
        trayResident.value = enabled
        // 关掉常驻就把图标一并摘了：设置说不要托盘，托盘里就不该有它。
        if (!enabled) tray.removeIcon()
    }

    var activeCfg = cfg
    var daemon: DesktopApp? = null
    while (daemon == null) {
        val candidate = DesktopApp(
            cfg = activeCfg,
            log = { message -> println("winping: $message") },
            onLanded = { seq ->
                landedTick.value++
                // 常驻关 = 不要托盘图标，气泡自然也不弹（气泡要挂图标才显示）。
                if (trayResident.value) tray.notifyLanded(seq)
            },
        )
        when (val outcome = candidate.start()) {
            is StartOutcome.Ready -> daemon = candidate
            is StartOutcome.BindFailed -> {
                candidate.stop()
                val newPort = promptNewPort(listenAddress(activeCfg), outcome.reason)
                if (newPort == null) {
                    instanceLock?.release()
                    return
                }
                activeCfg = activeCfg.copy(listenPort = newPort)
            }
        }
    }
    val startedDaemon = daemon
    exitTarget = startedDaemon

    application {
        var state by remember { mutableStateOf(startedDaemon.snapshot()) }

        // 落地立刻刷新；2s 轮询只兜底「运行时长」走时字段。窗口隐藏（托盘）时两者都停摆：
        // snapshot 没有观察者、只是白分配，省下这笔 CPU 与 GC 抖动。
        LaunchedEffect(landedTick.value) {
            if (windowVisible.value) state = startedDaemon.snapshot()
        }
        LaunchedEffect(windowVisible.value) {
            if (windowVisible.value) state = startedDaemon.snapshot()
        }
        LaunchedEffect(Unit) {
            while (true) {
                if (windowVisible.value) state = startedDaemon.snapshot()
                delay(REFRESH_INTERVAL_MS)
            }
        }

        Window(
            onCloseRequest = {
                if (trayResident.value && SystemTray.isSupported()) {
                    // 常驻开：关窗 = 隐藏到托盘继续收码，真正退出走托盘菜单。
                    windowVisible.value = false
                    tray.notifyHideHint()
                } else {
                    // 常驻关（或托盘不可用）：点 X = 彻底退出，别把没有出口的程序留给用户。
                    startedDaemon.stop()
                    exitApplication()
                }
            },
            visible = windowVisible.value,
            title = "WinPing",
            state = rememberWindowState(width = WINDOW_WIDTH.dp, height = WINDOW_HEIGHT.dp),
        ) {
            WinPingTheme {
                // 托盘隐藏时把整棵场景移出组合，释放 Compose 场景图与 skiko 字体/文本缓存；
                // 窗口本体仍驻留组合（Compose 1.7 窗口数为 0 才会退出事件循环，见前注）。
                if (windowVisible.value) {
                    App(
                        state = state,
                        autoStartEnabled = autoStartEnabled.value,
                        onToggleAutoStart = setAutoStart,
                        trayResident = trayResident.value,
                        onToggleTrayResident = setTrayResident,
                        onRefresh = { state = startedDaemon.snapshot() },
                        onRefreshKey = {
                            startedDaemon.refreshPairingKey()
                            state = startedDaemon.snapshot()
                        },
                        onRecopy = { startedDaemon.copyToClipboard(it) },
                    )
                }
            }
        }
    }

    instanceLock?.release()
}

/**
 * 端口被占用时的交互式处理：让用户输入新端口，校验有效且未被占用后才返回；null 表示用户放弃。
 * 每次弹窗是一轮独立的 `application(exitProcessOnExit = false)` —— 默认值 true 会在窗口全关时
 * `exitProcess(0)`，那正是「点重启就闪退」的根因（Swing 对话框在 skiko 下黑屏，也不可用）。
 */
private fun promptNewPort(failedAddress: String, reason: String): Int? {
    val result = java.util.concurrent.atomic.AtomicReference<Int?>(null)
    application(exitProcessOnExit = false) {
        DialogWindow(
            onCloseRequest = ::exitApplication,
            title = Strings.PORT_DIALOG_TITLE,
            state = rememberDialogState(size = DpSize(480.dp, 400.dp)),
            resizable = false,
        ) {
            WinPingTheme {
                var text by remember { mutableStateOf("") }
                var error by remember { mutableStateOf<String?>(null) }

                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    AppText(
                        Strings.portOccupied(failedAddress, reason),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = text,
                        onValueChange = {
                            text = it
                            error = null
                        },
                        label = { AppText(Strings.PORT_DIALOG_LABEL) },
                        isError = error != null,
                        supportingText = { error?.let { AppText(it) } },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        TextButton(onClick = ::exitApplication) { AppText(Strings.PORT_DIALOG_ACTION_EXIT) }
                        Button(onClick = {
                            val port = text.trim().toIntOrNull()
                            if (port == null || port !in 1..65535) {
                                error = Strings.portInvalid(text)
                                return@Button
                            }
                            // 与 BridgeServer 同条件的预检：这里 bind 不过，重启也必然失败。
                            if (!isPortFree(port)) {
                                error = Strings.PORT_STILL_OCCUPIED
                                return@Button
                            }
                            result.set(port)
                            exitApplication()
                        }) { AppText(Strings.PORT_DIALOG_ACTION_USE) }
                    }
                }
            }
        }
    }
    return result.get()
}

/** 端口可用性预检：能用与 BridgeServer 相同方式绑定才算可用（Bound 态占用也会被拦下）。 */
private fun isPortFree(port: Int): Boolean = try {
    ServerSocket().use { it.bind(InetSocketAddress(port)) }
    true
} catch (_: Exception) {
    false
}

/** 单实例获取结果：持有 / 已有实例 / 锁不可用。 */
private sealed interface LockResult {
    data class Held(val lock: InstanceLock) : LockResult
    data object Duplicate : LockResult
    data object Unavailable : LockResult
}

/**
 * 取单实例锁。锁文件不可用时**不挡启动**（fail-open）：端口绑定是第二道防线，
 * 沙箱可能拦 `~/.winping` 写入，不能因一个文件问题把用户关在门外。
 */
private fun acquireLock(): LockResult = try {
    InstanceLock.acquire(Config.defaultLockPath())
        ?.let { LockResult.Held(it) }
        ?: LockResult.Duplicate
} catch (e: Exception) {
    println("winping: 单实例锁不可用（${e.message}），继续启动（无单实例保护）")
    LockResult.Unavailable
}

/** 用界面告知用户启动失败/重复启动：jpackage 的 Windows 启动器无控制台，stderr 无处显示。 */
private fun showNotice(title: String, body: String) {
    application {
        DialogWindow(
            onCloseRequest = ::exitApplication,
            title = title,
            state = rememberDialogState(size = DpSize(420.dp, 260.dp)),
            resizable = false,
        ) {
            WinPingTheme {
                Column(
                    modifier = Modifier.padding(24.dp).width(360.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    AppText(title, style = MaterialTheme.typography.titleMedium)
                    AppText(body, style = MaterialTheme.typography.bodyMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = ::exitApplication) { AppText(Strings.ACTION_OK) }
                    }
                }
            }
        }
    }
}

private fun listenAddress(cfg: Config): String = "${cfg.listenHost}:${cfg.listenPort}${cfg.path}"

private fun resolveClipboardMode(raw: String?): String = when (raw?.uppercase()) {
    null, "", ClipboardSink.MODE_CODE -> ClipboardSink.MODE_CODE
    ClipboardSink.MODE_MESSAGE -> ClipboardSink.MODE_MESSAGE
    else -> throw IllegalArgumentException(
        "unsupported clipboard mode: $raw (want ${ClipboardSink.MODE_CODE} or ${ClipboardSink.MODE_MESSAGE})",
    )
}

/** 极简的 `-flag value` 解析，不为此引入命令行库。 */
private fun parseArgs(args: Array<String>): Map<String, String> {
    val result = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val arg = args[i]
        if (arg.startsWith("-")) {
            val name = arg.trimStart('-')
            val hasValue = i + 1 < args.size && !args[i + 1].startsWith("-")
            result[name] = if (hasValue) args[++i] else "true"
        }
        i++
    }
    return result
}

private fun Map<String, String>.int(name: String, default: Int): Int = this[name]?.toIntOrNull() ?: default

// ─── 命令行与环境变量的名字，只此一份 ─────────────────
private const val OPT_HOST = "host"
private const val OPT_PORT = "port"
private const val OPT_PATH = "path"
private const val OPT_KEY = "key"
private const val OPT_CLIPBOARD = "clipboard"
private const val OPT_HISTORY = "history"
private const val OPT_HISTORY_LIMIT = "history-limit"
private const val OPT_BEACON = "beacon"
private const val OPT_BEACON_PORT = "beacon-port"

private const val ENV_KEY = "WINPING_KEY"

private const val REFRESH_INTERVAL_MS = 2_000L

private const val WINDOW_WIDTH = 520
private const val WINDOW_HEIGHT = 780

/**
 * 系统托盘：常驻入口 + 落地气泡。关窗隐藏后靠它回到主窗口 / 真正退出。
 *
 * 占用只有一枚托盘图标 —— 无常驻线程、无定时器；弹气泡只在落地那一刻。
 * 环境不支持托盘（远程桌面 / 精简系统）时静默降级，不影响收码主链路。
 */
private class TrayNotifier(
    private val log: (String) -> Unit,
    private val isAutoStartEnabled: () -> Boolean,
    private val onShowWindow: () -> Unit,
    private val onToggleAutoStart: (Boolean) -> Unit,
    private val onExit: () -> Unit,
) {
    private var icon: TrayIcon? = null
    private var hideHintShown = false

    fun notifyLanded(seq: Long) {
        show(Strings.NOTIFY_LANDED_TITLE, Strings.notifyLanded(seq))
    }

    /** 首次关窗时提醒一句去向，免得用户以为程序退出了。 */
    fun notifyHideHint() {
        if (hideHintShown) return
        hideHintShown = true
        show(Strings.NOTIFY_HIDE_HINT_TITLE, Strings.NOTIFY_HIDE_HINT_BODY)
    }

    private fun show(title: String, text: String) {
        runCatching {
            val trayIcon = icon ?: createIcon() ?: return
            trayIcon.displayMessage(title, text, TrayIcon.MessageType.INFO)
        }.onFailure { log("ui/tray: ${it.message}") }
    }

    private fun createIcon(): TrayIcon? {
        if (!SystemTray.isSupported()) return null
        return runCatching {
            if (SwingUtilities.isEventDispatchThread()) {
                buildIcon()
            } else {
                var created: TrayIcon? = null
                SwingUtilities.invokeAndWait { created = buildIcon() }
                created
            }
        }.onFailure { log("ui/tray: ${it.message}") }.getOrNull()
    }

    /**
     * 托盘菜单必须用 Swing，不能用 AWT 原生菜单：Windows 下原生菜单给中文渲染成方块
     * （`MenuItem.setFont` 对原生菜单无效），Swing 显式指定中文字体才正常。
     */
    private fun buildIcon(): TrayIcon? = runCatching {
        runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }

        val menuFont = cjkMenuFont()
        val popup = JPopupMenu().apply {
            // 托盘弹出的是顶层窗口，不用轻量 popup，避免被窗口裁剪。
            isLightWeightPopupEnabled = false
            isOpaque = true
        }
        // 弹窗锚点按需创建：一枚 1x1 窗口，只在右键时才出现并挪到鼠标处。
        var invoker: JWindow? = null
        val showItem = JMenuItem(Strings.TRAY_SHOW_WINDOW).apply {
            font = menuFont
            addActionListener { onShowWindow() }
        }
        val autoStartItem = JCheckBoxMenuItem(Strings.TRAY_AUTO_START).apply {
            font = menuFont
            state = isAutoStartEnabled()
            addItemListener { event ->
                onToggleAutoStart(event.stateChange == ItemEvent.SELECTED)
            }
        }
        val exitItem = JMenuItem(Strings.TRAY_EXIT).apply {
            font = menuFont
            // 移除图标再退：托盘不支持时 onExit 里没有可移除的图标，先收干净。
            addActionListener {
                removeIcon()
                onExit()
            }
        }
        popup.add(showItem)
        popup.add(autoStartItem)
        popup.addSeparator()
        popup.add(exitItem)
        val styledItems = listOf(showItem, autoStartItem, exitItem)

        TrayIcon(drawEnvelopeIcon(), "WinPing").also { trayIcon ->
            trayIcon.isImageAutoSize = true
            trayIcon.addMouseListener(object : MouseAdapter() {
                override fun mouseReleased(e: MouseEvent) {
                    if (!e.isPopupTrigger) return
                    // 菜单是常驻对象，弹出前自查开关状态，否则勾选会停在创建那一刻。
                    autoStartItem.state = isAutoStartEnabled()
                    // 每次弹出都重新取系统深浅色：用户刚切过主题也能跟上。
                    SystemTheme.refresh()
                    applyMenuColors(popup, styledItems, SystemTheme.isDark)
                    if (popup.isVisible) popup.isVisible = false
                    // Swing 弹窗的 invoker 必须是「正在显示」的组件，TrayIcon 不是 Component；
                    // 用 1x1 窗口当锚点，挪到鼠标处，弹窗就落在鼠标位置。
                    val anchor = invoker ?: JWindow().also {
                        it.setSize(1, 1)
                        it.isVisible = true
                        invoker = it
                    }
                    anchor.setLocation(e.x, e.y)
                    popup.show(anchor, 0, 0)
                }

                // 左键单击 = 显示主窗口，与菜单首项一致。
                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) onShowWindow()
                }
            })
            SystemTray.getSystemTray().add(trayIcon)
            icon = trayIcon
        }
    }.onFailure { log("ui/tray: ${it.message}") }.getOrNull()

    /** 菜单字体跟随界面字体的中文族（开源宋体），不用微软雅黑以免版权问题。 */
    private fun cjkMenuFont(): Font = Font(cjkSerifFamilyName, Font.PLAIN, MENU_FONT_SIZE)

    /**
     * 托盘菜单配色：跟主界面同一套暖灰/青墨色，避免默认系统样式在暗色任务栏上突兀。
     * 选中色走 UIManager（BasicMenuItemUI 在绘制时现取），其余直接落在组件上。
     */
    private fun applyMenuColors(popup: JPopupMenu, items: List<JMenuItem>, dark: Boolean) {
        val bg = if (dark) Color(0xFF1E2120.toInt()) else Color(0xFFFFFFFF.toInt())
        val fg = if (dark) Color(0xFFE1E3E1.toInt()) else Color(0xFF1B1C1B.toInt())
        val border = if (dark) Color(0xFF3F4947.toInt()) else Color(0xFFC1C8C5.toInt())
        val selectionBg = if (dark) Color(0xFF334B48.toInt()) else Color(0xFFD0E8E3.toInt())
        val selectionFg = if (dark) Color(0xFFCEE9E3.toInt()) else Color(0xFF0A1F1D.toInt())

        UIManager.put("MenuItem.selectionBackground", selectionBg)
        UIManager.put("MenuItem.selectionForeground", selectionFg)
        UIManager.put("CheckBoxMenuItem.selectionBackground", selectionBg)
        UIManager.put("CheckBoxMenuItem.selectionForeground", selectionFg)

        popup.background = bg
        popup.border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(border),
            EmptyBorder(MENU_PADDING, 0, MENU_PADDING, 0),
        )
        items.forEach { item ->
            item.background = bg
            item.foreground = fg
            item.isOpaque = true
            // 默认菜单项又高又空；收成 8×16 的内边距更像现代菜单。
            item.border = EmptyBorder(MENU_ITEM_PADDING_Y, MENU_ITEM_PADDING_X, MENU_ITEM_PADDING_Y, MENU_ITEM_PADDING_X)
        }
    }

    fun removeIcon() {
        runCatching {
            icon?.let { SystemTray.getSystemTray().remove(it) }
            icon = null
        }
    }

    /** 程序画一枚信封小图标，不引入图片资源。 */
    private fun drawEnvelopeIcon(): BufferedImage {
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = Color(0x29, 0x62, 0xFF)
        g.fillRoundRect(1, 3, 14, 10, 4, 4)
        g.color = Color.WHITE
        g.drawLine(2, 5, 8, 9)
        g.drawLine(14, 5, 8, 9)
        g.dispose()
        return img
    }

    private companion object {
        const val MENU_FONT_SIZE = 12
        const val MENU_PADDING = 4
        const val MENU_ITEM_PADDING_X = 16
        const val MENU_ITEM_PADDING_Y = 8
    }
}

/**
 * 开机自启动：写当前用户的注册表 Run 键（HKCU\...\Run），只影响本用户、不需要管理员。
 * 只对打包后的 WinPing.exe 有意义 —— `jpackage.app-path` 就是启动器路径。
 */
private class AutoStart(private val log: (String) -> Unit) {

    private val exePath: String? = System.getProperty("jpackage.app-path")

    fun isEnabled(): Boolean = runCatching {
        ProcessBuilder("reg", "query", KEY, "/v", ENTRY_NAME).start().waitFor() == 0
    }.getOrDefault(false)

    fun setEnabled(enabled: Boolean) {
        val path = exePath
        if (path == null) {
            log("autostart: 开机自启只支持打包后的 WinPing.exe（jpackage.app-path 缺失）")
            return
        }
        runCatching {
            // /d 的值带引号落进 Run 键：路径含空格时才能原样启动。
            val cmd = if (enabled) {
                listOf("reg", "add", KEY, "/v", ENTRY_NAME, "/d", "\"$path\"", "/f")
            } else {
                listOf("reg", "delete", KEY, "/v", ENTRY_NAME, "/f")
            }
            val ok = ProcessBuilder(cmd).start().waitFor() == 0
            log(
                "autostart: " + when {
                    !ok -> "reg 命令失败"
                    enabled -> "已开启（$path）"
                    else -> "已关闭"
                },
            )
        }.onFailure { log("autostart: ${it.message}") }
    }

    private companion object {
        const val KEY = """HKCU\Software\Microsoft\Windows\CurrentVersion\Run"""
        const val ENTRY_NAME = "WinPing"
    }
}
