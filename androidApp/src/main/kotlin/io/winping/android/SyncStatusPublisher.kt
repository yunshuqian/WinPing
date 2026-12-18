package io.winping.android

import android.content.Context

internal class SyncStatusPublisher(private val context: Context) {

    fun publishState(state: String) {
        val prefs = context.getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getString(SyncService.KEY_STATE, null) == state) return
        prefs.edit().putString(SyncService.KEY_STATE, state).apply()
    }

    fun publishTransport(open: Boolean) {
        val prefs = context.getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(SyncService.KEY_TRANSPORT_OPEN, false) == open) return
        prefs.edit().putBoolean(SyncService.KEY_TRANSPORT_OPEN, open).apply()
    }

    fun publishPending(count: Int) {
        val prefs = context.getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getInt(SyncService.KEY_PENDING, 0) == count) return
        prefs.edit().putInt(SyncService.KEY_PENDING, count).apply()
    }

    fun publishFailures(count: Int, reason: String) {
        val prefs = context.getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getInt(SyncService.KEY_FAILED, 0) == count &&
            prefs.getString(SyncService.KEY_FAILURE_REASON, "") == reason
        ) {
            return
        }
        prefs.edit()
            .putInt(SyncService.KEY_FAILED, count)
            .putString(SyncService.KEY_FAILURE_REASON, reason)
            .apply()
    }

    fun publishLastSynced(atMillis: Long) {
        context.getSharedPreferences(SyncService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(SyncService.KEY_LAST_SYNCED, atMillis)
            .apply()
    }
}
