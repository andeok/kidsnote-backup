package com.personal.bebesync.domain.engine

import com.personal.bebesync.domain.model.SyncRunRecord

fun interface SyncRunStore {
    suspend fun recordRun(record: SyncRunRecord): Long
}
