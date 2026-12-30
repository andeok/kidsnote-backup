package com.personal.bebesync.domain.model

enum class SyncPhase {
    IDLE,
    AUTHENTICATING,
    FETCHING_LIST,
    DOWNLOADING,
    BACKING_UP,
    COMPLETED,
    STOPPED_LOW_STORAGE,
    FAILED,
    CANCELLED,
}

data class SyncProgress(
    val phase: SyncPhase,
    val currentItem: Int = 0,
    val totalItems: Int = 0,
    val currentFileName: String? = null,
    val errorMessage: String? = null,
) {
    val progressPercent: Float
        get() = if (totalItems == 0) 0f else (currentItem.toFloat() / totalItems.toFloat()) * 100f
}

data class SyncRunSummary(
    val totalCount: Int,
    val successCount: Int,
    val failedCount: Int,
    val skippedCount: Int,
    val startedAtMillis: Long,
    val completedAtMillis: Long,
    val stoppedDueToLowStorage: Boolean = false,
    val sessionExpired: Boolean = false,
) {
    val durationMillis: Long
        get() = completedAtMillis - startedAtMillis
}
