package io.winping.desktop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MailOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import io.winping.core.Envelope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 桌面端状态窗口的 UI 状态；配置大多走命令行/环境变量，运行时可改的仅配对密钥、监听端口与最大连接数。
 * UI 约定见 进度/规范与验收标准.md §4：Material 3 组件、Material Icons、文案统一走 [Strings]。
 */
data class UiState(
    val status: String,
    val listen: String,
    val port: Int,
    val maxConnections: Int,
    val pairingKey: String,
    val entries: List<Envelope> = emptyList(),
)

@Composable
fun App(
    state: UiState,
    autoStartEnabled: Boolean,
    onToggleAutoStart: (Boolean) -> Unit,
    trayResident: Boolean,
    onToggleTrayResident: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onRefreshKey: () -> Unit,
    onChangePort: (Int) -> String?,
    onChangeMaxConnections: (Int) -> String?,
    onClearHistory: () -> Unit,
    onRecopy: (Envelope) -> Unit,
) {
    val timeFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    var showPortDialog by remember { mutableStateOf(false) }
    var showMaxConnDialog by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    Scaffold { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(16.dp)
                .fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Email, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                AppText(Strings.APP_TITLE, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                ThemeModeSelector()
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(8.dp))
                AppText(state.status, style = MaterialTheme.typography.bodyMedium)
            }

            Card(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            ConfigRow(Icons.Outlined.Settings, Strings.LABEL_LISTEN, state.listen)
                        }
                        OutlinedButton(onClick = { showPortDialog = true }) {
                            Icon(Icons.Outlined.Edit, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            AppText(Strings.ACTION_CHANGE_PORT)
                        }
                    }
                    HorizontalDivider()
                    // 密钥行右侧放刷新按钮，省一行高度。
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            ConfigRow(Icons.Outlined.Lock, Strings.LABEL_PAIRING_KEY, state.pairingKey)
                        }
                        OutlinedButton(onClick = onRefreshKey) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            AppText(Strings.ACTION_REFRESH_KEY)
                        }
                    }
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            ConfigRow(
                                Icons.Outlined.Settings,
                                Strings.LABEL_MAX_CONNECTIONS,
                                state.maxConnections.toString(),
                            )
                        }
                        OutlinedButton(onClick = { showMaxConnDialog = true }) {
                            Icon(Icons.Outlined.Edit, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            AppText(Strings.ACTION_CHANGE_MAX_CONNECTIONS)
                        }
                    }
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            AppText(
                                Strings.LABEL_AUTO_START,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        Switch(checked = autoStartEnabled, onCheckedChange = onToggleAutoStart)
                    }
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            AppText(
                                Strings.LABEL_TRAY_RESIDENT,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        Switch(checked = trayResident, onCheckedChange = onToggleTrayResident)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Outlined.List, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    AppText(Strings.SECTION_RECENT, style = MaterialTheme.typography.titleSmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.entries.isNotEmpty()) {
                        OutlinedButton(onClick = { showClearDialog = true }) {
                            Icon(Icons.Outlined.Delete, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            AppText(Strings.ACTION_CLEAR_HISTORY)
                        }
                    }
                    OutlinedButton(onClick = onRefresh) {
                        Icon(Icons.Outlined.Refresh, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        AppText(Strings.ACTION_REFRESH)
                    }
                }
            }

            if (state.entries.isEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Outlined.MailOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.outline,
                    )
                    Spacer(Modifier.width(8.dp))
                    AppText(
                        Strings.EMPTY_HISTORY,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            } else {
                val listState = rememberLazyListState()
                // 新条目插在索引 0，LazyColumn 会按 key 锚住原来的首项，导致新短信停在视口外。
                LaunchedEffect(state.entries.firstOrNull()?.id) {
                    if (state.entries.isNotEmpty()) listState.scrollToItem(0)
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(state.entries, key = { it.id }) { entry ->
                        ListItem(
                            headlineContent = {
                                AppText(Strings.historyItem(entry.seq, entry.from))
                            },
                            supportingContent = {
                                AppText(
                                    "${timeFormat.format(Date(entry.sentAt))}  " +
                                        (entry.code?.takeIf { it.isNotBlank() } ?: entry.body),
                                )
                            },
                            leadingContent = {
                                Icon(Icons.Outlined.Email, contentDescription = null)
                            },
                            // 点条目重新写回剪贴板，应对剪贴板被别处覆盖。
                            modifier = Modifier.clickable { onRecopy(entry) },
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }

    if (showPortDialog) {
        var portText by remember { mutableStateOf(state.port.toString()) }
        var portError by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showPortDialog = false },
            title = { AppText(Strings.PORT_EDIT_TITLE) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppText(
                        Strings.PORT_EDIT_HINT,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.outline,
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = {
                            portText = it
                            portError = null
                        },
                        label = { AppText(Strings.PORT_EDIT_LABEL) },
                        isError = portError != null,
                        supportingText = { portError?.let { AppText(it) } },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val port = portText.trim().toIntOrNull()
                    if (port == null || port !in 1..65535) {
                        portError = Strings.portInvalid(portText)
                        return@TextButton
                    }
                    // 返回 null 表示换端口成功；非空为失败原因，留对话框让用户重填。
                    portError = onChangePort(port)
                    if (portError == null) showPortDialog = false
                }) { AppText(Strings.ACTION_APPLY) }
            },
            dismissButton = {
                TextButton(onClick = { showPortDialog = false }) { AppText(Strings.ACTION_CANCEL) }
            },
        )
    }

    if (showMaxConnDialog) {
        var maxConnText by remember { mutableStateOf(state.maxConnections.toString()) }
        var maxConnError by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showMaxConnDialog = false },
            title = { AppText(Strings.MAX_CONN_EDIT_TITLE) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppText(
                        Strings.MAX_CONN_EDIT_HINT,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.outline,
                    )
                    OutlinedTextField(
                        value = maxConnText,
                        onValueChange = {
                            maxConnText = it
                            maxConnError = null
                        },
                        label = { AppText(Strings.MAX_CONN_EDIT_LABEL) },
                        isError = maxConnError != null,
                        supportingText = { maxConnError?.let { AppText(it) } },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = maxConnText.trim().toIntOrNull()
                    if (n == null || n < 1) {
                        maxConnError = Strings.maxConnInvalid(maxConnText)
                        return@TextButton
                    }
                    // 返回 null 表示修改成功；非空为失败原因，留对话框让用户重填。
                    maxConnError = onChangeMaxConnections(n)
                    if (maxConnError == null) showMaxConnDialog = false
                }) { AppText(Strings.ACTION_APPLY) }
            },
            dismissButton = {
                TextButton(onClick = { showMaxConnDialog = false }) { AppText(Strings.ACTION_CANCEL) }
            },
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { AppText(Strings.CLEAR_HISTORY_TITLE) },
            text = { AppText(Strings.CLEAR_HISTORY_BODY) },
            confirmButton = {
                TextButton(onClick = {
                    onClearHistory()
                    showClearDialog = false
                }) { AppText(Strings.ACTION_CLEAR) }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { AppText(Strings.ACTION_CANCEL) }
            },
        )
    }
}

@Composable
private fun ConfigRow(icon: ImageVector, label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        AppText(label, style = MaterialTheme.typography.labelMedium)
    }
    AppText(
        value.ifBlank { Strings.BLANK },
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(start = 32.dp),
    )
}
