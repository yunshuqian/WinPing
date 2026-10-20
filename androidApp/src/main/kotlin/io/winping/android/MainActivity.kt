package io.winping.android

import android.Manifest
import android.content.Context
import android.content.Intent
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
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Warning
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
import androidx.compose.material3.Text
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
import kotlinx.coroutines.launch
import java.net.URI

/**
 * 只做两件事：申请权限、配置配对信息。
 *
 * UI 约定见 ARCHITECTURE.md §8：
 *  - 全部用 Material 3 组件拼装，不写自定义 CSS / 不套 WebView；
 *  - 图标一律取自 `Icons.Outlined.*`（Material Icons 里不出现其它图标族）。
 */
class MainActivity : ComponentActivity() {

    /**
     * 界面显示的都是**事实**，不是「点过哪个按钮」：
     * 服务状态与传输连通性读自 [SyncService] 发布的 SharedPreferences，
     * 权限与通知使用权每次都现查（见审查 R-19）。
     */
    private val smsPermissionsGranted = mutableStateOf(false)
    private val notificationAccessGranted = mutableStateOf(false)
    private val serviceRunning = mutableStateOf(false)
    private val transportConnected = mutableStateOf(false)

    /** 队列里还没落地的条数。长期不归零 = 有消息卡住，是 R-13 在界面上的可见信号。 */
    private val pendingCount = mutableStateOf(0)

    /** 配置校验 / 权限申请的一次性反馈文案；null 表示没有要说的。 */
    private val feedback = mutableStateOf<String?>(null)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        // 以前这里是空 lambda：申请结果既不落地也不展示，界面只有一句「已启动」的假信号。
        if (grants.isEmpty()) return@registerForActivityResult
        smsPermissionsGranted.value = hasSmsPermissions()
        feedback.value = getString(
            if (grants.values.all { it }) {
                R.string.feedback_permissions_granted
            } else {
                R.string.feedback_permissions_denied
            }
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)

        setContent {
            // 跟随系统暗色：不这样的话 values-night 的窗口背景会与始终亮色的 Compose 主题对不上（见审查 R-22）。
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
                        serviceRunning = serviceRunning.value,
                        transportConnected = transportConnected.value,
                        pendingCount = pendingCount.value,
                        smsPermissionsGranted = smsPermissionsGranted.value,
                        notificationAccessGranted = notificationAccessGranted.value,
                        feedback = feedback.value,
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
        if (wanted.isEmpty()) {
            // 全都授予过就不弹系统框 —— 但不给反馈的话用户会以为按钮没反应。
            smsPermissionsGranted.value = hasSmsPermissions()
            feedback.value = getString(R.string.feedback_permissions_granted)
            return
        }
        permissionLauncher.launch(wanted.toTypedArray())
    }

    /** 通知使用权只能由用户在系统设置里开，这里只负责把他送到那个页面。 */
    private fun openNotificationAccess() {
        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    override fun onResume() {
        super.onResume()
        // 从系统设置 / 服务状态变化后回来都要重算，否则界面会一直显示过期状态。
        val prefs = getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)
        notificationAccessGranted.value = hasNotificationAccess()
        smsPermissionsGranted.value = hasSmsPermissions()
        serviceRunning.value =
            prefs.getString(SyncService.KEY_STATE, null) == SyncService.STATE_RUNNING
        transportConnected.value = prefs.getBoolean(SyncService.KEY_TRANSPORT_OPEN, false)
        pendingCount.value = prefs.getInt(SyncService.KEY_PENDING, 0)
    }

    /**
     * 自检通知使用权。该通道失效后取码会**静默停止**，用户无从判断，
     * 所以这里主动查一次并显示出来（进度 10-20 §六.B.5）。
     *
     * 只能查「有没有授权」，查不到「短信应用的通知被关掉」这类运行时才暴露的情形（问题 4）。
     */
    private fun hasNotificationAccess(): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    private fun hasSmsPermissions(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * 明文通道的目标校验。
     *
     * `ws://` 是明文（ADR-002 认可局域网明文），所以只允许指向私有 / 回环地址 ——
     * 平台的 `network-security-config` **不支持 CIDR**（只能写主机名或 IP 字面量），
     * 无法用声明式配置把明文开关从「全局」收窄到「局域网」，于是这一层在代码里把关。
     *
     * `wss://` 与尚未实现的云端 scheme 不在管辖范围内。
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
    serviceRunning: Boolean,
    transportConnected: Boolean,
    pendingCount: Int,
    smsPermissionsGranted: Boolean,
    notificationAccessGranted: Boolean,
    feedback: String?,
    onSave: (endpoint: String, pairingKey: String) -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
) {
    var endpoint by rememberSaveable { mutableStateOf(initialEndpoint) }
    var pairingKey by rememberSaveable { mutableStateOf(initialPairingKey) }
    var keyVisible by rememberSaveable { mutableStateOf(false) }

    val canSave = endpoint.isNotBlank() && pairingKey.isNotBlank()

    // 自动发现完全就地完成：不碰 MainActivity 的生命周期，也不需要常驻监听。
    val scope = rememberCoroutineScope()
    var discovering by remember { mutableStateOf(false) }
    var discoverFeedback by remember { mutableStateOf<String?>(null) }
    // 协程里回填文案时不能调 @Composable 的 stringResource，先在这里取好。
    val discoveredText = stringResource(R.string.feedback_discovered)
    val discoverNoneText = stringResource(R.string.feedback_discover_none)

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

            // 自动发现：按需监听桌面端的 UDP 信标，收到就把地址填进来（见审查 R-10）。
            OutlinedButton(
                onClick = {
                    discovering = true
                    discoverFeedback = null
                    scope.launch {
                        val found = BeaconDiscovery().discover()
                        if (found != null) {
                            endpoint = found
                            discoverFeedback = discoveredText
                        } else {
                            discoverFeedback = discoverNoneText
                        }
                        discovering = false
                    }
                },
                enabled = !discovering,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.Search, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(
                        if (discovering) R.string.action_discovering else R.string.action_discover
                    )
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
                                if (keyVisible) R.string.action_hide_key else R.string.action_show_key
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

            // 四态一览：服务 / 传输 / 短信权限 / 通知使用权。
            // 老实现只显示「同步服务已启动」这句由点击推导出来的话，服务其实没起来也照样显示（见审查 R-19）。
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

            // 还有几条没落地。一条被对端永久拒绝的消息会长期留在这里 —— 这就是
            //「短信收得到、验证码却永远不同步」在界面上唯一的可见线索（见审查 R-13）。
            if (pendingCount > 0) {
                Text(
                    text = stringResource(R.string.status_pending, pendingCount),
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

/** 一行「图标 + 文案」的状态提示。四个状态复用同一套排版，避免四处重复。 */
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
