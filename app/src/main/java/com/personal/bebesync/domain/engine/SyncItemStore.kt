package com.personal.bebesync.domain.engine

import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.data.source.BoardType
import com.personal.bebesync.data.source.MediaType

data class StoredSyncItem(
    val mediaId: String,
    val sourceType: String,
    val childId: Long = 0L,
    val childName: String,
    val boardType: BoardType = BoardType.REPORT,
    val postTitle: String = "",
    val attachmentIndex: Int = 1,
    val fileName: String,
    val mediaType: MediaType,
    val mimeType: String,
    val downloadUrl: String? = null,
    val fileSize: Long = 0L,
    val sha256: String? = null,
    val takenAtMillis: Long,
    val localStatus: SyncStatus = SyncStatus.PENDING,
    val myboxStatus: SyncStatus = SyncStatus.SKIPPED,
    val gdriveStatus: SyncStatus = SyncStatus.SKIPPED,
    val localUri: String? = null,
    val downloadedAtMillis: Long? = null,
    val localDeletedAtMillis: Long? = null,
    val errorMessage: String? = null,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
) {
    override fun toString(): String =
        "StoredSyncItem(mediaId=$mediaId, boardType=$boardType, mediaType=$mediaType, localStatus=$localStatus, fileSize=$fileSize)"
}

interface SyncItemStore {
    suspend fun insertIgnore(item: StoredSyncItem): Long

    suspend fun findByMediaId(mediaId: String): StoredSyncItem?

    suspend fun findBySha256AndLocalStatus(
        sha256: String,
        status: SyncStatus = SyncStatus.DONE,
    ): StoredSyncItem?

    suspend fun findByLocalStatus(status: SyncStatus): List<StoredSyncItem>

    suspend fun findLocalCleanupCandidates(downloadedBeforeMillis: Long): List<StoredSyncItem>

    suspend fun updateLocalStatus(
        mediaId: String,
        status: SyncStatus,
        sha256: String? = null,
        fileSize: Long = 0L,
        localUri: String? = null,
        downloadedAtMillis: Long? = null,
        errorMessage: String? = null,
        updatedAtMillis: Long,
    )

    suspend fun markLocalDeleted(
        mediaId: String,
        deletedAtMillis: Long,
        updatedAtMillis: Long,
    )
}
