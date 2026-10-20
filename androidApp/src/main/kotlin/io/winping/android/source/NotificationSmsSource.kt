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
 * 入站适配器之三：读默认短信应用的通知。
 *
 * 实测 MEIZU Flyme 这类 ROM 两条路都断：既不把 `SMS_RECEIVED` 派发给非默认短信应用
 * （换成了私有的 `ONLY_FORWARD_SMS_RECEIVED`），也不把短信写进共享的 `content://sms`
 * ——所以 [SmsBroadcastSource] 与 [InboxPollSource] 都拿不到。
 * 但验证码会完整出现在短信应用的通知里，这里从通知文本取正文。
 *
 * 事件由 [WinPingNotificationListener] 转进来；没挂消费者时先缓存，等 [start] 时补投。
 */
class NotificationSmsSource(private val context: Context) : SmsSource {

    override val name: String = "notification-listener"

    override fun start(onMessage: (RawSms) -> Unit) {
        // 只刷新包名，**绝不重置时间窗**。
        // `onStartCommand` 每次「保存并启动」都会重跑 startSources()，老实现每次都把起点刷成 now，
        // 恰好在那一刻发布的新通知会被 `postTime < startedAt` 判成 stale 丢掉（见审查 R-18②）。
        smsPackage = Telephony.Sms.getDefaultSmsPackage(context).orEmpty()

        // 重入保护：与另外两个来源一致，重复 start 只刷新包名（见审查 R-18②）。
        if (relay != null) return

        relay = onMessage
        drainBuffered(onMessage)
    }

    override fun stop() {
        relay = null
    }

    internal companion object {

        /** 与前台服务、传输共用同一份 TAG（见审查 R-25）。 */
        private const val TAG = ProtocolDefaults.LOG_TAG

        /** 无消费者时的缓冲上限。够顶到前台服务起来即可，不做持久化。 */
        private const val BUFFER_CAPACITY = 32

        @Volatile private var smsPackage: String = ""

        /**
         * 时间窗起点 = **通知监听器连上的时刻**，而不是来源开始消费的时刻。
         *
         * `onListenerConnected` 时系统会把存量通知重放一遍，重放的都是旧 `postTime`，必须挡掉；
         * 以监听器连上的时刻为界，这个判定就与「前台服务何时启动」解耦了（见审查 R-18②）。
         */
        @Volatile private var windowStart: Long = 0

        @Volatile private var relay: ((RawSms) -> Unit)? = null

        private val buffered = ArrayDeque<RawSms>()
        private val bufferLock = Any()

        /** 由 [WinPingNotificationListener.onListenerConnected] 调用。 */
        fun onListenerConnected(defaultSmsPackage: String) {
            if (defaultSmsPackage.isNotBlank()) smsPackage = defaultSmsPackage
            windowStart = System.currentTimeMillis()
            Log.i(TAG, "notification listener connected (pkg=$smsPackage), replay window starts now")
        }

        fun onListenerDisconnected() {
            // 时间窗**不清零**：清零会让「断开期间到达、随后被重放」的通知又变成新鲜消息。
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
            // 非短信应用的通知直接放过，连日志都不打，免得刷屏
            if (sbn.packageName != smsPackage) return

            if (sbn.postTime < windowStart) {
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
                // 前台服务没在跑（被系统回收 / 用户还没点启动）时不要直接丢：
                // 缓存起来等 start() 补投，日志用独立字样与其它两种丢弃区分开（见审查 R-18③）。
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

/**
 * 系统绑定的通知监听服务，只做一件事：把通知原样转给 [NotificationSmsSource]。
 */
class WinPingNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        NotificationSmsSource.onListenerConnected(
            Telephony.Sms.getDefaultSmsPackage(this).orEmpty()
        )
    }

    override fun onListenerDisconnected() {
        NotificationSmsSource.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        NotificationSmsSource.dispatch(sbn)
    }
}
