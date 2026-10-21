package io.winping.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import io.winping.android.discovery.BeaconDiscovery
import io.winping.android.source.FRESH_WINDOW_MS
import io.winping.android.source.InboxPollSource
import io.winping.android.source.NotificationSmsSource
import io.winping.android.source.SmsBroadcastSource
import io.winping.android.transport.WebSocketTransport
import io.winping.core.AesGcmSealer
import io.winping.core.Deduplicator
import io.winping.core.EncryptedTransport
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

/** Android 侧组装根：把 core 端口与各适配器接起来，换存储/传输/来源只动这一个类。 */
class SyncService : Service() {

    /** 用 Dispatchers.IO：这里全是 outbox 文件读写，放 CPU 池会占满计算线程（审查 R-14）。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var deviceId: String
    private lateinit var outbox: Outbox
    private lateinit var transport: Transport
    private lateinit var sources: List<SmsSource>

    /** 当前管道对应的配置，与 prefs 不一致就重建（见 [ensurePipeline]）。 */
    private var activeEndpoint: String? = null
    private var activePairingKey: String? = null

    /**
     * 判重窗口跨管道重建保留：改配置不能让已收过的短信被重放一遍。
     * 窗口与采集新鲜度窗口同值：通知监听重放/启动补收的消息靠它收敛，防止重复落地。
     */
    private val dedup = Deduplicator(windowMs = FRESH_WINDOW_MS)

    private val nudge = Channel<Unit>(Channel.CONFLATED)
    private var drainJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** 同一信封连续被拒次数，用于识别「一条毒消息」；仅发送循环内访问。 */
    private val rejections = HashMap<String, Int>()

    /** 上次自动重发现的时刻，用于给重发现限频（见 [maybeRediscover]）。 */
    @Volatile
    private var lastRediscoverAt = 0L

    override fun onCreate() {
        super.onCreate()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        deviceId = resolveDeviceId(prefs)

        // 通知渠道只需建一次，放 onStartCommand 里每次启动都会重复建（审查 R-35）。
        createNotificationChannel()

        ensurePipeline()

        sources = listOf(
            SmsBroadcastSource(this),
            InboxPollSource(this),
            NotificationSmsSource(this),
        )
    }

    /** 按 endpoint scheme 选传输适配器；未知 scheme 返回 null，由调用方拒绝而不是抛异常（审查 R-40）。 */
    private fun transportFor(endpoint: String, deviceId: String, pairingKey: String): Transport? {
        val base = when {
            endpoint.startsWith("ws://") || endpoint.startsWith("wss://") ->
                WebSocketTransport(endpoint, pairingKey, deviceId)

            else -> return null
        }
        // 加密守在端口边界：局域网与未来的云端共用这一层，适配器只搬运密文（ARCHITECTURE §4.1.1）。
        return EncryptedTransport(base, AesGcmSealer(pairingKey))
    }

    /**
     * 按当前 prefs 建传输与 outbox，配置没变则空操作。
     * 必须挂在这里：「保存并启动」只走 onStartCommand，不重跑 onCreate。
     */
    private fun ensurePipeline() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // 不设默认地址：手机上的 127.0.0.1 是它自己，未配置时就让管道保持不可用（审查 R-42）。
        val endpoint = prefs.getString(KEY_ENDPOINT, "").orEmpty()
        val pairingKey = prefs.getString(KEY_PAIRING_KEY, "").orEmpty()
        if (endpoint == activeEndpoint && pairingKey == activePairingKey) return

        // 先定传输再拆旧的：配置非法时保留原管道，避免把可用连接关掉。
        val newTransport = transportFor(
            endpoint = endpoint,
            deviceId = deviceId,
            pairingKey = pairingKey,
        )
        if (newTransport == null) {
            // 云端 scheme 也走这里：未实现前不进入退避空转，界面保存时已拦截（审查 R-40）。
            Log.e(TAG, "endpoint rejected (unsupported or cloud not implemented): $endpoint")
            return
        }

        // 不杀发送循环：循环每轮重取 [transport]，换完踢 [nudge] 唤醒它用新配置重连。
        if (::transport.isInitialized) transport.close()

        transport = newTransport
        outbox = Outbox(
            store = JsonlOutboxStore(
                file = JvmTextFile(File(filesDir, ProtocolDefaults.OUTBOX_FILE).path),
                // seq 高水位独立成文件：队列 ACK 完会被清空，高水位不能跟着消失（R-01）。
                seqFile = JvmTextFile(File(filesDir, ProtocolDefaults.OUTBOX_SEQ_FILE).path),
            ),
            extractor = ScoringCodeExtractor(),
            dedup = dedup,
            clock = SystemClock,
            deviceId = deviceId,
            route = newTransport.route,
        )
        activeEndpoint = endpoint
        activePairingKey = pairingKey
        Log.i(TAG, "pipeline rebuilt: endpoint=$endpoint")
        nudge.trySend(Unit)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        ensurePipeline()
        if (!::transport.isInitialized || !::outbox.isInitialized) {
            Log.e(TAG, "pipeline unavailable; stop service instead of running empty")
            publishState(STATE_STOPPED)
            stopSelf()
            return START_NOT_STICKY
        }
        startSources()
        startDrainLoop()
        // 发布真实状态供界面读取，而不是「点过按钮」的局部布尔（审查 R-19）。
        publishState(STATE_RUNNING)
        return START_STICKY
    }

    override fun onDestroy() {
        publishState(STATE_STOPPED)
        drainJob?.cancel()
        sources.forEach { it.stop() }
        if (::transport.isInitialized) transport.close()
        releaseWakeLock()
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** 所有来源汇到同一个入口：加工 → 入队 → 踢一下发送循环。 */
    private fun startSources() {
        sources.forEach { source ->
            source.start { raw ->
                scope.launch {
                    // 异常必须在这里收住：SupervisorJob 会静默吞掉，短信既没落盘也不会重试（审查 R-04）。
                    val envelope = try {
                        outbox.ingest(raw)
                    } catch (e: Exception) {
                        Log.e(TAG, "ingest failed from ${source.name}: ${e.message}")
                        null
                    }
                    if (envelope != null) {
                        Log.i(TAG, "accepted from ${source.name}")
                        nudge.trySend(Unit)
                    }
                }
            }
            Log.i(TAG, "source started: ${source.name}")
        }
    }

    /** 发送循环：连上 → 按 seq 补发 → ACK 后出队；空闲挂 [nudge]，连不上指数退避。 */
    private fun startDrainLoop() {
        if (drainJob?.isActive == true) return

        drainJob = scope.launch {
            var backoffMs = INITIAL_BACKOFF_MS
            var failures = 0
            while (isActive) {
                // 捕获本轮传输实例：配置热更新会换新对象，收尾只碰自己的旧连接。
                val t = transport
                var delivered = 0
                var open = false
                try {
                    // 唤醒锁只覆盖本轮收发一小段；退避期不持锁，常驻 PARTIAL_WAKE_LOCK 是耗电根因。
                    acquireWakeLock()
                    if (!t.isOpen()) t.connect()
                    delivered = drainOnce(t)
                    open = t.isOpen()
                } catch (e: Exception) {
                    Log.w(TAG, "drain failed (${t.name}): ${e.message}")
                } finally {
                    releaseWakeLock()
                    publishTransport(open)
                }

                if (open) {
                    failures = 0
                } else {
                    failures++
                    maybeRediscover(failures)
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

    /**
     * 连续连不上时按需自动重发现（路由器换了 IP 的自愈入口）：拿信标新地址就地重建管道。
     * 限频 + 不持唤醒锁，桌面端没开时代价只是每两分钟几秒的 UDP 监听。
     */
    private suspend fun maybeRediscover(failures: Int) {
        if (failures < REDISCOVER_AFTER_FAILURES) return
        // 只有局域网 ws:// 才配用信标自愈；wss:// / 云端地址不能被局域网信标覆盖。
        if (activeEndpoint?.startsWith("ws://") != true) return
        val now = System.currentTimeMillis()
        if (now - lastRediscoverAt < REDISCOVER_MIN_INTERVAL_MS) return
        lastRediscoverAt = now

        Log.i(TAG, "connection down ($failures rounds), auto rediscovering")
        val found = BeaconDiscovery(totalTimeoutMs = REDISCOVER_TIMEOUT_MS).discover()
        if (found == null) {
            Log.i(TAG, "auto rediscovery: no beacon heard")
        } else if (found != activeEndpoint) {
            Log.i(TAG, "auto rediscovery: endpoint changed, rebuilding pipeline")
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ENDPOINT, found)
                .apply()
            ensurePipeline()
        }
    }

    private suspend fun drainOnce(t: Transport): Int {
        var delivered = 0
        val queue = outbox.pending()
        for (envelope in queue) {
            when (val result = t.send(envelope)) {
                // 只有对端真正落地了才出队。其余情况一律留在队列里重试。
                is SendResult.Acked -> {
                    outbox.ack(envelope.id)
                    rejections.remove(envelope.id)
                    Log.i(TAG, "delivered seq=${envelope.seq} mode=${result.copiedMode}")
                    delivered++
                }
                is SendResult.Rejected -> {
                    // 跳过被拒的继续发后面的，但仍不出队 —— 数据不丢，下轮再试（审查 R-13）。
                    val attempts = (rejections[envelope.id] ?: 0) + 1
                    rejections[envelope.id] = attempts
                    Log.w(TAG, "peer rejected seq=${envelope.seq} (attempt $attempts): ${result.reason}")
                    if (attempts == MAX_REJECT_ATTEMPTS) {
                        Log.e(
                            TAG,
                            "seq=${envelope.seq} rejected $attempts times; 本条继续留在队列里" +
                                "但不再阻塞后续消息，界面上会显示「还有 N 条待发送」（审查 R-13）",
                        )
                    }
                }
                is SendResult.Unavailable -> {
                    // 断连就停手并关连接：socket 可能是半开僵尸，
                    // 不关的话下轮 isOpen() 仍为 true，会反复吃满 ACK 超时。
                    Log.i(TAG, "stop draining: ${result.reason}")
                    t.close()
                    break
                }
            }
        }
        // 剩余未落地条数供界面显示；被永久拒绝的消息会一直留在这（审查 R-13）。
        publishPending(queue.size - delivered)
        if (delivered > 0) publishLastSynced(System.currentTimeMillis())
        return delivered
    }

    /** 通知渠道只在这里建一次；[buildNotification] 只负责拼装（见审查 R-35）。 */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_sync),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun buildNotification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        // 用自带单色图标：系统图标在部分 ROM 上会显示成空白方块（审查 R-24）。
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.notif_title))
        .setContentText(getString(R.string.notif_text))
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()

    /** 写入服务状态供界面读取（审查 R-19）；值没变不落盘，避免空闲期反复写闪存。 */
    private fun publishState(state: String) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_STATE, null) == state) return
        prefs.edit().putString(KEY_STATE, state).apply()
    }

    /** 发布传输连通性，界面才能区分「服务在跑」与「真连上」。 */
    private fun publishTransport(open: Boolean) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_TRANSPORT_OPEN, false) == open) return
        prefs.edit().putBoolean(KEY_TRANSPORT_OPEN, open).apply()
    }

    /** 待发送条数。长期不归零就是「有消息卡住了」的可见信号（审查 R-13）。 */
    private fun publishPending(count: Int) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_PENDING, 0) == count) return
        prefs.edit().putInt(KEY_PENDING, count).apply()
    }

    /** 发布最近一次成功送达时刻，给用户「真的同步过」的凭证。 */
    private fun publishLastSynced(atMillis: Long) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_SYNCED, atMillis)
            .apply()
    }

    /** 只在收发这一小段持锁且必须带超时：常驻无超时唤醒锁是耗电根因，超时仅为防卡死兜底。 */
    private fun acquireWakeLock() {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "winping:sync")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        if (!lock.isHeld) lock.acquire(WAKE_LOCK_TIMEOUT_MS)
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
    }

    companion object {
        /** 与通知监听来源、界面共用同一份 TAG（审查 R-25）。 */
        private const val TAG = ProtocolDefaults.LOG_TAG

        /** 设备标识由界面（发现探活）与同步服务共用，不存在时现生成并落盘。 */
        fun resolveDeviceId(prefs: SharedPreferences): String =
            prefs.getString(KEY_DEVICE_ID, null)
                ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY_DEVICE_ID, it).apply() }

        const val PREFS_NAME = "winping"
        const val KEY_DEVICE_ID = "deviceId"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_PAIRING_KEY = "pairingKey"

        /** 服务状态，由服务发布、由界面读取（审查 R-19）。 */
        const val KEY_STATE = "serviceState"
        const val STATE_RUNNING = "running"
        const val STATE_STOPPED = "stopped"

        const val KEY_TRANSPORT_OPEN = "transportOpen"

        const val KEY_PENDING = "pendingCount"

        const val KEY_LAST_SYNCED = "lastSyncedAt"

        private const val CHANNEL_ID = "winping_sync"
        private const val NOTIFICATION_ID = 1

        private const val INITIAL_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 60_000L

        /** 唤醒锁超时兜底，卡死时自动放锁。 */
        private const val WAKE_LOCK_TIMEOUT_MS = 180_000L

        /** 连续失败这么多轮才考虑自动重发现；单轮偶发断连不值得折腾。 */
        private const val REDISCOVER_AFTER_FAILURES = 3

        /** 自动重发现的限频：桌面端没开的夜里最多每两分钟听一次信标。 */
        private const val REDISCOVER_MIN_INTERVAL_MS = 120_000L

        /** 单次自动重发现的监听上限；信标 5s 一发，5s 听不到就收工。 */
        private const val REDISCOVER_TIMEOUT_MS = 5_000L

        /** 连续被拒超过这个次数就在日志里点名，便于发现「一条毒消息」。 */
        private const val MAX_REJECT_ATTEMPTS = 3
    }
}
