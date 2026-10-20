package io.winping.android.source

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import io.winping.android.SyncService
import io.winping.core.RawSms
import io.winping.core.SmsSource

/**
 * 入站适配器之二：观察收件箱变更，兜底不派发 `SMS_RECEIVED` 的 ROM。
 * 启动时补拉漏收消息：服务停止/升级期间收到的短信不会永久丢失。
 * 与广播、通知可能重复上报，由 core 的 Deduplicator 收敛；只报基线之后的新增，不回放历史。
 */
class InboxPollSource(private val context: Context) : SmsSource {

    override val name: String = "inbox-observer"

    private var observer: ContentObserver? = null

    private val prefs by lazy {
        context.getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)
    }

    /** 已处理的最大收件箱 `_id`，跨进程保留；0 表示还没处理过。 */
    private var baseline: Long = 0L

    override fun start(onMessage: (RawSms) -> Unit) {
        if (observer != null) return
        baseline = prefs.getLong(KEY_BASELINE_ID, 0L)

        // 先补拉再注册观察者：两者之间落库的短信会因 `_id > baseline` 被观察者接上，不会漏。
        catchUp(onMessage)

        val registered = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                drain(onMessage, sinceMillis = 0L)
            }
        }
        context.contentResolver.registerContentObserver(
            Telephony.Sms.Inbox.CONTENT_URI,
            true,
            registered,
        )
        observer = registered
    }

    override fun stop() {
        observer?.let { runCatching { context.contentResolver.unregisterContentObserver(it) } }
        observer = null
    }

    /** 启动补拉只回看 [CATCH_UP_WINDOW_MS]，避免首次安装把陈年旧码倒进剪贴板。 */
    private fun catchUp(onMessage: (RawSms) -> Unit) {
        drain(onMessage, sinceMillis = System.currentTimeMillis() - CATCH_UP_WINDOW_MS)
    }

    private fun drain(onMessage: (RawSms) -> Unit, sinceMillis: Long) {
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
                val from = cursor.getString(1).orEmpty()
                val body = cursor.getString(2)
                val receivedAt = cursor.getLong(3)

                // 先推进基线再上报：正文为空的行也要推进，否则每次启动都会重新扫到它。
                if (id > baseline) {
                    baseline = id
                    prefs.edit().putLong(KEY_BASELINE_ID, baseline).apply()
                }

                if (body.isNullOrEmpty()) continue
                if (sinceMillis > 0 && receivedAt < sinceMillis) continue
                onMessage(RawSms(from = from, body = body, receivedAt = receivedAt))
            }
        }
    }

    private companion object {
        /** 首次安装/升级后最多补拉一天的短信：更早的验证码已经没有使用价值。 */
        const val CATCH_UP_WINDOW_MS = 24 * 60 * 60 * 1000L

        const val KEY_BASELINE_ID = "inboxBaselineId"
    }
}
