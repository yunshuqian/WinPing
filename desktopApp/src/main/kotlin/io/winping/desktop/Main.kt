package io.winping.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.winping.desktop.ipc.Ipc
import io.winping.desktop.ipc.IpcSnapshot
import io.winping.desktop.ui.App
import io.winping.desktop.ui.Strings
import io.winping.desktop.ui.UiState
import io.winping.desktop.ui.WinPingTheme
import kotlinx.coroutines.delay
import java.awt.Frame
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import kotlin.system.exitProcess

/** 桌面 UI 入口（UI-only）：收码在 Go 守护进程，本进程只展示状态、下发操作；daemon 不可达即退出。 */
fun main() {
    val first = Ipc.snapshot()
    if (first == null) {
        println("winping: 无法连接守护进程，本进程退出")
        exitProcess(1)
    }

    val autoStart = mutableStateOf(first.autoStart)
    val trayResident = mutableStateOf(first.trayResident)

    application {
        var state by remember { mutableStateOf(toUiState(first)) }
        var dead by remember { mutableStateOf(false) }

        // 2s 轮询兜底：验证码已由 daemon 直写剪贴板，UI 刷新延迟无碍。
        var snapshot by remember { mutableStateOf(first) }
        fun refresh() {
            val next = Ipc.snapshot()
            if (next == null) {
                dead = true
                return
            }
            snapshot = next
            state = toUiState(next)
            autoStart.value = next.autoStart
            trayResident.value = next.trayResident
        }

        LaunchedEffect(Unit) {
            while (!dead) {
                refresh()
                delay(REFRESH_INTERVAL_MS)
            }
        }

        if (dead) {
            LaunchedEffect(Unit) {
                delay(200)
                exitApplication()
            }
        }

        val windowState = rememberWindowState(width = WINDOW_WIDTH.dp, height = WINDOW_HEIGHT.dp)

        Window(
            onCloseRequest = {
                if (trayResident.value) {
                    // 常驻开：daemon 继续收码，只关 UI。
                    exitApplication()
                } else {
                    // 常驻关：连 daemon 一起退出。
                    Ipc.shutdown()
                    exitApplication()
                }
            },
            title = "WinPing",
            state = windowState,
        ) {
            // 最小化即收进托盘：只退出 UI 进程，守护进程与托盘图标继续常驻。
            DisposableEffect(Unit) {
                val listener = object : WindowAdapter() {
                    override fun windowStateChanged(e: WindowEvent) {
                        if (e.newState and Frame.ICONIFIED != 0) exitProcess(0)
                    }
                }
                window.addWindowStateListener(listener)
                onDispose { window.removeWindowStateListener(listener) }
            }

            WinPingTheme {
                App(
                    state = state,
                    autoStartEnabled = autoStart.value,
                    onToggleAutoStart = { enabled ->
                        Ipc.setAutoStart(enabled)
                        autoStart.value = enabled
                    },
                    trayResident = trayResident.value,
                    onToggleTrayResident = { enabled ->
                        Ipc.setTrayResident(enabled)
                        trayResident.value = enabled
                    },
                    onRefresh = { refresh() },
                    onRefreshKey = {
                        Ipc.refreshKey()?.let { refresh() }
                    },
                    onChangePort = { port ->
                        val err = Ipc.changePort(port)
                        if (err == null) refresh()
                        err
                    },
                    onChangeMaxConnections = { n ->
                        val err = Ipc.changeMaxConnections(n)
                        if (err == null) refresh()
                        err
                    },
                    onClearHistory = {
                        Ipc.clearHistory()
                        refresh()
                    },
                    onRecopy = { entry -> Ipc.recopy(entry.id) },
                )
            }
        }
    }
}

private fun toUiState(snap: IpcSnapshot): UiState = UiState(
    status = Strings.running(snap.listen, snap.uptimeSeconds),
    listen = snap.listen,
    port = snap.port,
    maxConnections = snap.maxConnections,
    pairingKey = snap.pairingKey,
    entries = snap.entries,
)

private const val REFRESH_INTERVAL_MS = 2_000L

private const val WINDOW_WIDTH = 520
private const val WINDOW_HEIGHT = 780
