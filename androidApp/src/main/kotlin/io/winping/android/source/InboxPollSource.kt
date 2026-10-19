package io.winping.android.source

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import io.winping.core.RawSms
import io.winping.core.SmsSource

/**
 * 入站适配器之二：观察收件箱变更。
 *
 * 不少国产 ROM 不把 `SMS_RECEIVED` 派发给非默认短信应用，这条路径负责兜底。
 * 它和 [SmsBroadcastSource] 很可能对同一条短信各报一次，由 `core` 里的
 * [io.winping.core.Deduplicator] 统一收敛，适配器之间不需要互相知道对方。
 *
 * 冷启动时先记录当前最大 `_id` 作为基线，不回放历史短信；
 * 之后只上报基线之后新增的条目。
 */
class InboxPollSource(private val context: Context) : SmsSource {

    override val name: String = "inbox-observer"

    private var observer: ContentObserver? = null
    private var baseline: Long = NO_BASELINE

    override fun start(onMessage: (RawSms) -> Unit) {
        if (observer != null) return
        baseline = queryMaxId()

        val registered = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                drain(onMessage)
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

    private fun drain(onMessage: (RawSms) -> Unit) {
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
                        )
                    )
                }
                if (id > baseline) baseline = id
            }
        }
    }

    private fun queryMaxId(): Long {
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
        return max
    }

    private companion object {
        const val NO_BASELINE = 0L
    }
}
