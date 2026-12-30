package com.personal.bebesync.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SyncRunDao {
    @Insert
    suspend fun insert(run: SyncRunEntity): Long

    @Query("SELECT * FROM sync_runs ORDER BY started_at DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int = 50): Flow<List<SyncRunEntity>>

    @Query("SELECT * FROM sync_runs ORDER BY started_at DESC, id DESC LIMIT 1")
    fun observeLatest(): Flow<SyncRunEntity?>

    @Query("SELECT * FROM sync_runs ORDER BY started_at DESC, id DESC")
    suspend fun getAll(): List<SyncRunEntity>
}
