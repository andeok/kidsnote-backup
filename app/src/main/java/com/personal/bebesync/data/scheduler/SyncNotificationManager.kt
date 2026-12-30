package com.personal.bebesync.data.scheduler

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.personal.bebesync.MainActivity
import com.personal.bebesync.R

class SyncNotificationManager(
    private val context: Context,
) {
    init {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                PROGRESS_CHANNEL_ID,
                "백업 진행",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        manager.createNotificationChannel(
            NotificationChannel(
                ALERT_CHANNEL_ID,
                "백업 알림",
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    fun createProgressNotification(contentText: String, current: Int, total: Int): Notification {
        val builder = baseBuilder(PROGRESS_CHANNEL_ID)
            .setContentTitle("백업 진행 중")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        if (total > 0) {
            builder.setProgress(total, current.coerceIn(0, total), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    fun notifySessionExpired() {
        val notification = baseBuilder(ALERT_CHANNEL_ID)
            .setContentTitle("백업 알림")
            .setContentText("키즈노트 세션이 만료되었습니다. 앱에서 다시 로그인해 주세요.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "키즈노트 세션이 만료되었습니다. 앱에서 다시 로그인해 주세요."
            ))
            .setAutoCancel(true)
            .build()
        showSafely(ALERT_NOTIFICATION_ID, notification)
    }

    fun notifyLowStorage(minFreeSpaceMb: Int) {
        val message = "기기 잔여 용량이 설정된 임계치 미만이어서 자동 백업을 안전하게 중단했습니다."
        val notification = baseBuilder(ALERT_CHANNEL_ID)
            .setContentTitle("용량 보호 (${minFreeSpaceMb}MB)")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
        showSafely(LOW_STORAGE_NOTIFICATION_ID, notification)
    }

    private fun baseBuilder(channelId: String): NotificationCompat.Builder {
        return NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(contentIntent())
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
    }

    private fun contentIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun showSafely(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (_: SecurityException) {
            // Notification permission can be revoked between the check and notify.
        }
    }

    companion object {
        const val PROGRESS_CHANNEL_ID = "bebesync_sync_progress"
        const val ALERT_CHANNEL_ID = "bebesync_sync_alerts"
        const val PROGRESS_NOTIFICATION_ID = 4101
        const val ALERT_NOTIFICATION_ID = 4102
        const val LOW_STORAGE_NOTIFICATION_ID = 4103
    }
}
