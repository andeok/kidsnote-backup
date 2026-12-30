package com.personal.bebesync.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AppDatabaseMigrationTest {
    private lateinit var context: Context
    private lateinit var databaseFile: File
    private var database: AppDatabase? = null

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        databaseFile = File(context.filesDir, "migration-test-${System.nanoTime()}.db")
        databaseFile.delete()
    }

    @After
    fun tearDown() {
        database?.close()
        databaseFile.delete()
    }

    @Test
    fun migration1To2_shouldAddColumnsAndPreserveRows() = runBlocking {
        createVersionOneDatabase()

        database = Room.databaseBuilder(context, AppDatabase::class.java, databaseFile.absolutePath)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()

        val migrated = database!!.syncItemDao().findByMediaId("legacy")!!
        assertEquals("legacy", migrated.mediaId)
        assertEquals(0L, migrated.childId)
        assertEquals("REPORT", migrated.boardType)
        assertEquals("", migrated.postTitle)
        assertEquals(1, migrated.attachmentIndex)
        assertEquals(SyncStatus.DONE, migrated.localStatus)
        assertEquals(1000L, migrated.createdAtMillis)
    }

    @Test
    fun migration2To3_shouldCreateSyncRunsTableAndPreserveSyncItems() = runBlocking {
        createVersionTwoDatabase()

        database = Room.databaseBuilder(context, AppDatabase::class.java, databaseFile.absolutePath)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()

        // 기존 sync_items 행 100% 보존 확인
        val preserved = database!!.syncItemDao().findByMediaId("legacy_v2")!!
        assertEquals("legacy_v2", preserved.mediaId)
        assertEquals(SyncStatus.DONE, preserved.localStatus)

        // 신규 sync_runs 테이블 삽입/조회 정상 동작 확인
        val runDao = database!!.syncRunDao()
        val entity = SyncRunEntity(
            triggerType = "AUTO",
            status = "SUCCESS",
            totalCount = 5,
            successCount = 3,
            skippedCount = 2,
            failedCount = 0,
            startedAtMillis = 1000L,
            completedAtMillis = 2000L,
        )
        val insertedId = runDao.insert(entity)
        assertTrue(insertedId > 0)

        val all = runDao.getAll()
        assertEquals(1, all.size)
        assertEquals("AUTO", all[0].triggerType)
        assertEquals("SUCCESS", all[0].status)
        assertEquals(3, all[0].successCount)
        assertEquals(2, all[0].skippedCount)
    }

    private fun createVersionOneDatabase() {
        val db = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
        db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, '3d67a583b2b2aae9d1085cbbdf0dbf06')")
        db.execSQL(
            "CREATE TABLE sync_items (" +
                    "media_id TEXT NOT NULL PRIMARY KEY, source_type TEXT NOT NULL, child_name TEXT NOT NULL, " +
                    "file_name TEXT NOT NULL, media_type TEXT NOT NULL, mime_type TEXT NOT NULL, " +
                    "file_size INTEGER NOT NULL, sha256 TEXT, taken_at INTEGER NOT NULL, " +
                    "local_status TEXT NOT NULL, mybox_status TEXT NOT NULL, gdrive_status TEXT NOT NULL, " +
                    "local_uri TEXT, local_deleted_at INTEGER, error_message TEXT, " +
                    "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)",
        )
        db.execSQL("CREATE INDEX index_sync_items_sha256 ON sync_items (sha256)")
        db.execSQL("CREATE INDEX index_sync_items_local_status ON sync_items (local_status)")
        db.execSQL(
            "INSERT INTO sync_items (media_id, source_type, child_name, file_name, media_type, " +
                    "mime_type, file_size, taken_at, local_status, mybox_status, gdrive_status, " +
                    "created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf(
                "legacy", "kidsnote", "child", "old.jpg", "IMAGE", "image/jpeg",
                10L, 1000L, "DONE", "SKIPPED", "SKIPPED", 1000L, 1000L,
            ),
        )
        db.version = 1
        db.close()
    }

    private fun createVersionTwoDatabase() {
        val db = SQLiteDatabase.openOrCreateDatabase(databaseFile, null)
        db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, '830f89e23c3000c367d708baccd73e94')")
        db.execSQL(
            "CREATE TABLE sync_items (" +
                    "media_id TEXT NOT NULL PRIMARY KEY, source_type TEXT NOT NULL, child_id INTEGER NOT NULL, " +
                    "child_name TEXT NOT NULL, board_type TEXT NOT NULL, post_title TEXT NOT NULL, " +
                    "attachment_index INTEGER NOT NULL, file_name TEXT NOT NULL, media_type TEXT NOT NULL, " +
                    "mime_type TEXT NOT NULL, download_url TEXT, file_size INTEGER NOT NULL, sha256 TEXT, " +
                    "taken_at INTEGER NOT NULL, local_status TEXT NOT NULL, mybox_status TEXT NOT NULL, " +
                    "gdrive_status TEXT NOT NULL, local_uri TEXT, downloaded_at INTEGER, " +
                    "local_deleted_at INTEGER, error_message TEXT, created_at INTEGER NOT NULL, " +
                    "updated_at INTEGER NOT NULL)",
        )
        db.execSQL("CREATE INDEX index_sync_items_sha256 ON sync_items (sha256)")
        db.execSQL("CREATE INDEX index_sync_items_local_status ON sync_items (local_status)")
        db.execSQL(
            "INSERT INTO sync_items (media_id, source_type, child_id, child_name, board_type, post_title, " +
                    "attachment_index, file_name, media_type, mime_type, file_size, taken_at, local_status, " +
                    "mybox_status, gdrive_status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            arrayOf(
                "legacy_v2", "kidsnote", 1L, "child", "REPORT", "title",
                1, "old.jpg", "IMAGE", "image/jpeg", 10L, 1000L, "DONE",
                "SKIPPED", "SKIPPED", 1000L, 1000L,
            ),
        )
        db.version = 2
        db.close()
    }
}
