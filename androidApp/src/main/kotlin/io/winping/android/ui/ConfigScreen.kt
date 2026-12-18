package io.winping.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.winping.android.R
import io.winping.android.discovery.BeaconDiscovery
import io.winping.android.discovery.DiscoveryResult
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 配置界面：配对信息、自动发现、权限与状态一览；状态与回调由 Activity 提供。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConfigScreen(
    initialEndpoint: String,
    initialPairingKey: String,
    deviceId: String,
    serviceRunning: Boolean,
    transportConnected: Boolean,
    pendingCount: Int,
    failedCount: Int,
    failureReason: String,
    lastSyncedAt: Long,
    smsPermissionsGranted: Boolean,
    notificationAccessGranted: Boolean,
    hideRecents: Boolean,
    feedback: String?,
    onSave: (endpoint: String, pairingKey: String) -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onStopService: () -> Unit,
    onRetryFailed: () -> Unit,
    onDiscardFailed: () -> Unit,
    onToggleHideRecents: (Boolean) -> Unit,
) {
    var endpoint by rememberSaveable { mutableStateOf(initialEndpoint) }
    var pairingKey by rememberSaveable { mutableStateOf(initialPairingKey) }
    var keyVisible by rememberSaveable { mutableStateOf(false) }

    val canSave = endpoint.isNotBlank() && pairingKey.isNotBlank()

    val scope = rememberCoroutineScope()
    var discovering by remember { mutableStateOf(false) }
    var discoverFeedback by remember { mutableStateOf<String?>(null) }
    var keyMismatch by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.title_discard_failed)) },
            text = { Text(stringResource(R.string.desc_discard_failed)) },
            confirmButton = {
                TextButton(onClick = {
                    onDiscardFailed()
                    confirmDiscard = false
                }) { Text(stringResource(R.string.action_discard_failed)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
    // 协程里回填文案时不能调 @Composable 的 stringResource，先在这里取好。
    val discoveredText = stringResource(R.string.feedback_discovered)
    val discoverNoneText = stringResource(R.string.feedback_discover_none)
    val discoverUnreachableText = stringResource(R.string.feedback_discover_unreachable)
    val keyMismatchText = stringResource(R.string.feedback_key_mismatch)

    if (keyMismatch) {
        AlertDialog(
            onDismissRequest = { keyMismatch = false },
            text = { Text(keyMismatchText) },
            confirmButton = {
                TextButton(onClick = { keyMismatch = false }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                navigationIcon = {
                    Icon(
                        imageVector = Icons.Outlined.Sms,
                        contentDescription = null,
                        modifier = Modifier.padding(start = 12.dp),
                    )
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            OutlinedTextField(
                value = endpoint,
                onValueChange = { endpoint = it },
                label = { Text(stringResource(R.string.title_endpoint)) },
                leadingIcon = { Icon(Icons.Outlined.Lan, contentDescription = null) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedButton(
                onClick = {
                    discovering = true
                    discoverFeedback = null
                    scope.launch {
                        when (val result = BeaconDiscovery().discoverMatching(pairingKey.trim(), deviceId)) {
                            is DiscoveryResult.Found -> {
                                endpoint = result.endpoint
                                discoverFeedback = discoveredText
                            }

                            DiscoveryResult.NoDesktop -> discoverFeedback = discoverNoneText
                            DiscoveryResult.Unreachable -> discoverFeedback = discoverUnreachableText
                            DiscoveryResult.KeyMismatch -> keyMismatch = true
                        }
                        discovering = false
                    }
                },
                enabled = !discovering && pairingKey.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.Search, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(
                        if (discovering) R.string.action_discovering else R.string.action_discover,
                    ),
                )
            }

            discoverFeedback?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }

            OutlinedTextField(
                value = pairingKey,
                onValueChange = { pairingKey = it },
                label = { Text(stringResource(R.string.title_pairing_key)) },
                leadingIcon = { Icon(Icons.Outlined.Key, contentDescription = null) },
                trailingIcon = {
                    IconButton(onClick = { keyVisible = !keyVisible }) {
                        Icon(
                            imageVector = if (keyVisible) {
                                Icons.Outlined.Visibility
                            } else {
                                Icons.Outlined.VisibilityOff
                            },
                            contentDescription = stringResource(
                                if (keyVisible) R.string.action_hide_key else R.string.action_show_key,
                            ),
                        )
                    }
                },
                visualTransformation = if (keyVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = { onSave(endpoint.trim(), pairingKey.trim()) },
                enabled = canSave,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_save_and_start))
            }

            OutlinedButton(
                onClick = onStopService,
                enabled = serviceRunning,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.Stop, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_stop_sync))
            }

            OutlinedButton(
                onClick = onRequestPermissions,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.AdminPanelSettings, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_request_permissions))
            }

            OutlinedButton(
                onClick = onOpenNotificationAccess,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.Notifications, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_notification_access))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (hideRecents) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    contentDescription = null,
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.title_hide_recents),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = stringResource(
                            if (hideRecents) R.string.desc_hide_recents_on else R.string.desc_hide_recents_off,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                Switch(checked = hideRecents, onCheckedChange = onToggleHideRecents)
            }

            StatusRow(
                ok = serviceRunning,
                okText = stringResource(R.string.status_service_running),
                badText = stringResource(R.string.status_service_stopped),
            )
            StatusRow(
                ok = transportConnected,
                okText = stringResource(R.string.status_transport_ok),
                badText = stringResource(R.string.status_transport_missing),
            )
            StatusRow(
                ok = smsPermissionsGranted,
                okText = stringResource(R.string.status_sms_permission_ok),
                badText = stringResource(R.string.status_sms_permission_missing),
            )
            StatusRow(
                ok = notificationAccessGranted,
                okText = stringResource(R.string.status_notification_access_ok),
                badText = stringResource(R.string.status_notification_access_missing),
            )

            if (pendingCount > 0) {
                Text(
                    text = stringResource(R.string.status_pending, pendingCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }

            if (failedCount > 0) {
                Text(
                    text = stringResource(R.string.status_failed, failedCount, failureReason),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onRetryFailed) { Text(stringResource(R.string.action_retry_failed)) }
                    OutlinedButton(onClick = { confirmDiscard = true }) { Text(stringResource(R.string.action_discard_failed)) }
                }
            }

            if (lastSyncedAt > 0) {
                val syncedLabel = remember(lastSyncedAt) {
                    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(lastSyncedAt))
                }
                Text(
                    text = stringResource(R.string.status_last_synced, syncedLabel),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }

            feedback?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }
    }
}

/** 一行「图标 + 文案」状态提示，四个状态共用排版。 */
@Composable
private fun StatusRow(ok: Boolean, okText: String, badText: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = if (ok) Icons.Outlined.CheckCircle else Icons.Outlined.Warning,
            contentDescription = null,
            tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.width(8.dp))
        Text(text = if (ok) okText else badText, style = MaterialTheme.typography.bodyMedium)
    }
}
