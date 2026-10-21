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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberDialogState
import io.winping.desktop.ui.AppText
import io.winping.desktop.ui.Strings
import io.winping.desktop.ui.WinPingTheme
import java.net.InetSocketAddress
import java.net.ServerSocket

/** 单实例锁与端口占用弹窗：启动前置失败一律用窗口告知，不静默退出。 */

/** 单实例获取结果：持有 / 已有实例 / 锁不可用。 */
internal sealed interface LockResult {
    data class Held(val lock: InstanceLock) : LockResult
    data object Duplicate : LockResult
    data object Unavailable : LockResult
}

/**
 * 取单实例锁。锁文件不可用时**不挡启动**（fail-open）：端口绑定是第二道防线，
 * 沙箱可能拦 `~/.winping` 写入，不能因一个文件问题把用户关在门外。
 */
internal fun acquireLock(): LockResult = try {
    InstanceLock.acquire(Config.defaultLockPath())
        ?.let { LockResult.Held(it) }
        ?: LockResult.Duplicate
} catch (e: Exception) {
    println("winping: 单实例锁不可用（${e.message}），继续启动（无单实例保护）")
    LockResult.Unavailable
}

/** 用界面告知用户启动失败/重复启动：jpackage 的 Windows 启动器无控制台，stderr 无处显示。 */
internal fun showNotice(title: String, body: String) {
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

/**
 * 端口被占用时的交互式处理：让用户输入新端口，校验有效且未被占用后才返回；null 表示用户放弃。
 * 每次弹窗是一轮独立的 `application(exitProcessOnExit = false)` —— 默认值 true 会在窗口全关时
 * `exitProcess(0)`，那正是「点重启就闪退」的根因（Swing 对话框在 skiko 下黑屏，也不可用）。
 */
internal fun promptNewPort(failedAddress: String, reason: String): Int? {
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
