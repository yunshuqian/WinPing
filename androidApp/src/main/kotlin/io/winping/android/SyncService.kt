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

    /**
     * `Dispatchers.IO` 而不是 `Default`：这个 scope 里跑的活是 outbox 的**文件读写**
     * （`JsonlOutboxStore` / `JvmTextFile` 都是阻塞 I/O）。放在 CPU 池上会占着
     * parallelism 个线程干磁盘活，把真正想算的东西挤住（见审查 R-14）。
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var outbox: Outbox
    private lateinit var transport: Transport
    private lateinit var sources: List<SmsSource>

    private val nudge = Channel<Unit>(Channel.CONFLATED)
    private var drainJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** 同一信封被对端连续拒绝的次数，用于「一条毒消息」的定性，仅发送循环内访问。 */
    private val rejections = HashMap<String, Int>()

    override fun onCreate() {
        super.onCreate()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val deviceId = prefs.getString(KEY_DEVICE_ID, null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY_DEVICE_ID, it).apply() }

        // 通知渠道只需建一次。onStartCommand 每次「保存并启动」都会重跑，
        // 把建渠道放在那里是无谓的重复系统调用（见审查 R-35）。
        createNotificationChannel()

        // 先定传输，再建 outbox —— 信封的 route 由实际选中的适配器决定，
        // 不能反序建完再补（见审查 R-20）。
        transport = transportFor(
            endpoint = prefs.getString(KEY_ENDPOINT, DEFAULT_ENDPOINT) ?: DEFAULT_ENDPOINT,
            deviceId = deviceId,
            pairingKey = prefs.getString(KEY_PAIRING_KEY, "").orEmpty(),
        )

        outbox = Outbox(
            store = JsonlOutboxStore(
                file = JvmTextFile(File(filesDir, ProtocolDefaults.OUTBOX_FILE).path),
                // seq 高水位独立成文件：队列 ACK 完会被清空，高水位不能跟着消失（R-01）。
                seqFile = JvmTextFile(File(filesDir, ProtocolDefaults.OUTBOX_SEQ_FILE).path),
            ),
            extractor = ScoringCodeExtractor(),
            dedup = Deduplicator(),
            clock = SystemClock,
            deviceId = deviceId,
            route = transport.route,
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
        // 让界面能读到真实状态，而不是「点过按钮就显示已启动」的局部布尔（见审查 R-19）。
        publishState(STATE_RUNNING)
        return START_STICKY
    }

    override fun onDestroy() {
        publishState(STATE_STOPPED)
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
                    // ingest 会落盘。磁盘满 / 权限 / rename 失败等异常必须在这里收住：
                    // 这个 scope 是 SupervisorJob，异常会被**静默吞掉**，
                    // 于是短信既没落盘、也不会因为「判重已记」而重试（见审查 R-04）。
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
                    drainOnce().also { publishTransport(transport.isOpen()) }
                } catch (e: Exception) {
                    Log.w(TAG, "drain failed (${transport.name}): ${e.message}")
                    publishTransport(false)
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
        val queue = outbox.pending()
        for (envelope in queue) {
            when (val result = transport.send(envelope)) {
                // 只有对端真正落地了才出队。其余情况一律留在队列里重试。
                is SendResult.Acked -> {
                    outbox.ack(envelope.id)
                    rejections.remove(envelope.id)
                    Log.i(TAG, "delivered seq=${envelope.seq} mode=${result.copiedMode}")
                    delivered++
                }
                is SendResult.Rejected -> {
                    // 老实现是 break：一条被拒的消息会把**它后面所有验证码**堵死，
                    // 因为队列始终按 seq 升序从头扫。现在跳过它，让后面的先走（见审查 R-13）。
                    // 注意仍然不出队 —— 数据不丢，下一轮回合还会再试。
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
                    // 传输断了就停手，不要在同一次循环里反复撞墙。
                    Log.i(TAG, "stop draining: ${result.reason}")
                    break
                }
            }
        }
        // 队列里还剩多少条没落地 —— 界面据此显示「还有 N 条待发送」。
        // 一条被对端**永久拒绝**的消息会一直留在这里，是「收得到短信、验证码却永远不同步」
        // 这类问题在界面上唯一的可见信号（见审查 R-13）。
        publishPending(queue.size - delivered)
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
            )
        )
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            // 用自带的单色图标：系统内置图标在部分 ROM 上会显示成空白方块（见审查 R-24）。
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    /** 把服务状态写进 [PREFS_NAME]，供界面读取真实状态（见审查 R-19）。 */
    private fun publishState(state: String) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STATE, state)
            .apply()
    }

    /** 传输连通性同样发布出去，界面才能区分「服务在跑」与「真的连上了」。 */
    private fun publishTransport(open: Boolean) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TRANSPORT_OPEN, open)
            .apply()
    }

    /** 待发送条数。长期不归零就是「有消息卡住了」的可见信号（见审查 R-13）。 */
    private fun publishPending(count: Int) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_PENDING, count)
            .apply()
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
        /** 与通知监听来源、界面共用同一份 TAG，避免三处各写一个 `"WinPing"`（见审查 R-25）。 */
        private const val TAG = ProtocolDefaults.LOG_TAG

        const val PREFS_NAME = "winping"
        const val KEY_DEVICE_ID = "deviceId"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_PAIRING_KEY = "pairingKey"

        /** 服务状态，由服务发布、由界面读取（见审查 R-19）。 */
        const val KEY_STATE = "serviceState"
        const val STATE_RUNNING = "running"
        const val STATE_STOPPED = "stopped"

        /** 传输是否已连上，同样由服务发布。 */
        const val KEY_TRANSPORT_OPEN = "transportOpen"

        /** 队列里还没落地的条数，同样由服务发布。 */
        const val KEY_PENDING = "pendingCount"

        /** 默认连回本机；端口与路径与桌面端共用 [ProtocolDefaults]，不重复硬编码。 */
        val DEFAULT_ENDPOINT: String = ProtocolDefaults.DEFAULT_ENDPOINT

        private const val CHANNEL_ID = "winping_sync"
        private const val NOTIFICATION_ID = 1

        private const val INITIAL_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 60_000L

        /** 连续被拒超过这个次数就在日志里点名，便于发现「一条毒消息」。 */
        private const val MAX_REJECT_ATTEMPTS = 3
    }
}
