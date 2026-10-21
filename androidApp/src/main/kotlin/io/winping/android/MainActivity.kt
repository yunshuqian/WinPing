package io.winping.android

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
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
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.winping.android.discovery.BeaconDiscovery
import io.winping.android.discovery.DiscoveryResult
import kotlinx.coroutines.launch
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 配置界面：申请权限、配置配对信息。 */
class MainActivity : ComponentActivity() {

    /** 状态一律读事实（服务发布 + 每次现查），不是「点过哪个按钮」（审查 R-19）。 */
    private val smsPermissionsGranted = mutableStateOf(false)
    private val notificationAccessGranted = mutableStateOf(false)
    private val serviceRunning = mutableStateOf(false)
    private val transportConnected = mutableStateOf(false)

    /** 队列里还没落地的条数。长期不归零 = 有消息卡住，是 R-13 在界面上的可见信号。 */
    private val pendingCount = mutableStateOf(0)

    /** 最近一次成功送达的时刻（epoch millis）；0 表示还没同步成功过。 */
    private val lastSyncedAt = mutableStateOf(0L)

    /** 后台卡片是否隐藏；只影响任务是否进最近任务，不影响同步服务（见 [applyRecentsVisibility]）。 */
    private val hideRecents = mutableStateOf(false)

    private val prefs by lazy { getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE) }

    /** 服务发布的状态变了就地刷新界面，否则停留在本界面时显示的是过期值。 */
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            SyncService.KEY_STATE ->
                serviceRunning.value =
                    prefs.getString(SyncService.KEY_STATE, null) == SyncService.STATE_RUNNING
            SyncService.KEY_TRANSPORT_OPEN ->
                transportConnected.value =
                    prefs.getBoolean(SyncService.KEY_TRANSPORT_OPEN, false)
            SyncService.KEY_PENDING ->
                pendingCount.value =
                    prefs.getInt(SyncService.KEY_PENDING, 0)
            SyncService.KEY_LAST_SYNCED ->
                lastSyncedAt.value =
                    prefs.getLong(SyncService.KEY_LAST_SYNCED, 0L)
        }
    }

    private val feedback = mutableStateOf<String?>(null)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.isEmpty()) return@registerForActivityResult
        smsPermissionsGranted.value = hasSmsPermissions()
        feedback.value = getString(
            if (grants.values.all { it }) {
                R.string.feedback_permissions_granted
            } else {
                R.string.feedback_permissions_denied
            },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 桌面图标拉起的新任务不带排除标志，直接改当前任务的标志，避免重建任务造成闪屏。
        hideRecents.value = prefs.getBoolean(KEY_HIDE_RECENTS, false)
        applyRecentsVisibility(hideRecents.value)

        setContent {
            // 必须跟随系统暗色，否则与 values-night 窗口背景对不上（审查 R-22）。
            MaterialTheme(
                colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
            ) {
                Surface {
                    ConfigScreen(
                        initialEndpoint = prefs
                            .getString(SyncService.KEY_ENDPOINT, SyncService.DEFAULT_ENDPOINT)
                            .orEmpty(),
                        initialPairingKey = prefs
                            .getString(SyncService.KEY_PAIRING_KEY, "")
                            .orEmpty(),
                        deviceId = SyncService.resolveDeviceId(prefs),
                        serviceRunning = serviceRunning.value,
                        transportConnected = transportConnected.value,
                        pendingCount = pendingCount.value,
                        lastSyncedAt = lastSyncedAt.value,
                        smsPermissionsGranted = smsPermissionsGranted.value,
                        notificationAccessGranted = notificationAccessGranted.value,
                        feedback = feedback.value,
                        hideRecents = hideRecents.value,
                        onSave = { endpoint, pairingKey ->
                            // `ws://` 是明文，只允许指向私有 / 回环地址，见 [cleartextTargetAllowed]。
                            if (!cleartextTargetAllowed(endpoint)) {
                                feedback.value = getString(R.string.feedback_endpoint_not_private)
                            } else {
                                prefs.edit()
                                    .putString(SyncService.KEY_ENDPOINT, endpoint)
                                    .putString(SyncService.KEY_PAIRING_KEY, pairingKey)
                                    .apply()
                                ContextCompat.startForegroundService(
                                    this,
                                    Intent(this, SyncService::class.java),
                                )
                                feedback.value = getString(R.string.feedback_starting)
                            }
                        },
                        onRequestPermissions = ::requestPermissions,
                        onOpenNotificationAccess = ::openNotificationAccess,
                        onStopService = {
                            stopService(Intent(this, SyncService::class.java))
                            feedback.value = getString(R.string.feedback_stopped)
                        },
                    )
                }
            }
        }
    }

    private fun requestPermissions() {
        val wanted = buildList {
            add(Manifest.permission.RECEIVE_SMS)
            add(Manifest.permission.READ_SMS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
                        onToggleHideRecents = { hidden ->
                            prefs.edit().putBoolean(KEY_HIDE_RECENTS, hidden).apply()
                            hideRecents.value = hidden
                            applyRecentsVisibility(hidden)
                        },
        if (wanted.isEmpty()) {
            // 已全授予就不弹系统框，但仍要给反馈，否则像按钮没反应。
            smsPermissionsGranted.value = hasSmsPermissions()
            feedback.value = getString(R.string.feedback_permissions_granted)
            return
        }
    /**
     * 直接改当前任务的排除标志（API 23+），不重建任务。
     * 重建会让窗口“出现→消失→再现”，是打开应用闪一下的根因。
     */
    private fun applyRecentsVisibility(hidden: Boolean) {
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        activityManager.appTasks.forEach { it.setExcludeFromRecents(hidden) }
    }

        permissionLauncher.launch(wanted.toTypedArray())
    }

    /** 通知使用权只能由用户在系统设置里开，这里只负责把他送到那个页面。 */
    private fun openNotificationAccess() {
        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    override fun onResume() {
        super.onResume()
        // 回到界面先重算一次，再挂监听让停留期间的变化实时跟上。
        notificationAccessGranted.value = hasNotificationAccess()
        smsPermissionsGranted.value = hasSmsPermissions()
        serviceRunning.value =
            prefs.getString(SyncService.KEY_STATE, null) == SyncService.STATE_RUNNING
        transportConnected.value = prefs.getBoolean(SyncService.KEY_TRANSPORT_OPEN, false)
        pendingCount.value = prefs.getInt(SyncService.KEY_PENDING, 0)
        lastSyncedAt.value = prefs.getLong(SyncService.KEY_LAST_SYNCED, 0L)
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
    }

    override fun onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        super.onPause()
    }

    /**
     * 自检通知使用权：该通道失效取码会静默停止。只能查「有没有授权」，
     * 查不到「短信应用通知被关」这类运行时才暴露的情形（问题 4）。
     */
    private fun hasNotificationAccess(): Boolean = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    private fun hasSmsPermissions(): Boolean = ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) ==
        PackageManager.PERMISSION_GRANTED

    /**
     * 明文目标校验：`ws://` 只允许指向私有 / 回环地址。
     * `network-security-config` 不支持 CIDR，只能在代码里把关；`wss://` 不受限。
     */
    private fun cleartextTargetAllowed(endpoint: String): Boolean {
        if (endpoint.startsWith("wss://")) return true
        if (!endpoint.startsWith("ws://")) return true

        val host = runCatching { URI(endpoint).host }.getOrNull() ?: return false
        if (host.equals("localhost", ignoreCase = true)) return true
        if (host.equals("::1")) return true
        if (host.endsWith(".local", ignoreCase = true)) return true

        // RFC 1918 私有网段 + 回环。局域网直连是唯一被支持的 ws:// 用法。
        val octets = host.split('.')
        if (octets.size != 4) return false
        val nums = octets.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        val (a, b) = nums
        return a == 127 ||
            a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConfigScreen(
    initialEndpoint: String,
    initialPairingKey: String,
    deviceId: String,
    serviceRunning: Boolean,
    transportConnected: Boolean,
    pendingCount: Int,
    lastSyncedAt: Long,
    smsPermissionsGranted: Boolean,
    notificationAccessGranted: Boolean,
    feedback: String?,
    onSave: (endpoint: String, pairingKey: String) -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onStopService: () -> Unit,
) {
    var endpoint by rememberSaveable { mutableStateOf(initialEndpoint) }
    var pairingKey by rememberSaveable { mutableStateOf(initialPairingKey) }
    var keyVisible by rememberSaveable { mutableStateOf(false) }

    val canSave = endpoint.isNotBlank() && pairingKey.isNotBlank()

    val scope = rememberCoroutineScope()
    var discovering by remember { mutableStateOf(false) }
    var discoverFeedback by remember { mutableStateOf<String?>(null) }
    var keyMismatch by remember { mutableStateOf(false) }
    // 协程里回填文案时不能调 @Composable 的 stringResource，先在这里取好。
    val discoveredText = stringResource(R.string.feedback_discovered)
    val discoverNoneText = stringResource(R.string.feedback_discover_none)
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

    companion object {
        /** 界面开关的落盘键；任务标志每次启动时按它重新对齐。 */
        private const val KEY_HIDE_RECENTS = "hideRecents"
    }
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
    hideRecents: Boolean,
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
    onToggleHideRecents: (Boolean) -> Unit,
            OutlinedTextField(
                value = endpoint,
                onValueChange = { endpoint = it },
                label = { Text(stringResource(R.string.title_endpoint)) },
                leadingIcon = { Icon(Icons.Outlined.Lan, contentDescription = null) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            // 自动发现：按需监听桌面端 UDP 信标，只接受能用当前密钥握手的桌面端（审查 R-10）。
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

            // 四态一览：服务 / 传输 / 短信权限 / 通知使用权（审查 R-19）。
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

            // 被对端永久拒绝的消息会长期留在这，是「收得到短信、验证码不同步」的唯一线索（审查 R-13）。
            if (pendingCount > 0) {
                Text(
                    text = stringResource(R.string.status_pending, pendingCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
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
            // 后台卡片开关：只影响最近任务列表的可见性，不影响同步服务本身。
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
