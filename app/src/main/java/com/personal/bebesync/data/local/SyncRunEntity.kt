package com.personal.bebesync.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "sync_runs",
    indices = [Index(value = ["started_at"])],
)
data class SyncRunEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "trigger_type")
    val triggerType: String,
    @ColumnInfo(name = "status")
    val status: String,
    @ColumnInfo(name = "total_count")
    val totalCount: Int,
    @ColumnInfo(name = "success_count")
    val successCount: Int,
    @ColumnInfo(name = "skipped_count")
    val skippedCount: Int,
    @ColumnInfo(name = "failed_count")
    val failedCount: Int,
    @ColumnInfo(name = "started_at")
    val startedAtMillis: Long,
    @ColumnInfo(name = "completed_at")
    val completedAtMillis: Long,
    @ColumnInfo(name = "error_message")
    val errorMessage: String? = null,
) {
    override fun toString(): String =
        "SyncRunEntity(id=$id, triggerType=$triggerType, status=$status, totalCount=$totalCount, successCount=$successCount, skippedCount=$skippedCount, failedCount=$failedCount, startedAtMillis=$startedAtMillis, completedAtMillis=$completedAtMillis)"
}
