package io.winping.desktop.ui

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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import io.winping.core.Envelope

/**
 * 桌面端状态窗口。
 *
 * UI 约定见 ARCHITECTURE.md §9：全部用 Material 3 组件拼装，不写自定义样式、
 * 不套 WebView，图标一律取自 Material Icons，禁止用 emoji 充当图标。
 * 文案统一走 [Strings]，不在 Composable 里散落字面量。
 *
 * 窗口基本只读：配置仍走命令行/环境变量。唯一的运行时可变项是配对密钥 ——
 * 「刷新密钥」换掉后立即落盘并对新连接生效，不点则保持不变（见 [onRefreshKey]）。
 */
data class UiState(
    val status: String,
    val listen: String,
    val pairingKey: String,
    val entries: List<Envelope> = emptyList(),
)

@Composable
fun App(state: UiState, onRefresh: () -> Unit, onRefreshKey: () -> Unit) {
    Scaffold { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(16.dp)
                .fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Email, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(Strings.APP_TITLE, style = MaterialTheme.typography.titleMedium)
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(8.dp))
                Text(state.status, style = MaterialTheme.typography.bodyMedium)
            }

            Card(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ConfigRow(Icons.Outlined.Settings, Strings.LABEL_LISTEN, state.listen)
                    HorizontalDivider()
                    ConfigRow(Icons.Outlined.Lock, Strings.LABEL_PAIRING_KEY, state.pairingKey)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        OutlinedButton(onClick = onRefreshKey) {
                            Icon(Icons.Outlined.Refresh, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(Strings.ACTION_REFRESH_KEY)
                        }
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
                    Text(Strings.SECTION_RECENT, style = MaterialTheme.typography.titleSmall)
                }
                OutlinedButton(onClick = onRefresh) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(Strings.ACTION_REFRESH)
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
                    Text(
                        Strings.EMPTY_HISTORY,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(state.entries, key = { it.id }) { entry ->
                        ListItem(
                            headlineContent = {
                                Text(Strings.historyItem(entry.seq, entry.from))
                            },
                            supportingContent = {
                                Text(entry.code?.takeIf { it.isNotBlank() } ?: entry.body)
                            },
                            leadingContent = {
                                Icon(Icons.Outlined.Email, contentDescription = null)
                            },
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
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
    Text(
        value.ifBlank { Strings.BLANK },
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(start = 32.dp),
    )
}
