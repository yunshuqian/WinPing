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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.winping.android.config.EndpointPolicy
import io.winping.android.ui.ConfigScreen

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
                        // 不预填本机地址：空白逼用户填桌面端 IP 或走自动发现（审查 R-42）。
                        initialEndpoint = prefs
                            .getString(SyncService.KEY_ENDPOINT, "")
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
                        hideRecents = hideRecents.value,
                        feedback = feedback.value,
                        onSave = { endpoint, pairingKey ->
                            // scheme 白名单先于明文校验：非 ws/wss 不进 transportFor，避免主线程抛异常（审查 R-40）。
                            when (checkEndpoint(endpoint)) {
                                EndpointPolicy.Check.OK -> {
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

                                EndpointPolicy.Check.BLANK ->
                                    feedback.value = getString(R.string.feedback_endpoint_blank)

                                EndpointPolicy.Check.LOOPBACK ->
                                    feedback.value = getString(R.string.feedback_endpoint_loopback)

                                EndpointPolicy.Check.NOT_PRIVATE ->
                                    feedback.value = getString(R.string.feedback_endpoint_not_private)

                                EndpointPolicy.Check.CLOUD_NOT_READY ->
                                    feedback.value = getString(R.string.feedback_endpoint_cloud_not_ready)

                                EndpointPolicy.Check.UNSUPPORTED ->
                                    feedback.value = getString(R.string.feedback_endpoint_unsupported)
                            }
                        },
                        onRequestPermissions = ::requestPermissions,
                        onOpenNotificationAccess = ::openNotificationAccess,
                        onStopService = {
                            stopService(Intent(this, SyncService::class.java))
                            feedback.value = getString(R.string.feedback_stopped)
                        },
                        onToggleHideRecents = { hidden ->
                            prefs.edit().putBoolean(KEY_HIDE_RECENTS, hidden).apply()
                            hideRecents.value = hidden
                            applyRecentsVisibility(hidden)
                        },
                    )
                }
            }
        }
    }

    /**
     * 直接改当前任务的排除标志（API 23+），不重建任务。
     * 重建会让窗口“出现→消失→再现”，是打开应用闪一下的根因。
     */
    private fun applyRecentsVisibility(hidden: Boolean) {
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        activityManager.appTasks.forEach { it.setExcludeFromRecents(hidden) }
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
            // 已全授予就不弹系统框，但仍要给反馈，否则像按钮没反应。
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

    /**
     * 两个权限缺一不可：RECEIVE_SMS 管广播，READ_SMS 管收件箱观察。
     * 只授前者时界面会显示正常，但收件箱来源读取时会在主线程抛 SecurityException（审查 R-41）。
     */
    private fun hasSmsPermissions(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * 保存前校验：只接受 ws:// / wss://；`winping-cloud://` 尚未实现，明确拒绝而不是进入退避循环。
     * 手机端回环地址等于连自己，必须单独拦下。未知 scheme 一律不落盘（审查 R-40 / R-42）。
     */
    private fun checkEndpoint(endpoint: String): EndpointPolicy.Check = EndpointPolicy.check(endpoint)

    companion object {
        /** 界面开关的落盘键；任务标志每次启动时按它重新对齐。 */
        private const val KEY_HIDE_RECENTS = "hideRecents"
    }
}
