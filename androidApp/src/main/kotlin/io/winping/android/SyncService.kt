package io.winping.android

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import io.winping.android.discovery.BeaconDiscovery
import io.winping.android.discovery.DiscoveryResult
import io.winping.android.source.FRESH_WINDOW_MS
import io.winping.android.source.InboxPollSource
import io.winping.android.source.NotificationSmsSource
import io.winping.android.source.SmsBroadcastSource
import io.winping.android.transport.TransportFactory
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

/** Android 侧组装根：把 core 端口与各适配器接起来，换存储/传输/来源只动这一个类。 */
class SyncService : Service() {

    /** 用 Dispatchers.IO：这里全是 outbox 文件读写，放 CPU 池会占满计算线程。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 状态发布统一走这里，界面读的是同一份 prefs。 */
    private val status = SyncStatusPublisher(this)

    private lateinit var deviceId: String

    /** 发送循环在锁外读取，重建在锁内写入。 */
    @Volatile
    private var pipeline: Pipeline? = null
    private lateinit var sources: List<SmsSource>
    private lateinit var outboxStore: JsonlOutboxStore

    /**
     * 管道快照：传输与队列成对出现、整体换新。
     * 单字段原子发布，读方要么见旧组合、要么见新组合，不会再拿到新传输配旧队列。
     */
    private class Pipeline(val transport: Transport, val outbox: Outbox)

    @Volatile
    private var activeEndpoint: String? = null

    @Volatile
    private var activePairingKey: String? = null

    /** 管道重建的串行锁：主线程保存配置与 IO 线程自动重发现可能同时进来。 */
    private val pipelineLock = Any()

    private val dedup = Deduplicator(windowMs = FRESH_WINDOW_MS)

    /** 人工操作与发送共用互斥锁，避免 ACK/重试/丢弃交叉写文件。 */
    private val queueMutex = Mutex()
    private val nudge = Channel<Unit>(Channel.CONFLATED)
    private var drainJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val rejections = HashMap<String, Int>()

    @Volatile
    private var lastRediscoverAt = 0L

    /** 网络变化监听：休眠/切换 Wi-Fi 后旧 socket 已死，需要立刻重建。 */
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        deviceId = resolveDeviceId(prefs)
        outboxStore = JsonlOutboxStore(
            file = JvmTextFile(File(filesDir, ProtocolDefaults.OUTBOX_FILE).path),
            seqFile = JvmTextFile(File(filesDir, ProtocolDefaults.OUTBOX_SEQ_FILE).path),
            stateFile = JvmTextFile(File(filesDir, ProtocolDefaults.SYNC_STATE_FILE).path),
        )
        scope.launch {
            dedup.restore(outboxStore.recentMessages())
            publishFailures()
        }

        // 通知渠道只需建一次，放 onStartCommand 里每次启动都会重复建。
        SyncNotifications.createChannel(this)
        startNetworkWatch()

        ensurePipeline()

        sources = listOf(
            SmsBroadcastSource(this),
            InboxPollSource(this),
            NotificationSmsSource(this),
        )
    }

    /** 按 endpoint scheme 选传输适配器；未知 scheme 返回 null，由调用方拒绝而不是抛异常。 */
    private fun transportFor(endpoint: String, deviceId: String, pairingKey: String): Transport? =
        TransportFactory.create(endpoint, deviceId, pairingKey)

    /**
     * 按当前 prefs 建传输与 outbox，配置没变则空操作。
     * 必须挂在这里：「保存并启动」只走 onStartCommand，不重跑 onCreate。
     * 主线程（保存配置）与 IO（自动重发现）都会调，整段必须串行。
     */
    private fun ensurePipeline() {
        synchronized(pipelineLock) { rebuildPipelineLocked() }
    }

    private fun rebuildPipelineLocked() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // 不设默认地址：手机上的 127.0.0.1 是它自己，未配置时就让管道保持不可用。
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
            Log.e(TAG, "endpoint rejected (not a supported local address)")
            return
        }

        val newPipeline = Pipeline(
            transport = newTransport,
            outbox = Outbox(
                store = outboxStore,
                extractor = ScoringCodeExtractor(),
                dedup = dedup,
                clock = SystemClock,
                deviceId = deviceId,
                route = newTransport.route,
            ),
        )
        val old = pipeline
        pipeline = newPipeline
        activeEndpoint = endpoint
        activePairingKey = pairingKey
        old?.transport?.close()
        scope.launch {
            queueMutex.withLock {
                if (outboxStore.retryFailed() > 0) publishFailures()
            }
            nudge.trySend(Unit)
        }
        Log.i(TAG, "pipeline rebuilt")
        nudge.trySend(Unit)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RETRY_FAILED -> retryFailedMessages()
            ACTION_DISCARD_FAILED -> discardFailedMessages()
        }
        startForeground(SyncNotifications.NOTIFICATION_ID, SyncNotifications.build(this))
        ensurePipeline()
        if (pipeline == null) {
            Log.e(TAG, "pipeline unavailable; stop service instead of running empty")
            status.publishState(STATE_STOPPED)
            stopSelf()
            return START_NOT_STICKY
        }
        startSources()
        startDrainLoop()
        status.publishState(STATE_RUNNING)
        return START_STICKY
    }

    override fun onDestroy() {
        status.publishState(STATE_STOPPED)
        stopNetworkWatch()
        drainJob?.cancel()
        sources.forEach { it.stop() }
        pipeline?.transport?.close()
        releaseWakeLock()
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startSources() {
        sources.forEach { source ->
            source.start { raw ->
                scope.launch {
                    queueMutex.withLock {
                        // 异常必须在这里收住：SupervisorJob 会静默吞掉，短信既没落盘也不会重试。
                        val envelope = try {
                            pipeline?.outbox?.ingest(
                                raw = raw,
                                beforeEnqueue = {
                                    outboxStore.rememberMessage(raw.copy(receivedAt = System.currentTimeMillis()))
                                },
                                rollbackEnqueue = {
                                    outboxStore.forgetMessage(raw.from, raw.body)
                                },
                            )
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
            }
            Log.i(TAG, "source started: ${source.name}")
        }
    }

    private fun startNetworkWatch() {
        if (networkCallback != null) return
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onNetworkChanged()

            override fun onLost(network: Network) = onNetworkChanged()
        }
        manager.registerDefaultNetworkCallback(callback)
        networkCallback = callback
    }

    private fun stopNetworkWatch() {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
    }

    private fun onNetworkChanged() {
        Log.i(TAG, "network changed; dropping stale connection")
        pipeline?.transport?.close()
        nudge.trySend(Unit)
    }

    private fun startDrainLoop() {
        if (drainJob?.isActive == true) return

        drainJob = scope.launch {
            var backoffMs = INITIAL_BACKOFF_MS
            var failures = 0
            while (isActive) {
                val p = pipeline
                var delivered = 0
                var open = false
                try {
                    acquireWakeLock()
                    if (p == null) {
                        Log.w(TAG, "pipeline not ready, skip this round")
                    } else {
                        // 半开连接不靠定时重连兜底：pingInterval(60s) 无 pong 即 fail，网络回调也会就地关连接。
                        if (p.outbox.pending().isEmpty() && outboxStore.failedCount() > 0) {
                            null
                        } else {
                            if (!p.transport.isOpen()) p.transport.connect()
                            drainOnce(p)
                        }
                        open = p.transport.isOpen()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "drain failed (${p?.transport?.name}): ${e.message}")
                } finally {
                    releaseWakeLock()
                    status.publishTransport(open)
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
        val now = System.currentTimeMillis()
        if (!RediscoveryPolicy.shouldRediscover(failures, lastRediscoverAt, activeEndpoint, now)) return
        lastRediscoverAt = now

        Log.i(TAG, "connection down ($failures rounds), auto rediscovering")
        // 必须带密钥握手：裸信标谁都能发，另一台密钥不同的桌面或伪造包会把手机引开。
        val pairingKey = activePairingKey.orEmpty()
        if (pairingKey.isBlank()) return
        val found = BeaconDiscovery(totalTimeoutMs = RediscoveryPolicy.REDISCOVER_TIMEOUT_MS)
            .discoverMatching(pairingKey, deviceId)
        when (found) {
            is DiscoveryResult.Found -> if (found.endpoint != activeEndpoint) {
                Log.i(TAG, "auto rediscovery: endpoint changed, rebuilding pipeline")
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_ENDPOINT, found.endpoint)
                    .apply()
                ensurePipeline()
            }
            DiscoveryResult.NoDesktop -> Log.i(TAG, "auto rediscovery: no beacon heard")
            // 密钥握手失败说明信标不可信，保持现有 endpoint 不动。
            DiscoveryResult.KeyMismatch -> Log.w(TAG, "auto rediscovery: beacon rejected pairing key")
            // 只是连不上说明信标可信但网络不通，同样保持现有 endpoint 不动。
            DiscoveryResult.Unreachable -> Log.i(TAG, "auto rediscovery: desktop unreachable, keeping endpoint")
        }
    }

    private suspend fun drainOnce(p: Pipeline): Int = queueMutex.withLock {
        val t = p.transport
        var delivered = 0
        val acked = ArrayList<String>()
        val queue = p.outbox.pending()
        for (envelope in queue) {
            when (val result = t.send(envelope)) {
                is SendResult.Acked -> {
                    acked += envelope.id
                    rejections.remove(envelope.id)
                    Log.i(TAG, "delivered seq=${envelope.seq} mode=${result.copiedMode}")
                    delivered++
                }
                is SendResult.Rejected -> {
                    if (!result.retryable) {
                        outboxStore.quarantine(envelope.id, result.reason)
                        rejections.remove(envelope.id)
                        Log.e(TAG, "permanent rejection seq=${envelope.seq}; 已暂停自动发送，等待用户处理")
                        continue
                    }
                    val attempts = (rejections[envelope.id] ?: 0) + 1
                    rejections[envelope.id] = attempts
                    Log.w(TAG, "peer rejected seq=${envelope.seq} (attempt $attempts): ${result.reason}")
                    if (attempts == MAX_REJECT_ATTEMPTS) {
                        Log.e(
                            TAG,
                            "seq=${envelope.seq} rejected $attempts times; 本条继续留在队列里" +
                                "但不再阻塞后续消息，界面上会显示「还有 N 条待发送」",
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
        if (acked.isNotEmpty()) p.outbox.ackAll(acked)
        status.publishPending(p.outbox.pending().size)
        publishFailures()
        if (delivered > 0) {
            status.publishLastSynced(System.currentTimeMillis())
        }
        return delivered
    }

    fun retryFailedMessages() {
        scope.launch {
            queueMutex.withLock {
                outboxStore.retryFailed()
                publishFailures()
            }
            nudge.trySend(Unit)
        }
    }

    fun discardFailedMessages() {
        scope.launch {
            queueMutex.withLock { discardFailedMessagesNow() }
        }
    }

    private suspend fun discardFailedMessagesNow() {
        outboxStore.discardFailed()
        publishFailures()
    }

    private suspend fun publishFailures() {
        status.publishFailures(outboxStore.failedCount(), outboxStore.lastFailure().orEmpty())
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
        private const val TAG = ProtocolDefaults.LOG_TAG

        /** 设备标识由界面（发现探活）与同步服务共用，不存在时现生成并落盘。 */
        fun resolveDeviceId(prefs: SharedPreferences): String =
            prefs.getString(KEY_DEVICE_ID, null)
                ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY_DEVICE_ID, it).apply() }

        const val PREFS_NAME = "winping"
        const val KEY_DEVICE_ID = "deviceId"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_PAIRING_KEY = "pairingKey"

        const val KEY_STATE = "serviceState"
        const val STATE_RUNNING = "running"
        const val STATE_STOPPED = "stopped"

        const val KEY_TRANSPORT_OPEN = "transportOpen"

        const val KEY_PENDING = "pendingCount"

        const val KEY_FAILED = "failedCount"
        const val KEY_FAILURE_REASON = "failureReason"

        const val KEY_LAST_SYNCED = "lastSyncedAt"

        private const val INITIAL_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 60_000L

        private const val WAKE_LOCK_TIMEOUT_MS = 180_000L

        /** 连续被拒超过这个次数就在日志里点名，便于发现「一条毒消息」。 */
        private const val MAX_REJECT_ATTEMPTS = 3

        const val ACTION_RETRY_FAILED = "io.winping.android.action.RETRY_FAILED"
        const val ACTION_DISCARD_FAILED = "io.winping.android.action.DISCARD_FAILED"
    }
}
