package com.personal.bebesync.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [SyncItemEntity::class, SyncRunEntity::class],
    version = 3,
    exportSchema = true,
)
@TypeConverters(SyncConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun syncItemDao(): SyncItemDao
    abstract fun syncRunDao(): SyncRunDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "ALTER TABLE sync_items ADD COLUMN child_id INTEGER NOT NULL DEFAULT 0"
                )
                database.execSQL(
                    "ALTER TABLE sync_items ADD COLUMN board_type TEXT NOT NULL DEFAULT 'REPORT'"
                )
                database.execSQL(
                    "ALTER TABLE sync_items ADD COLUMN post_title TEXT NOT NULL DEFAULT ''"
                )
                database.execSQL(
                    "ALTER TABLE sync_items ADD COLUMN attachment_index INTEGER NOT NULL DEFAULT 1"
                )
                database.execSQL("ALTER TABLE sync_items ADD COLUMN download_url TEXT")
                database.execSQL("ALTER TABLE sync_items ADD COLUMN downloaded_at INTEGER")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sync_runs` (" +
                            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                            "`trigger_type` TEXT NOT NULL, " +
                            "`status` TEXT NOT NULL, " +
                            "`total_count` INTEGER NOT NULL, " +
                            "`success_count` INTEGER NOT NULL, " +
                            "`skipped_count` INTEGER NOT NULL, " +
                            "`failed_count` INTEGER NOT NULL, " +
                            "`started_at` INTEGER NOT NULL, " +
                            "`completed_at` INTEGER NOT NULL, " +
                            "`error_message` TEXT)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_sync_runs_started_at` ON `sync_runs` (`started_at`)"
                )
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun build(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "bebesync_db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build().also { INSTANCE = it }
            }
        }

        fun inMemory(context: Context): AppDatabase {
            return Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                AppDatabase::class.java
            ).build()
        }
    }
}
