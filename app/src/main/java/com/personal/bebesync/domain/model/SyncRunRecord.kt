package com.personal.bebesync.domain.model

enum class SyncTriggerType {
    AUTO,
    MANUAL,
    RETRY,
}

enum class SyncRunStatus {
    SUCCESS,
    PARTIAL_FAILED,
    FAILED,
    STOPPED_LOW_STORAGE,
    SESSION_EXPIRED,
    CANCELLED,
}

data class SyncRunRecord(
    val id: Long = 0L,
    val triggerType: SyncTriggerType,
    val status: SyncRunStatus,
    val totalCount: Int,
    val successCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
    val startedAtMillis: Long,
    val completedAtMillis: Long,
    val errorMessage: String? = null,
) {
    val durationMillis: Long
        get() = (completedAtMillis - startedAtMillis).coerceAtLeast(0L)
}
