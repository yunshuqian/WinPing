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
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MailOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import io.winping.core.Envelope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 桌面端状态窗口的 UI 状态；窗口基本只读，配置走命令行/环境变量，唯一运行时可变项是配对密钥（[onRefreshKey]）。
 * UI 约定见 ARCHITECTURE.md §9：Material 3 组件拼装、图标取 Material Icons、文案统一走 [Strings]。
 */
data class UiState(
    val status: String,
    val listen: String,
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
    onRecopy: (Envelope) -> Unit,
) {
    val timeFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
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
                    ConfigRow(Icons.Outlined.Settings, Strings.LABEL_LISTEN, state.listen)
                    HorizontalDivider()
                    // 刷新密钥与密钥同一行：密钥占满左侧，按钮贴右，少占一行高度。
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
                            AppText(
                                Strings.LABEL_AUTO_START,
                                style = MaterialTheme.typography.labelMedium,
                            )
                            AppText(
                                Strings.LABEL_AUTO_START_HINT,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline,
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
                            AppText(
                                Strings.LABEL_TRAY_RESIDENT_HINT,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline,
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
                OutlinedButton(onClick = onRefresh) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    AppText(Strings.ACTION_REFRESH)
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
                AppText(
                    Strings.TIP_CLICK_TO_COPY,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.outline,
                )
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
                            // 点条目 = 把这条重新写回剪贴板：剪贴板被别处覆盖后的兜底。
                            modifier = Modifier.clickable { onRecopy(entry) },
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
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
