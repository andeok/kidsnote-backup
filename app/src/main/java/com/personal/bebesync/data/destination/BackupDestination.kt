package com.personal.bebesync.data.destination

import com.personal.bebesync.data.source.MediaItem
import java.io.File

enum class DestinationType {
    LOCAL_GALLERY,
    MYBOX,
    GOOGLE_DRIVE,
}

data class BackupPathConfig(
    val baseRelativePath: String = DEFAULT_BASE_RELATIVE_PATH,
    val useYearMonthSubfolders: Boolean = false,
) {
    companion object {
        const val DEFAULT_BASE_RELATIVE_PATH = "DCIM/KidsBackup"
    }
}

data class BackupPayload(
    val item: MediaItem,
    val tempFile: File,
    val sha256: String,
    val fileSize: Long,
)

data class BackupResult(
    val destinationType: DestinationType,
    val remoteOrLocalUri: String,
    val verifiedBytes: Long,
    val expectedBytes: Long,
)

interface BackupDestination {
    val destinationType: DestinationType
    val isCloudDestination: Boolean

    suspend fun isEnabled(): Boolean

    suspend fun backup(payload: BackupPayload): BackupResult
}
