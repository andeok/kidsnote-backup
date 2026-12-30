package com.personal.bebesync.data.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.personal.bebesync.data.settings.UserSettings
import com.personal.bebesync.domain.engine.ScheduleCalculator

class AutoBackupScheduler(
    private val context: Context,
    private val workManager: WorkManager? = null,
) {
    private val alarmManager by lazy { context.getSystemService(AlarmManager::class.java) }
    private val workManagerInstance by lazy { workManager ?: WorkManager.getInstance(context) }
    private val pendingIntent by lazy { createPendingIntent() }

    fun scheduleNext(
        settings: UserSettings,
        nowMillis: Long = System.currentTimeMillis(),
    ): Long? {
        if (!settings.autoBackupEnabled || settings.autoBackupDays.isEmpty()) {
            cancel()
            return null
        }
        val triggerAtMillis = ScheduleCalculator.computeNextTriggerMillis(
            nowMillis = nowMillis,
            selectedIsoDays = settings.autoBackupDays,
            hour = settings.autoBackupHour,
            minute = settings.autoBackupMinute,
        ) ?: run {
            cancel()
            return null
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val canScheduleExact = try {
                alarmManager.canScheduleExactAlarms()
            } catch (_: SecurityException) {
                false
            }
            try {
                if (canScheduleExact) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAtMillis,
                        pendingIntent,
                    )
                } else {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAtMillis,
                        pendingIntent,
                    )
                }
            } catch (_: SecurityException) {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent,
                )
            }
        } else {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis,
                pendingIntent,
            )
        }
        return triggerAtMillis
    }

    fun cancel() {
        alarmManager.cancel(pendingIntent)
        try {
            workManagerInstance.cancelUniqueWork(AUTO_BACKUP_WORK_NAME)
        } catch (_: IllegalStateException) {
            // WorkManager may not be initialized yet during early application startup.
        }
    }

    fun enqueueImmediateAutoWork(settings: UserSettings) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(
                if (settings.requireWifi) NetworkType.UNMETERED else NetworkType.CONNECTED
            )
            .setRequiresCharging(settings.requireCharging)
            .build()
        val request = OneTimeWorkRequestBuilder<AutoBackupWorker>()
            .setConstraints(constraints)
            .build()
        workManagerInstance.enqueueUniqueWork(
            AUTO_BACKUP_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    private fun createPendingIntent(): PendingIntent {
        val intent = Intent(context, AutoBackupAlarmReceiver::class.java)
            .setAction(AutoBackupAlarmReceiver.ACTION_AUTO_BACKUP)
        return PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val AUTO_BACKUP_WORK_NAME = "auto_backup"
        private const val ALARM_REQUEST_CODE = 7301
    }
}
