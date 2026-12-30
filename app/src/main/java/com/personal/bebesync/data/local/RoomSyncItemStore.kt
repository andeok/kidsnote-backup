package com.personal.bebesync.data.local

import com.personal.bebesync.domain.engine.StoredSyncItem
import com.personal.bebesync.domain.engine.SyncItemStore

class RoomSyncItemStore(
    private val dao: SyncItemDao,
) : SyncItemStore {
    constructor(database: AppDatabase) : this(database.syncItemDao())

    override suspend fun insertIgnore(item: StoredSyncItem): Long = dao.insertIgnore(item.toEntity())

    override suspend fun findByMediaId(mediaId: String): StoredSyncItem? =
        dao.findByMediaId(mediaId)?.toStoredSyncItem()

    override suspend fun findBySha256AndLocalStatus(
        sha256: String,
        status: SyncStatus,
    ): StoredSyncItem? = dao.findBySha256AndLocalStatus(sha256, status)?.toStoredSyncItem()

    override suspend fun findByLocalStatus(status: SyncStatus): List<StoredSyncItem> =
        dao.findByLocalStatus(status).map { it.toStoredSyncItem() }

    override suspend fun findLocalCleanupCandidates(downloadedBeforeMillis: Long): List<StoredSyncItem> =
        dao.findLocalCleanupCandidates(downloadedBeforeMillis).map { it.toStoredSyncItem() }

    override suspend fun updateLocalStatus(
        mediaId: String,
        status: SyncStatus,
        sha256: String?,
        fileSize: Long,
        localUri: String?,
        downloadedAtMillis: Long?,
        errorMessage: String?,
        updatedAtMillis: Long,
    ) = dao.updateLocalStatus(
        mediaId = mediaId,
        status = status,
        sha256 = sha256,
        fileSize = fileSize,
        localUri = localUri,
        downloadedAtMillis = downloadedAtMillis,
        errorMessage = errorMessage,
        updatedAtMillis = updatedAtMillis,
    )

    override suspend fun markLocalDeleted(
        mediaId: String,
        deletedAtMillis: Long,
        updatedAtMillis: Long,
    ) = dao.markLocalDeleted(mediaId, deletedAtMillis, updatedAtMillis)

    private fun StoredSyncItem.toEntity() = SyncItemEntity(
        mediaId = mediaId,
        sourceType = sourceType,
        childId = childId,
        childName = childName,
        boardType = boardType.name,
        postTitle = postTitle,
        attachmentIndex = attachmentIndex,
        fileName = fileName,
        mediaType = mediaType.name,
        mimeType = mimeType,
        downloadUrl = downloadUrl,
        fileSize = fileSize,
        sha256 = sha256,
        takenAtMillis = takenAtMillis,
        localStatus = localStatus,
        myboxStatus = myboxStatus,
        gdriveStatus = gdriveStatus,
        localUri = localUri,
        downloadedAtMillis = downloadedAtMillis,
        localDeletedAtMillis = localDeletedAtMillis,
        errorMessage = errorMessage,
        createdAtMillis = createdAtMillis,
        updatedAtMillis = updatedAtMillis,
    )
}
