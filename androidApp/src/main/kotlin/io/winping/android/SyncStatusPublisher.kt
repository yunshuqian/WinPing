package io.winping.android

import android.content.Context

/** 同步状态写回 prefs：服务发布、界面读取（审查 R-19）；值没变不落盘。 */
internal class SyncStatusPublisher(private val context: Context) {

    /** 写入服务状态供界面读取；值没变不落盘，避免空闲期反复写闪存。 */
    fun publishState(state: String) {
        val prefs = context.getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getString(SyncService.KEY_STATE, null) == state) return
        prefs.edit().putString(SyncService.KEY_STATE, state).apply()
    }

    /** 发布传输连通性，界面才能区分「服务在跑」与「真连上」。 */
    fun publishTransport(open: Boolean) {
        val prefs = context.getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(SyncService.KEY_TRANSPORT_OPEN, false) == open) return
        prefs.edit().putBoolean(SyncService.KEY_TRANSPORT_OPEN, open).apply()
    }

    /** 待发送条数。长期不归零就是「有消息卡住了」的可见信号（审查 R-13）。 */
    fun publishPending(count: Int) {
        val prefs = context.getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getInt(SyncService.KEY_PENDING, 0) == count) return
        prefs.edit().putInt(SyncService.KEY_PENDING, count).apply()
    }

    /** 发布最近一次成功送达时刻，给用户「真的同步过」的凭证。 */
    fun publishLastSynced(atMillis: Long) {
        context.getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(SyncService.KEY_LAST_SYNCED, atMillis)
            .apply()
    }
}
