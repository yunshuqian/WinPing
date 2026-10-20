package io.winping.android.source

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import io.winping.core.RawSms
import io.winping.core.SmsSource

/**
 * 入站适配器之二：观察收件箱变更，兜底不派发 `SMS_RECEIVED` 的 ROM。
 * 与 [SmsBroadcastSource] 可能重复上报，由 core 的 Deduplicator 收敛；只报基线后新增，不回放历史。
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
                        ),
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
