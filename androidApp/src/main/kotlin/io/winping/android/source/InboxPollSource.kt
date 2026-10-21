package io.winping.android.source

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.HandlerThread
import android.provider.Telephony
import android.util.Log
import io.winping.core.ProtocolDefaults
import io.winping.core.RawSms
import io.winping.core.SmsSource

/**
 * 入站适配器之二：观察收件箱变更，兜底不派发 `SMS_RECEIVED` 的 ROM。
 * 与 [SmsBroadcastSource] 可能重复上报，由 core 的 Deduplicator 收敛；只报基线后新增，不回放历史。
 *
 * 查询、注册与回调全部落在专用 HandlerThread：ContentResolver 查询属于磁盘读，
 * 放主线程会触发 StrictMode 磁盘读告警，收件箱大时还可能 ANR（审查 R-43）。
 * READ_SMS 缺失时读取会抛 SecurityException，必须就地停用本来源，不能让异常冒到进程（审查 R-41）。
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

            val maxId = queryMaxId()
            if (maxId == null) {
                // 基线读不到就别占着 running，否则下一次 start() 会直接返回、永远不再重试。
                running = false
                worker.quitSafely()
                return@post
            }
            baseline = maxId

            val registered = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    if (running && gen == generation) drain(onMessage)
                }
            }
            val registeredOk = runCatching {
                context.contentResolver.registerContentObserver(
                    Telephony.Sms.Inbox.CONTENT_URI,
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
            "${Telephony.Sms.DATE} ASC",
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val body = cursor.getString(2)
                if (!body.isNullOrEmpty()) {
                    onMessage(
                        RawSms(
                            from = cursor.getString(1).orEmpty(),
                            body = body,
                            receivedAt = cursor.getLong(3),
                        ),
                    )
                }
                if (id > baseline) baseline = id
            }
        }
    }

    /** 读不到基线时返回 null：调用方据此放弃注册，而不是带着未知基线继续跑。 */
    private fun queryMaxId(): Long? = try {
        var max = NO_BASELINE
        context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf("MAX(${Telephony.Sms._ID})"),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) max = cursor.getLong(0)
        }
        max
    } catch (e: Exception) {
        Log.w(TAG, "inbox baseline query failed: ${e.message}")
        null
    }

    private companion object {
        const val TAG = ProtocolDefaults.LOG_TAG
        const val NO_BASELINE = 0L
    }
}
