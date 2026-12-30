package com.personal.bebesync.data.scheduler

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.personal.bebesync.BebeSyncApp
import com.personal.bebesync.domain.model.SyncMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class AutoBackupWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val container = try {
            (applicationContext as BebeSyncApp).container
        } catch (_: Exception) {
            return Result.retry()
        }
        try {
            val settings = container.settingsRepository.currentSettings()
            startForegroundSafely(container)
            val summary = container.syncOrchestrator.runSync(
                filter = settings.toSyncFilter(),
                mode = SyncMode.AutoIncremental(
                    lastSuccessAtMillis = settings.lastAutoSyncSuccessAtMillis,
                    fallbackStartDateMillis = settings.startDateMillis,
                    lookbackDays = 4,
                ),
                minFreeSpaceBytes = settings.minFreeSpaceMb.toLong() * 1024L * 1024L,
            )
            when {
                summary.sessionExpired -> {
                    container.syncNotificationManager.notifySessionExpired()
                    return Result.failure()
                }
                summary.stoppedDueToLowStorage -> {
                    container.syncNotificationManager.notifyLowStorage(settings.minFreeSpaceMb)
                    return Result.success()
                }
                summary.failedCount == 0 -> {
                    container.settingsRepository.updateLastAutoSyncSuccessAt(summary.completedAtMillis)
                    if (settings.autoCleanupEnabled) {
                        container.localFileCleaner.cleanupExpiredFiles(
                            autoCleanupEnabled = true,
                            retentionDays = settings.autoCleanupDays,
                        )
                    }
                    return Result.success()
                }
                else -> return Result.retry()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return Result.retry()
        } finally {
            withContext(NonCancellable) {
                try {
                    container.autoBackupScheduler.scheduleNext(
                        container.settingsRepository.currentSettings()
                    )
                } catch (_: Exception) {
                    // A later boot/time/settings change will retry schedule registration.
                }
            }
        }
    }

    private suspend fun startForegroundSafely(container: com.personal.bebesync.AppContainer) {
        try {
            val notification = container.syncNotificationManager.createProgressNotification(
                contentText = "자동 백업을 준비하고 있습니다",
                current = 0,
                total = 0,
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val info = ForegroundInfo(
                    SyncNotificationManager.PROGRESS_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setForegroundAllowingStartFailure(info)
                } else {
                    setForeground(info)
                }
            } else {
                setForeground(
                    ForegroundInfo(SyncNotificationManager.PROGRESS_NOTIFICATION_ID, notification)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Background execution remains available when foreground start is not allowed.
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun setForegroundAllowingStartFailure(info: ForegroundInfo) {
        try {
            setForeground(info)
        } catch (_: ForegroundServiceStartNotAllowedException) {
            // Android 12+ can reject foreground start while the app is in the background.
        } catch (_: SecurityException) {
            // Keep the worker alive if foreground permission was revoked.
        }
    }
}
