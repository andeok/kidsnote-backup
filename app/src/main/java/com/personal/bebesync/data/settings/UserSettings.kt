package com.personal.bebesync.data.settings

import com.personal.bebesync.data.destination.BackupPathConfig
import com.personal.bebesync.data.source.BoardType
import com.personal.bebesync.data.source.ChildProfile
import com.personal.bebesync.domain.model.SyncFilter
import java.time.Instant
import java.time.ZoneId

data class UserSettings(
    val startDateMillis: Long = defaultStartDateMillis(),
    val selectedChildIds: Set<Long> = emptySet(),
    val cachedChildren: List<ChildProfile> = emptyList(),
    val saveBasePath: String = BackupPathConfig.DEFAULT_BASE_RELATIVE_PATH,
    val useYearMonthSubfolders: Boolean = false,
    val includeReports: Boolean = true,
    val includeAlbums: Boolean = true,
    val includeNotices: Boolean = true,
    val includeVideos: Boolean = true,
    val minFreeSpaceMb: Int = 2048,
    val autoCleanupEnabled: Boolean = false,
    val autoCleanupDays: Int = 30,
    val autoBackupEnabled: Boolean = false,
    val autoBackupDays: Set<Int> = setOf(1, 2, 3, 4, 5),
    val autoBackupHour: Int = 22,
    val autoBackupMinute: Int = 0,
    val requireWifi: Boolean = true,
    val requireCharging: Boolean = false,
    val lastAutoSyncSuccessAtMillis: Long? = null,
) {
    fun toBackupPathConfig(): BackupPathConfig = BackupPathConfig(
        baseRelativePath = saveBasePath,
        useYearMonthSubfolders = useYearMonthSubfolders,
    )

    fun toSyncFilter(): SyncFilter {
        val boards = buildSet {
            if (includeReports) add(BoardType.REPORT)
            if (includeAlbums) add(BoardType.ALBUM)
            if (includeNotices) add(BoardType.NOTICE)
        }
        return SyncFilter(
            selectedChildIds = selectedChildIds,
            enabledBoards = boards,
            includeVideos = includeVideos,
        )
    }

    companion object {
        fun defaultStartDateMillis(nowMillis: Long = System.currentTimeMillis()): Long {
            val zone = ZoneId.systemDefault()
            val date = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate().minusDays(30)
            return date.atStartOfDay(zone).toInstant().toEpochMilli()
        }
    }
}
