package io.winping.android.source

import android.app.Notification
import android.content.Context
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import io.winping.core.ProtocolDefaults
import io.winping.core.RawSms
import io.winping.core.SmsSource

/**
 * 入站适配器之三：读默认短信应用的通知正文，兜底广播与收件箱都拿不到的 ROM（如 Flyme）。
 * 事件由 [WinPingNotificationListener] 转入；无消费者时先缓存，等 [start] 补投。
 */
class NotificationSmsSource(private val context: Context) : SmsSource {

    override val name: String = "notification-listener"

    override fun start(onMessage: (RawSms) -> Unit) {
        smsPackage = Telephony.Sms.getDefaultSmsPackage(context).orEmpty()

        // 重入保护：重复 start 只刷新包名（审查 R-18②）。
        if (relay != null) return

        relay = onMessage
        drainBuffered(onMessage)
    }

    override fun stop() {
        relay = null
    }

    internal companion object {

        /** 与前台服务、传输共用 TAG（审查 R-25）。 */
        private const val TAG = ProtocolDefaults.LOG_TAG

        /** 无消费者时的缓冲上限。够顶到前台服务起来即可，不做持久化。 */
        private const val BUFFER_CAPACITY = 32

        @Volatile private var smsPackage: String = ""

        @Volatile private var relay: ((RawSms) -> Unit)? = null

        private val buffered = ArrayDeque<RawSms>()
        private val bufferLock = Any()

        /** 由 [WinPingNotificationListener.onListenerConnected] 调用。 */
        fun onListenerConnected(defaultSmsPackage: String) {
            if (defaultSmsPackage.isNotBlank()) smsPackage = defaultSmsPackage
            Log.i(TAG, "notification listener connected (pkg=$smsPackage)")
        }

        fun onListenerDisconnected() {
            Log.i(TAG, "notification listener disconnected")
        }

        private fun drainBuffered(consumer: (RawSms) -> Unit) {
            val pending = synchronized(bufferLock) {
                buffered.toList().also { buffered.clear() }
            }
            if (pending.isEmpty()) return
            Log.i(TAG, "sms notification buffer flushed: ${pending.size} 条待补投")
            pending.forEach(consumer)
        }

        /** 由 [WinPingNotificationListener] 调用。 */
        fun dispatch(sbn: StatusBarNotification) {
            if (sbn.packageName != smsPackage) return
            // 群组摘要（「您有 3 条新消息」）与常驻通知不是单条短信：入队会给历史塞噪声，还可能提取出伪验证码。
            if (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 || sbn.isOngoing) {
                Log.i(TAG, "sms notification dropped: summary/ongoing")
                return
            }

            // 按新鲜度挡 stale：onListenerConnected 会重放存量通知，用「连上时刻」当界会把断连期间的验证码永久吞掉。
            // 与 SyncService 判重窗口同值，重放已上报过的会被 Deduplicator 收敛。
            if (sbn.postTime < System.currentTimeMillis() - FRESH_WINDOW_MS) {
                Log.i(TAG, "sms notification dropped: stale")
                return
            }

            val extras = sbn.notification.extras
            val body = sequenceOf(
                extras.getCharSequence(Notification.EXTRA_BIG_TEXT),
                extras.getCharSequence(Notification.EXTRA_TEXT),
            ).mapNotNull { it?.toString() }.firstOrNull { it.isNotBlank() }
            if (body == null) {
                Log.i(TAG, "sms notification dropped: empty text")
                return
            }

            val raw = RawSms(
                from = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
                body = body,
                receivedAt = sbn.postTime,
            )

            val consumer = relay
            if (consumer == null) {
                // 无消费者时不直接丢，缓存起来等 start() 补投（审查 R-18③）。
                synchronized(bufferLock) {
                    while (buffered.size >= BUFFER_CAPACITY) buffered.removeFirst()
                    buffered.addLast(raw)
                    Log.i(TAG, "sms notification buffered: no consumer yet (${buffered.size}/$BUFFER_CAPACITY)")
                }
                return
            }
            Log.i(TAG, "sms notification accepted")
            consumer(raw)
        }
    }
}

/** 系统绑定的通知监听服务，把通知原样转给 [NotificationSmsSource]。 */
class WinPingNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        NotificationSmsSource.onListenerConnected(
            Telephony.Sms.getDefaultSmsPackage(this).orEmpty(),
        )
    }

    override fun onListenerDisconnected() {
        NotificationSmsSource.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        NotificationSmsSource.dispatch(sbn)
    }
}
