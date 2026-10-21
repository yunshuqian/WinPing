package io.winping.android.source

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.HandlerThread
import android.provider.Telephony
import android.util.Log
import io.winping.android.SyncService
import io.winping.core.ProtocolDefaults
import io.winping.core.RawSms
import io.winping.core.SmsSource

/**
 * 入站适配器之二：观察收件箱变更，兜底不派发 `SMS_RECEIVED` 的 ROM；与广播源重复的上报由 Deduplicator 收敛。
 * 查询与回调必须留在专用 HandlerThread：主线程查询会触发 StrictMode 磁盘读告警甚至 ANR；READ_SMS 缺失时停用本来源。
 */
class InboxPollSource(private val context: Context) : SmsSource {

    override val name: String = "inbox-observer"

    @Volatile
    private var observer: ContentObserver? = null

    @Volatile
    private var thread: HandlerThread? = null

    /** start/stop 可能来自主线程，回调在 worker 线程，用 volatile + generation 防止旧线程复活。 */
    @Volatile
    private var running = false

    @Volatile
    private var generation = 0

    /** 已消费的最大 _ID，跨进程重启持久化（见类注释）。 */
    private var baseline: Long = NO_BASELINE

    override fun start(onMessage: (RawSms) -> Unit) {
        if (running) return
        running = true
        val gen = ++generation

        val worker = HandlerThread("winping-inbox").apply { start() }
        thread = worker
        val handler = Handler(worker.looper)

        handler.post {
            if (!running || gen != generation) {
                worker.quitSafely()
                return@post
            }

            // 基线从盘上恢复，缺失（首次安装）按 0 起步，历史回放由新鲜度窗口挡住。
            baseline = prefs().getLong(KEY_BASELINE, NO_BASELINE)

            val registered = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    if (running && gen == generation) drain(onMessage)
                }
            }
            // 观察 content://sms 全树而非仅 inbox：部分 ROM 把新短信插进 raw/其它路径，只盯 inbox 会漏事件。
            val registeredOk = runCatching {
                context.contentResolver.registerContentObserver(
                    Telephony.Sms.CONTENT_URI,
                    true,
                    registered,
                )
            }.onFailure { Log.w(TAG, "inbox observer registration failed: ${it.message}") }
                .isSuccess

            // stop() 可能在注册完成前发生，这里补一次注销，避免观察者悬挂。
            if (!registeredOk) {
                running = false
            }
            if (!registeredOk || !running || gen != generation) {
                runCatching { context.contentResolver.unregisterContentObserver(registered) }
                worker.quitSafely()
                return@post
            }
            observer = registered

            // 先注册观察者再补收：补收查询覆盖到此刻，中间到达的短信不会漏。
            drain(onMessage)
        }
    }

    override fun stop() {
        running = false
        generation++
        observer?.let { runCatching { context.contentResolver.unregisterContentObserver(it) } }
        observer = null
        thread?.quitSafely()
        thread = null
    }

    private fun drain(onMessage: (RawSms) -> Unit) {
        try {
            querySinceBaseline(onMessage)
        } catch (e: SecurityException) {
            // 运行中被撤权：停掉观察，避免每次变更都在同一线程再抛一次。
            Log.w(TAG, "inbox read denied, stop watching: ${e.message}")
            stop()
        } catch (e: Exception) {
            Log.w(TAG, "inbox read failed: ${e.message}")
        }
    }

    private fun querySinceBaseline(onMessage: (RawSms) -> Unit) {
        val freshCutoff = System.currentTimeMillis() - FRESH_WINDOW_MS
        var advanced = false
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
        )
        context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            projection,
            "${Telephony.Sms._ID} > ?",
            arrayOf(baseline.toString()),
            "${Telephony.Sms._ID} ASC",
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val body = cursor.getString(2)
                val receivedAt = cursor.getLong(3)
                // 只放行新鲜短信，过期码无需补收；但基线照常推进，下次不再重扫。
                if (!body.isNullOrEmpty() && receivedAt >= freshCutoff) {
                    onMessage(
                        RawSms(
                            from = cursor.getString(1).orEmpty(),
                            body = body,
                            receivedAt = receivedAt,
                        ),
                    )
                }
                if (id > baseline) {
                    baseline = id
                    advanced = true
                }
            }
        }
        if (advanced) prefs().edit().putLong(KEY_BASELINE, baseline).apply()
    }

    private fun prefs() =
        context.getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)

    private companion object {
        const val TAG = ProtocolDefaults.LOG_TAG
        const val NO_BASELINE = 0L

        /** 已消费 _ID 的落盘键；只增不减，升级/停机窗口的短信靠它补收。 */
        const val KEY_BASELINE = "inboxBaseline"
    }
}

/**
 * 采集新鲜度窗口：启动补收 / 通知重放只放行该窗口内的消息，更老的按「过期码无需补收」丢弃。
 * 与 SyncService 的判重窗口同值：通知监听重放的消息必落在判重窗口内，跨来源不会重复落地。
 */
internal const val FRESH_WINDOW_MS = 30 * 60_000L
