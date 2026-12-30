package com.personal.bebesync.data.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.personal.bebesync.BebeSyncApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED
        ) {
            return
        }
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as BebeSyncApp
                val settings = app.container.settingsRepository.currentSettings()
                app.container.autoBackupScheduler.scheduleNext(settings)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
