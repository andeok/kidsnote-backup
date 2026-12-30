package com.personal.bebesync.data.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.personal.bebesync.BebeSyncApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class AutoBackupAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as BebeSyncApp
                val scheduler = app.container.autoBackupScheduler
                val settings = app.container.settingsRepository.currentSettings()
                if (settings.autoBackupEnabled) {
                    scheduler.enqueueImmediateAutoWork(settings)
                }
                scheduler.scheduleNext(settings)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_AUTO_BACKUP = "com.personal.bebesync.action.AUTO_BACKUP"
    }
}
