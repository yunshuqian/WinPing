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

class MainActivity : ComponentActivity() {

    private val smsPermissionsGranted = mutableStateOf(false)
    private val notificationAccessGranted = mutableStateOf(false)
    private val serviceRunning = mutableStateOf(false)
    private val transportConnected = mutableStateOf(false)

    private val pendingCount = mutableStateOf(0)
    private val failedCount = mutableStateOf(0)
    private val failureReason = mutableStateOf("")

    private val lastSyncedAt = mutableStateOf(0L)

    /** 后台卡片是否隐藏；只影响任务是否进最近任务，不影响同步服务（见 [applyRecentsVisibility]）。 */
    private val hideRecents = mutableStateOf(false)

    private val prefs by lazy { getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE) }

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
            SyncService.KEY_FAILED -> {
                failedCount.value = prefs.getInt(SyncService.KEY_FAILED, 0)
                failureReason.value = prefs.getString(SyncService.KEY_FAILURE_REASON, "").orEmpty()
            }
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

        // 桌面图标拉起的新任务不带排除标志，故每次启动要按落盘值重新对齐。
        hideRecents.value = prefs.getBoolean(KEY_HIDE_RECENTS, false)
        applyRecentsVisibility(hideRecents.value)

        setContent {
            // 必须跟随系统暗色，否则与 values-night 窗口背景对不上。
            MaterialTheme(
                colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
            ) {
                Surface {
                    ConfigScreen(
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
                        failedCount = failedCount.value,
                        failureReason = failureReason.value,
                        lastSyncedAt = lastSyncedAt.value,
                        smsPermissionsGranted = smsPermissionsGranted.value,
                        notificationAccessGranted = notificationAccessGranted.value,
                        hideRecents = hideRecents.value,
                        feedback = feedback.value,
                        onSave = { endpoint, pairingKey ->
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
                        onRetryFailed = { failedService(SyncService.ACTION_RETRY_FAILED) },
                        onDiscardFailed = { failedService(SyncService.ACTION_DISCARD_FAILED) },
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

    private fun failedService(action: String) {
        ContextCompat.startForegroundService(
            this,
            Intent(this, SyncService::class.java).setAction(action),
        )
        feedback.value = getString(R.string.feedback_failed_action_sent)
    }

    /** 直接改当前任务的排除标志（API 23+）；重建任务会让窗口闪现，是闪屏根因。 */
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
        notificationAccessGranted.value = hasNotificationAccess()
        smsPermissionsGranted.value = hasSmsPermissions()
        serviceRunning.value =
            prefs.getString(SyncService.KEY_STATE, null) == SyncService.STATE_RUNNING
        transportConnected.value = prefs.getBoolean(SyncService.KEY_TRANSPORT_OPEN, false)
        pendingCount.value = prefs.getInt(SyncService.KEY_PENDING, 0)
        failedCount.value = prefs.getInt(SyncService.KEY_FAILED, 0)
        failureReason.value = prefs.getString(SyncService.KEY_FAILURE_REASON, "").orEmpty()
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
     * 只授前者时界面会显示正常，但收件箱来源读取时会在主线程抛 SecurityException。
     */
    private fun hasSmsPermissions(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun checkEndpoint(endpoint: String): EndpointPolicy.Check = EndpointPolicy.check(endpoint)

    companion object {
        private const val KEY_HIDE_RECENTS = "hideRecents"
    }
}
