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
import androidx.compose.material3.Text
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
import io.winping.desktop.ui.Strings
import kotlinx.coroutines.delay
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * WinPing 桌面端入口。
 *
 * 它是无状态落地端（ADR-001）：收信封 → 写剪贴板 + 历史 → 回 ACK，
 * 不做验证码提取、不判重、不排序 —— 那些都在手机端完成。
 *
 * 启动即显示状态窗口；窗口只是观察者，配置仍走命令行/环境变量。
 *
 * 启动前置：先取单实例锁，再等监听就绪。任一失败都用窗口明确告知并退出，
 * 避免出现「窗口开着却永远不监听」的假象（见进度 10-20 A.1/A.2）。
 */
fun main(args: Array<String>) {
    val options = parseArgs(args)

    // 密钥优先级：命令行 > 环境变量 > 已落盘（没有就首次生成）。
    // 显式给的也会落盘，避免「-key 调试完、改双击就配不上手机」（进度 10-20 §九#6）；
    // 最后一档是为了「双击 exe 就能用」—— 没有它，缺参数时会静默退出、界面都看不到。
    val pairingKey = Config.resolvePairingKey(options[OPT_KEY] ?: System.getenv(ENV_KEY))

    val cfg = Config(
        listenHost = options[OPT_HOST] ?: Config.DEFAULT_HOST,
        listenPort = options.int(OPT_PORT, ProtocolDefaults.PORT),
        path = options[OPT_PATH] ?: ProtocolDefaults.PATH,
        pairingKey = pairingKey,
        // 统一用协议值（CODE / MESSAGE），命令行大小写不敏感，
        // 避免"CLI 一套词、协议一套词"两份字面量。
        clipboardMode = resolveClipboardMode(options[OPT_CLIPBOARD]),
        historyPath = options[OPT_HISTORY] ?: Config.defaultHistoryPath(),
        historyLimit = options.int(OPT_HISTORY_LIMIT, HistorySink.DEFAULT_LIMIT),
        enableBeacon = options[OPT_BEACON]?.toBoolean() ?: true,
        beaconPort = options.int(OPT_BEACON_PORT, ProtocolDefaults.BEACON_PORT),
    )

    // 单实例保护：拿不到锁说明已有实例在运行，直接退出（否则会出现
    // 「两个窗口、只有一个在监听」的假象 —— 进度 10-20 A.1/A.2）。
    val lockResult = acquireLock()
    if (lockResult is LockResult.Duplicate) {
        println("winping: 检测到已有实例在运行，本次启动退出")
        showNotice(Strings.NOTICE_ALREADY_RUNNING_TITLE, Strings.NOTICE_ALREADY_RUNNING_BODY)
        return
    }
    val instanceLock = (lockResult as? LockResult.Held)?.lock

    // 绑定失败不再直接退出：弹窗让用户输入一个可用的新端口，用它重启（进度 10-20 §六.A.1 的后续改进）。
    // 单实例锁全程持有，直到真正退出才释放。
    //
    // 重试循环放在 Compose 之外：application{} 的事件循环在「窗口数为 0」时就会结束
    //（Compose 1.7），启动/换端口的空窗期会误触发退出，所以循环必须由 main 自己驱动；
    // 弹窗轮次用 application(exitProcessOnExit = false)，关窗只结束那一轮循环、不杀进程。
    var activeCfg = cfg
    var daemon: DesktopApp? = null
    while (daemon == null) {
        val candidate = DesktopApp(activeCfg) { message -> println("winping: $message") }
        when (val outcome = candidate.start()) {
            is StartOutcome.Ready -> daemon = candidate
            is StartOutcome.BindFailed -> {
                candidate.stop()
                val newPort = promptNewPort(listenAddress(activeCfg), outcome.reason)
                if (newPort == null) {
                    // 用户选择退出（「不用了，退出」或直接关窗）
                    instanceLock?.release()
                    return
                }
                activeCfg = activeCfg.copy(listenPort = newPort)
            }
        }
    }
    val startedDaemon = daemon

    application {
        var state by remember { mutableStateOf(startedDaemon.snapshot()) }

        // 定时刷新状态与历史；UI 是观察者，不驱动业务。
        LaunchedEffect(Unit) {
            while (true) {
                state = startedDaemon.snapshot()
                delay(REFRESH_INTERVAL_MS)
            }
        }

        Window(
            onCloseRequest = {
                startedDaemon.stop()
                exitApplication()
            },
            title = "WinPing",
            state = rememberWindowState(width = WINDOW_WIDTH.dp, height = WINDOW_HEIGHT.dp),
        ) {
            MaterialTheme {
                App(
                    state = state,
                    onRefresh = { state = startedDaemon.snapshot() },
                    onRefreshKey = {
                        startedDaemon.refreshPairingKey()
                        state = startedDaemon.snapshot()
                    },
                )
            }
        }
    }

    instanceLock?.release()
}

/**
 * 端口被占用时的交互式处理：让用户输入新端口，校验有效且未被占用后才返回。
 *
 * 返回 null 表示用户放弃（「不用了，退出」或直接关窗），上层据此退出进程。
 *
 * 每次弹窗是一轮独立的 `application(exitProcessOnExit = false)`：关窗只结束本轮
 * 事件循环、把控制权还给 [main] 的重试循环，**不终止进程**。默认的
 * `exitProcessOnExit = true` 会在窗口全关时 `exitProcess(0)` —— 那正是第一版
 * 「点重启就闪退」的根因；而 Swing 对话框在 skiko 环境下内容区黑屏，也不可用。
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
            MaterialTheme {
                var text by remember { mutableStateOf("") }
                var error by remember { mutableStateOf<String?>(null) }

                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        Strings.portOccupied(failedAddress, reason),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = text,
                        onValueChange = {
                            text = it
                            error = null
                        },
                        label = { Text(Strings.PORT_DIALOG_LABEL) },
                        isError = error != null,
                        supportingText = { error?.let { Text(it) } },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        TextButton(onClick = ::exitApplication) { Text(Strings.PORT_DIALOG_ACTION_EXIT) }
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
                        }) { Text(Strings.PORT_DIALOG_ACTION_USE) }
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
 * 取单实例锁。锁文件不可用时**不挡启动**（fail-open）—— 端口绑定本身仍是第二道防线，
 * 不能因为一个文件问题就把用户关在门外（进度 10-20 提到沙箱可能拦 `~/.winping` 写入）。
 */
private fun acquireLock(): LockResult = try {
    InstanceLock.acquire(Config.defaultLockPath())
        ?.let { LockResult.Held(it) }
        ?: LockResult.Duplicate
} catch (e: Exception) {
    println("winping: 单实例锁不可用（${e.message}），继续启动（无单实例保护）")
    LockResult.Unavailable
}

/**
 * 用界面告知用户启动失败/重复启动。
 *
 * jpackage 的 Windows 启动器是无控制台的 GUI 程序，stderr 无处显示，
 * 所以「为什么没起来」必须走窗口（进度 10-19「双击即用」踩过同一个坑）。
 */
private fun showNotice(title: String, body: String) {
    application {
        DialogWindow(
            onCloseRequest = ::exitApplication,
            title = title,
            state = rememberDialogState(size = DpSize(420.dp, 260.dp)),
            resizable = false,
        ) {
            MaterialTheme {
                Column(
                    modifier = Modifier.padding(24.dp).width(360.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Text(body, style = MaterialTheme.typography.bodyMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = ::exitApplication) { Text(Strings.ACTION_OK) }
                    }
                }
            }
        }
    }
}

private fun listenAddress(cfg: Config): String = "${cfg.listenHost}:${cfg.listenPort}${cfg.path}"

private fun resolveClipboardMode(raw: String?): String =
    when (raw?.uppercase()) {
        null, "", ClipboardSink.MODE_CODE -> ClipboardSink.MODE_CODE
        ClipboardSink.MODE_MESSAGE -> ClipboardSink.MODE_MESSAGE
        else -> throw IllegalArgumentException(
            "unsupported clipboard mode: $raw (want ${ClipboardSink.MODE_CODE} or ${ClipboardSink.MODE_MESSAGE})"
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

private fun Map<String, String>.int(name: String, default: Int): Int =
    this[name]?.toIntOrNull() ?: default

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
private const val WINDOW_HEIGHT = 680
