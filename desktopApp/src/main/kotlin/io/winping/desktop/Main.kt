package io.winping.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.winping.core.ProtocolDefaults
import io.winping.desktop.sink.ClipboardSink
import io.winping.desktop.sink.HistorySink
import io.winping.desktop.ui.App
import io.winping.desktop.ui.Strings
import kotlinx.coroutines.delay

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

    // 密钥优先级：命令行 > 环境变量 > 首次运行自动生成的持久化密钥。
    // 最后一档是为了「双击 exe 就能用」—— 没有它，缺参数时会静默退出、界面都看不到。
    val pairingKey = options[OPT_KEY] ?: System.getenv(ENV_KEY) ?: Config.loadOrCreatePairingKey()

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

    val daemon = DesktopApp(cfg) { message -> println("winping: $message") }

    // 绑定失败要明确失败并退出，不能开个窗口假装在跑（进度 10-20 A.1）。
    val startup = daemon.start()
    if (startup is StartOutcome.BindFailed) {
        instanceLock?.release()
        println("winping: 监听 ${listenAddress(cfg)} 失败：${startup.reason}")
        showNotice(
            Strings.NOTICE_BIND_FAILED_TITLE,
            Strings.bindFailed(listenAddress(cfg), startup.reason),
        )
        return
    }

    application {
        var state by remember { mutableStateOf(daemon.snapshot()) }

        // 定时刷新状态与历史；UI 是观察者，不驱动业务。
        LaunchedEffect(Unit) {
            while (true) {
                state = daemon.snapshot()
                delay(REFRESH_INTERVAL_MS)
            }
        }

        Window(
            onCloseRequest = {
                daemon.stop()
                exitApplication()
            },
            title = "WinPing",
            state = rememberWindowState(width = WINDOW_WIDTH.dp, height = WINDOW_HEIGHT.dp),
        ) {
            MaterialTheme {
                App(
                    state = state,
                    onRefresh = { state = daemon.snapshot() },
                )
            }
        }
    }

    instanceLock?.release()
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
