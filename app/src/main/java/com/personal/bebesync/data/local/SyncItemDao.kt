package com.personal.bebesync.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncItemDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(item: SyncItemEntity): Long

    @Upsert
    suspend fun upsert(item: SyncItemEntity)

    @Query("SELECT * FROM sync_items WHERE media_id = :mediaId LIMIT 1")
    suspend fun findByMediaId(mediaId: String): SyncItemEntity?

    @Query("SELECT * FROM sync_items WHERE sha256 = :sha256 AND local_status = :status LIMIT 1")
    suspend fun findBySha256AndLocalStatus(
        sha256: String,
        status: SyncStatus = SyncStatus.DONE,
    ): SyncItemEntity?

    @Query("SELECT * FROM sync_items WHERE local_status = :status ORDER BY updated_at DESC")
    suspend fun findByLocalStatus(status: SyncStatus): List<SyncItemEntity>

    @Query(
        """
        SELECT * FROM sync_items
        WHERE local_status = 'DONE'
          AND local_deleted_at IS NULL
          AND local_uri IS NOT NULL
          AND COALESCE(downloaded_at, updated_at) <= :downloadedBeforeMillis
        ORDER BY COALESCE(downloaded_at, updated_at) ASC
        """,
    )
    suspend fun findLocalCleanupCandidates(downloadedBeforeMillis: Long): List<SyncItemEntity>

    @Query(
        """
        UPDATE sync_items
        SET local_status = :status,
            sha256 = COALESCE(:sha256, sha256),
            file_size = CASE WHEN :fileSize > 0 THEN :fileSize ELSE file_size END,
            local_uri = COALESCE(:localUri, local_uri),
            downloaded_at = COALESCE(:downloadedAtMillis, downloaded_at),
            error_message = :errorMessage,
            updated_at = :updatedAtMillis
        WHERE media_id = :mediaId
        """,
    )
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

    @Query(
        """
        UPDATE sync_items
        SET local_deleted_at = :deletedAtMillis,
            updated_at = :updatedAtMillis
        WHERE media_id = :mediaId
        """,
    )
    suspend fun markLocalDeleted(
        mediaId: String,
        deletedAtMillis: Long,
        updatedAtMillis: Long,
    )

    @Query(
        """
        UPDATE sync_items
        SET mybox_status = :status,
            error_message = :errorMessage,
            updated_at = :updatedAtMillis
        WHERE media_id = :mediaId
        """,
    )
    suspend fun updateMyboxStatus(
        mediaId: String,
        status: SyncStatus,
        errorMessage: String? = null,
        updatedAtMillis: Long,
    )

    @Query(
        """
        UPDATE sync_items
        SET gdrive_status = :status,
            error_message = :errorMessage,
            updated_at = :updatedAtMillis
        WHERE media_id = :mediaId
        """,
    )
    suspend fun updateGdriveStatus(
        mediaId: String,
        status: SyncStatus,
        errorMessage: String? = null,
        updatedAtMillis: Long,
    )

    @Query("SELECT * FROM sync_items ORDER BY updated_at DESC LIMIT :limit")
    fun observeRecent(limit: Int = 500): Flow<List<SyncItemEntity>>

    @Query("SELECT * FROM sync_items ORDER BY updated_at DESC")
    suspend fun getAll(): List<SyncItemEntity>

    @Query("SELECT COUNT(*) FROM sync_items WHERE local_status = :status")
    fun observeCountByLocalStatus(status: SyncStatus): Flow<Int>

    @Query("SELECT COUNT(*) FROM sync_items")
    fun observeTotalCount(): Flow<Int>
}
