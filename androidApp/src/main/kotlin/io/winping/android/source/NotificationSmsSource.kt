package io.winping.android.source

import android.app.Notification
import android.content.Context
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import io.winping.core.RawSms
import io.winping.core.SmsSource

/**
 * 入站适配器之三：读默认短信应用的通知。
 *
 * 实测 MEIZU Flyme 这类 ROM 两条路都断：既不把 `SMS_RECEIVED` 派发给非默认短信应用
 * （换成了私有的 `ONLY_FORWARD_SMS_RECEIVED`），也不把短信写进共享的 `content://sms`
 * ——所以 [SmsBroadcastSource] 与 [InboxPollSource] 都拿不到。
 * 但验证码会完整出现在短信应用的通知里，这里从通知文本取正文。
 *
 * 事件由 [WinPingNotificationListener] 转进来；没挂消费者时直接丢弃。
 */
class NotificationSmsSource(private val context: Context) : SmsSource {

    override val name: String = "notification-listener"

    override fun start(onMessage: (RawSms) -> Unit) {
        startedAt = System.currentTimeMillis()
        // 只认默认短信应用的通知，包名在运行时解析，不写死具体 ROM 的包名
        smsPackage = Telephony.Sms.getDefaultSmsPackage(context).orEmpty()
        relay = onMessage
    }

    override fun stop() {
        relay = null
    }

    internal companion object {

        // 统一用 "WinPing"：release 包会被 R8 抹掉 Log.d，所以诊断信息一律 Log.i
        private const val TAG = "WinPing"

        @Volatile private var smsPackage: String = ""
        @Volatile private var startedAt: Long = 0
        @Volatile private var relay: ((RawSms) -> Unit)? = null

        /** 由 [WinPingNotificationListener] 调用。 */
        fun dispatch(sbn: StatusBarNotification) {
            // 非短信应用的通知直接放过，连日志都不打，免得刷屏
            if (sbn.packageName != smsPackage) return

            Log.i(TAG, "sms notification: postTime=${sbn.postTime} startedAt=$startedAt")
            val consumer = relay
            if (consumer == null) {
                Log.i(TAG, "sms notification ignored: no consumer")
                return
            }
            // 刚连上时系统会把存量通知重放一遍，按发布时间挡掉，避免把旧验证码再发一次
            if (sbn.postTime < startedAt) {
                Log.i(TAG, "sms notification ignored: stale")
                return
            }

            val extras = sbn.notification.extras
            val body = sequenceOf(
                extras.getCharSequence(Notification.EXTRA_BIG_TEXT),
                extras.getCharSequence(Notification.EXTRA_TEXT),
            ).mapNotNull { it?.toString() }.firstOrNull { it.isNotBlank() }
            if (body == null) {
                Log.i(TAG, "sms notification ignored: no text")
                return
            }
            Log.i(TAG, "sms notification accepted")

            consumer(
                RawSms(
                    from = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
                    body = body,
                    receivedAt = sbn.postTime,
                )
            )
        }
    }
}

/**
 * 系统绑定的通知监听服务，只做一件事：把通知原样转给 [NotificationSmsSource]。
 */
class WinPingNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        Log.i("WinPing", "notification listener connected (pkg=${Telephony.Sms.getDefaultSmsPackage(this)})")
    }

    override fun onListenerDisconnected() {
        Log.i("WinPing", "notification listener disconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        NotificationSmsSource.dispatch(sbn)
    }
}
