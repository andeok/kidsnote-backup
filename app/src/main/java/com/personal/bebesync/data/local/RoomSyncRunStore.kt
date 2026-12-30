package com.personal.bebesync.data.local

import com.personal.bebesync.domain.engine.SyncRunStore
import com.personal.bebesync.domain.model.SyncRunRecord
import com.personal.bebesync.domain.model.SyncRunStatus
import com.personal.bebesync.domain.model.SyncTriggerType

class RoomSyncRunStore(
    private val dao: SyncRunDao,
) : SyncRunStore {
    constructor(database: AppDatabase) : this(database.syncRunDao())

    override suspend fun recordRun(record: SyncRunRecord): Long =
        dao.insert(record.toEntity())

    private fun SyncRunRecord.toEntity() = SyncRunEntity(
        id = id,
        triggerType = triggerType.name,
        status = status.name,
        totalCount = totalCount,
        successCount = successCount,
        skippedCount = skippedCount,
        failedCount = failedCount,
        startedAtMillis = startedAtMillis,
        completedAtMillis = completedAtMillis,
        errorMessage = errorMessage,
    )
}

fun SyncRunEntity.toSyncRunRecord(): SyncRunRecord = SyncRunRecord(
    id = id,
    triggerType = runCatching { SyncTriggerType.valueOf(triggerType) }.getOrDefault(SyncTriggerType.MANUAL),
    status = runCatching { SyncRunStatus.valueOf(status) }.getOrDefault(SyncRunStatus.FAILED),
    totalCount = totalCount,
    successCount = successCount,
    skippedCount = skippedCount,
    failedCount = failedCount,
    startedAtMillis = startedAtMillis,
    completedAtMillis = completedAtMillis,
    errorMessage = errorMessage,
)
