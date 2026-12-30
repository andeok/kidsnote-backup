package com.personal.bebesync.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "sync_items",
    indices = [
        Index(value = ["sha256"]),
        Index(value = ["local_status"]),
    ],
)
data class SyncItemEntity(
    @PrimaryKey
    @ColumnInfo(name = "media_id")
    val mediaId: String,
    @ColumnInfo(name = "source_type")
    val sourceType: String,
    @ColumnInfo(name = "child_id")
    val childId: Long = 0L,
    @ColumnInfo(name = "child_name")
    val childName: String,
    @ColumnInfo(name = "board_type")
    val boardType: String = "REPORT",
    @ColumnInfo(name = "post_title")
    val postTitle: String = "",
    @ColumnInfo(name = "attachment_index")
    val attachmentIndex: Int = 1,
    @ColumnInfo(name = "file_name")
    val fileName: String,
    @ColumnInfo(name = "media_type")
    val mediaType: String,
    @ColumnInfo(name = "mime_type")
    val mimeType: String,
    @ColumnInfo(name = "download_url")
    val downloadUrl: String? = null,
    @ColumnInfo(name = "file_size")
    val fileSize: Long = 0L,
    @ColumnInfo(name = "sha256")
    val sha256: String? = null,
    @ColumnInfo(name = "taken_at")
    val takenAtMillis: Long,
    @ColumnInfo(name = "local_status")
    val localStatus: SyncStatus = SyncStatus.PENDING,
    @ColumnInfo(name = "mybox_status")
    val myboxStatus: SyncStatus = SyncStatus.SKIPPED,
    @ColumnInfo(name = "gdrive_status")
    val gdriveStatus: SyncStatus = SyncStatus.SKIPPED,
    @ColumnInfo(name = "local_uri")
    val localUri: String? = null,
    @ColumnInfo(name = "downloaded_at")
    val downloadedAtMillis: Long? = null,
    @ColumnInfo(name = "local_deleted_at")
    val localDeletedAtMillis: Long? = null,
    @ColumnInfo(name = "error_message")
    val errorMessage: String? = null,
    @ColumnInfo(name = "created_at")
    val createdAtMillis: Long,
    @ColumnInfo(name = "updated_at")
    val updatedAtMillis: Long,
) {
    override fun toString(): String =
        "SyncItemEntity(mediaId=$mediaId, sourceType=$sourceType, childId=$childId, childName=***, boardType=$boardType, postTitle=***, attachmentIndex=$attachmentIndex, fileName=***, mediaType=$mediaType, mimeType=$mimeType, downloadUrl=${if (downloadUrl == null) "null" else "***"}, fileSize=$fileSize, takenAtMillis=$takenAtMillis, localStatus=$localStatus, downloadedAtMillis=$downloadedAtMillis, localDeletedAtMillis=$localDeletedAtMillis)"
}
