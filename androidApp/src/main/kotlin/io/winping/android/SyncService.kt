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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

/** Android 侧组装根：把 core 端口与各适配器接起来，换存储/传输/来源只动这一个类。 */
class SyncService : Service() {

    /** 用 Dispatchers.IO：这里全是 outbox 文件读写，放 CPU 池会占满计算线程（审查 R-14）。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 状态发布统一走这里，界面读的是同一份 prefs（审查 R-19）。 */
    private val status = SyncStatusPublisher(this)

    private lateinit var deviceId: String

    /** 发送循环在锁外读取，重建在锁内写入。 */
    @Volatile
    private var pipeline: Pipeline? = null
    private lateinit var sources: List<SmsSource>

    /**
     * 管道快照：传输与队列成对出现、整体换新（审查 R-56）。
     * 单字段原子发布，读方要么见旧组合、要么见新组合，不会再拿到新传输配旧队列。
     */
    private class Pipeline(val transport: Transport, val outbox: Outbox)

    /** 当前管道对应的配置，与 prefs 不一致就重建（见 [ensurePipeline]）。 */
    @Volatile
    private var activeEndpoint: String? = null

    @Volatile
    private var activePairingKey: String? = null

    /** 管道重建的串行锁：主线程保存配置与 IO 线程自动重发现可能同时进来（审查 R-52）。 */
    private val pipelineLock = Any()

    /** 判重窗口跨管道重建保留，且与采集新鲜度同值：通知重放/启动补收不会重复落地，改配置也不重放。 */
    private val dedup = Deduplicator(windowMs = FRESH_WINDOW_MS)

    private val nudge = Channel<Unit>(Channel.CONFLATED)
    private var drainJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** 同一信封连续被拒次数，用于识别「一条毒消息」；仅发送循环内访问。 */
    private val rejections = HashMap<String, Int>()

    /** 上次自动重发现的时刻，用于给重发现限频（见 [maybeRediscover]）。 */
    @Volatile
    private var lastRediscoverAt = 0L

    /** 网络变化监听：休眠/切换 Wi-Fi 后旧 socket 已死，需要立刻重建。 */
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        deviceId = resolveDeviceId(prefs)

        // 通知渠道只需建一次，放 onStartCommand 里每次启动都会重复建（审查 R-35）。
        SyncNotifications.createChannel(this)
        startNetworkWatch()

        ensurePipeline()

        sources = listOf(
            SmsBroadcastSource(this),
            InboxPollSource(this),
            NotificationSmsSource(this),
        )
    }

    /** 按 endpoint scheme 选传输适配器；未知 scheme 返回 null，由调用方拒绝而不是抛异常（审查 R-40）。 */
    private fun transportFor(endpoint: String, deviceId: String, pairingKey: String): Transport? =
        TransportFactory.create(endpoint, deviceId, pairingKey)

    /**
     * 按当前 prefs 建传输与 outbox，配置没变则空操作。
     * 必须挂在这里：「保存并启动」只走 onStartCommand，不重跑 onCreate。
     * 主线程（保存配置）与 IO（自动重发现）都会调，整段必须串行（审查 R-52）。
     */
    private fun ensurePipeline() {
        synchronized(pipelineLock) { rebuildPipelineLocked() }
    }

    private fun rebuildPipelineLocked() {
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

        // 不杀发送循环：循环每轮重取 [pipeline]，换完踢 [nudge] 唤醒它用新配置重连。
        // 整条建好再原子替换、替换后才关旧连接（审查 R-56）。
        val newPipeline = Pipeline(
            transport = newTransport,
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
            ),
        )
        val old = pipeline
        pipeline = newPipeline
        activeEndpoint = endpoint
        activePairingKey = pairingKey
        old?.transport?.close()
        Log.i(TAG, "pipeline rebuilt: endpoint=$endpoint")
        nudge.trySend(Unit)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
        // 发布真实状态供界面读取，而不是「点过按钮」的局部布尔（审查 R-19）。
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

    /** 所有来源汇到同一个入口：加工 → 入队 → 踢一下发送循环。 */
    private fun startSources() {
        sources.forEach { source ->
            source.start { raw ->
                scope.launch {
                    // 异常必须在这里收住：SupervisorJob 会静默吞掉，短信既没落盘也不会重试（审查 R-04）。
                    val envelope = try {
                        pipeline?.outbox?.ingest(raw)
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

    /** 网络切换/回网时旧 socket 已是半开：就地关掉并踢醒循环重建。 */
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

    /** 发送循环：连上 → 按 seq 补发 → ACK 后出队；空闲挂 [nudge]，连不上指数退避。 */
    private fun startDrainLoop() {
        if (drainJob?.isActive == true) return

        drainJob = scope.launch {
            var backoffMs = INITIAL_BACKOFF_MS
            var failures = 0
            while (isActive) {
                // 捕获本轮管道快照：配置热更新会整体换新对象，收尾只碰自己的旧组合（审查 R-56）。
                val p = pipeline
                var delivered = 0
                var open = false
                try {
                    // 唤醒锁只覆盖本轮收发一小段，退避期不持锁。
                    acquireWakeLock()
                    if (p == null) {
                        Log.w(TAG, "pipeline not ready, skip this round")
                    } else {
                        // 半开连接不靠定时重连兜底：pingInterval(60s) 无 pong 即 fail，网络回调也会就地关连接（R-55）。
                        if (!p.transport.isOpen()) {
                            p.transport.connect()
                        }
                        delivered = drainOnce(p)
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

    private suspend fun drainOnce(p: Pipeline): Int {
        val t = p.transport
        var delivered = 0
        // 本轮 ACK 合并成一次落盘：逐条 ack 会让 N 条积压产生 N 次全量重写（审查 R-48）。
        val acked = ArrayList<String>()
        val queue = p.outbox.pending()
        for (envelope in queue) {
            when (val result = t.send(envelope)) {
                // 只有对端真正落地了才出队。其余情况一律留在队列里重试。
                is SendResult.Acked -> {
                    acked += envelope.id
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
        // 先冲出队再报数：断连 break 时已 ACK 的也必须出队，否则会被重发。
        if (acked.isNotEmpty()) p.outbox.ackAll(acked)
        // 出队后重新统计：用本轮快照减 delivered 会漏掉 drain 期间新入队的消息（审查 R-49）。
        status.publishPending(p.outbox.pending().size)
        if (delivered > 0) {
            status.publishLastSynced(System.currentTimeMillis())
        }
        return delivered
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

        private const val INITIAL_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 60_000L

        private const val WAKE_LOCK_TIMEOUT_MS = 180_000L

        /** 连续被拒超过这个次数就在日志里点名，便于发现「一条毒消息」。 */
        private const val MAX_REJECT_ATTEMPTS = 3
    }
}
