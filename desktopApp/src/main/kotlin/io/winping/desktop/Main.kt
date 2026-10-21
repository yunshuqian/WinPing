package io.winping.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.winping.core.ProtocolDefaults
import io.winping.desktop.sink.ClipboardSink
import io.winping.desktop.sink.HistorySink
import io.winping.desktop.ui.App
import io.winping.desktop.ui.Strings
import io.winping.desktop.ui.WinPingTheme
import kotlinx.coroutines.delay
import java.awt.SystemTray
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
        // 端口优先级：命令行 > 上次界面保存 > 协议默认。
        listenPort = options[OPT_PORT]?.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: Config.loadPort()
            ?: ProtocolDefaults.PORT,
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
                // 启动期换的端口同样落盘，下次双击启动不再撞同一个占用端口。
                Config.savePort(newPort)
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
                        onChangePort = { port ->
                            val outcome = startedDaemon.changePort(port)
                            state = startedDaemon.snapshot()
                            (outcome as? StartOutcome.BindFailed)?.let { Strings.portChangeFailed(it.reason) }
                        },
                        onClearHistory = {
                            startedDaemon.clearHistory()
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
