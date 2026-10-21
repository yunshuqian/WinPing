package io.winping.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat

/** 前台常驻通知：渠道创建与通知拼装（审查 R-35）。 */
internal object SyncNotifications {

    const val NOTIFICATION_ID = 1

    private const val CHANNEL_ID = "winping_sync"

    /** 渠道只建一次；API 26 以下没有渠道概念。 */
    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.channel_sync),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    fun build(context: Context): Notification = NotificationCompat.Builder(context, CHANNEL_ID)
        // 用自带单色图标：系统图标在部分 ROM 上会显示成空白方块（审查 R-24）。
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(context.getString(R.string.notif_title))
        .setContentText(context.getString(R.string.notif_text))
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()
}
