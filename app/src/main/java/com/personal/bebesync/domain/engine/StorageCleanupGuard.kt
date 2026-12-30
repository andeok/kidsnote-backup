package com.personal.bebesync.domain.engine

import com.personal.bebesync.data.destination.BackupDestination
import com.personal.bebesync.data.destination.DestinationType
import com.personal.bebesync.data.local.SyncStatus

object StorageCleanupGuard {
    private const val MILLIS_PER_DAY = 86_400_000L

    fun hasSufficientFreeSpace(freeSpaceBytes: Long, minFreeSpaceBytes: Long): Boolean {
        if (freeSpaceBytes < 0L || minFreeSpaceBytes < 0L) return false
        return freeSpaceBytes >= minFreeSpaceBytes
    }

    fun canCleanupLocalV1(
        item: StoredSyncItem,
        autoCleanupEnabled: Boolean,
        retentionDays: Int,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!autoCleanupEnabled || retentionDays <= 0) return false
        if (item.localStatus != SyncStatus.DONE) return false
        if (item.localDeletedAtMillis != null) return false
        if (item.localUri.isNullOrBlank()) return false
        val downloadedAt = item.downloadedAtMillis ?: item.updatedAtMillis
        val retentionMillis = retentionDays.toLong() * MILLIS_PER_DAY
        return nowMillis - downloadedAt >= retentionMillis
    }

    fun canSafelyDeleteLocal(
        item: StoredSyncItem,
        enabledCloudDestinations: List<BackupDestination>,
        retentionDays: Int,
        freeSpaceBytes: Long,
        thresholdBytes: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean {
        if (retentionDays <= 0 || freeSpaceBytes < 0L || thresholdBytes <= 0L) return false

        val cloudDestinations = enabledCloudDestinations.filter { it.isCloudDestination }
        if (cloudDestinations.isEmpty()) return false
        val allCloudDone = cloudDestinations.all { destination ->
            when (destination.destinationType) {
                DestinationType.MYBOX -> item.myboxStatus == SyncStatus.DONE
                DestinationType.GOOGLE_DRIVE -> item.gdriveStatus == SyncStatus.DONE
                DestinationType.LOCAL_GALLERY -> false
            }
        }
        if (!allCloudDone) return false
        if (item.localStatus != SyncStatus.DONE) return false
        if (item.localDeletedAtMillis != null) return false

        val retentionMillis = retentionDays.toLong() * MILLIS_PER_DAY
        if (nowMillis - item.updatedAtMillis < retentionMillis) return false
        if (freeSpaceBytes >= thresholdBytes) return false
        return true
    }
}
