package io.winping.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import io.winping.android.source.InboxPollSource
import io.winping.android.source.NotificationSmsSource
import io.winping.android.source.SmsBroadcastSource
import io.winping.android.transport.CloudTransport
import io.winping.android.transport.WebSocketTransport
import io.winping.core.Deduplicator
import io.winping.core.Outbox
import io.winping.core.ProtocolDefaults
import io.winping.core.ScoringCodeExtractor
import io.winping.core.SendResult
import io.winping.core.SmsSource
import io.winping.core.SystemClock
import io.winping.core.Transport
import io.winping.data.JsonlOutboxStore
import io.winping.data.JvmTextFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

/**
 * Android 侧组装根 —— 全模块唯一一处把端口和适配器接起来的地方。
 *
 * `core` 只认识 [io.winping.core.SmsSource] / [io.winping.core.Transport] /
 * [io.winping.core.OutboxStore] 这几个接口，具体用哪个实现在这里决定。
 * 换存储、换传输、加来源，都只动这一个类。
 */
class SyncService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var outbox: Outbox
    private lateinit var transport: Transport
    private lateinit var sources: List<SmsSource>

    private val nudge = Channel<Unit>(Channel.CONFLATED)
    private var drainJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val deviceId = prefs.getString(KEY_DEVICE_ID, null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY_DEVICE_ID, it).apply() }

        outbox = Outbox(
            store = JsonlOutboxStore(JvmTextFile(File(filesDir, ProtocolDefaults.OUTBOX_FILE).path)),
            extractor = ScoringCodeExtractor(),
            dedup = Deduplicator(),
            clock = SystemClock,
            deviceId = deviceId,
        )

        transport = transportFor(
            endpoint = prefs.getString(KEY_ENDPOINT, DEFAULT_ENDPOINT) ?: DEFAULT_ENDPOINT,
            deviceId = deviceId,
            pairingKey = prefs.getString(KEY_PAIRING_KEY, "").orEmpty(),
        )

        sources = listOf(
            SmsBroadcastSource(this),
            InboxPollSource(this),
            NotificationSmsSource(this),
        )
    }

    /**
     * 传输适配器的选择权只在组装根（ADR-002）。这里是 LAN 与云端的唯一分叉点 ——
     * 换传输不改 `core`，也不改其它适配器。
     */
    private fun transportFor(
        endpoint: String,
        deviceId: String,
        pairingKey: String,
    ): Transport = when {
        endpoint.startsWith("ws://") || endpoint.startsWith("wss://") ->
            WebSocketTransport(endpoint, pairingKey, deviceId)

        endpoint.startsWith(CloudTransport.SCHEME) ->
            CloudTransport(endpoint, deviceId)

        else -> throw IllegalArgumentException("unsupported endpoint scheme: $endpoint")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        acquireWakeLock()
        startSources()
        startDrainLoop()
        return START_STICKY
    }

    override fun onDestroy() {
        drainJob?.cancel()
        sources.forEach { it.stop() }
        transport.close()
        wakeLock?.takeIf { it.isHeld }?.release()
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** 所有来源汇到同一个入口：加工 → 入队 → 踢一下发送循环。 */
    private fun startSources() {
        sources.forEach { source ->
            source.start { raw ->
                scope.launch {
                    if (outbox.ingest(raw) != null) {
                        Log.d(TAG, "accepted from ${source.name}")
                        nudge.trySend(Unit)
                    }
                }
            }
            Log.i(TAG, "source started: ${source.name}")
        }
    }

    /**
     * 发送循环：连上 → 按 seq 升序补发 → 收到 ACK 才出队。
     * 没有新消息时挂在 [nudge] 上，被新消息唤醒；连不上则指数退避。
     */
    private fun startDrainLoop() {
        if (drainJob?.isActive == true) return

        drainJob = scope.launch {
            var backoffMs = INITIAL_BACKOFF_MS
            while (isActive) {
                val delivered = try {
                    if (!transport.isOpen()) transport.connect()
                    drainOnce()
                } catch (e: Exception) {
                    Log.w(TAG, "drain failed (${transport.name}): ${e.message}")
                    0
                }

                backoffMs = if (delivered > 0) {
                    INITIAL_BACKOFF_MS
                } else {
                    (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                }

                withTimeoutOrNull(backoffMs) { nudge.receive() }
            }
        }
    }

    private suspend fun drainOnce(): Int {
        var delivered = 0
        for (envelope in outbox.pending()) {
            when (val result = transport.send(envelope)) {
                // 只有对端真正落地了才出队。其余情况一律留在队列里重试。
                is SendResult.Acked -> {
                    outbox.ack(envelope.id)
                    Log.d(TAG, "delivered seq=${envelope.seq} mode=${result.copiedMode}")
                    delivered++
                }
                is SendResult.Rejected -> {
                    Log.w(TAG, "peer rejected seq=${envelope.seq}: ${result.reason}")
                    break
                }
                is SendResult.Unavailable -> {
                    Log.d(TAG, "stop draining: ${result.reason}")
                    break
                }
            }
        }
        return delivered
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.channel_sync),
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "winping:sync").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    companion object {
        private const val TAG = "WinPing"

        const val PREFS_NAME = "winping"
        const val KEY_DEVICE_ID = "deviceId"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_PAIRING_KEY = "pairingKey"

        /** 默认连回本机；端口与路径与桌面端共用 [ProtocolDefaults]，不重复硬编码。 */
        val DEFAULT_ENDPOINT: String = ProtocolDefaults.DEFAULT_ENDPOINT

        private const val CHANNEL_ID = "winping_sync"
        private const val NOTIFICATION_ID = 1

        private const val INITIAL_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 60_000L
    }
}
