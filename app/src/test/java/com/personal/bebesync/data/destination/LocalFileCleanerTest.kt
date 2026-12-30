package com.personal.bebesync.data.destination

import android.content.Context
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import com.personal.bebesync.data.local.AppDatabase
import com.personal.bebesync.data.local.RoomSyncItemStore
import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.data.source.BoardType
import com.personal.bebesync.data.source.MediaType
import com.personal.bebesync.domain.engine.StoredSyncItem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LocalFileCleanerTest {
    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var store: RoomSyncItemStore
    private lateinit var galleryRoot: File

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        database = AppDatabase.inMemory(context)
        store = RoomSyncItemStore(database)
        galleryRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        File(galleryRoot, "KidsBackup").deleteRecursively()
    }

    @After
    fun tearDown() {
        File(galleryRoot, "KidsBackup").deleteRecursively()
        database.close()
    }

    @Test
    fun disabledCleanup_shouldNotDeleteFile() = runBlocking {
        val now = System.currentTimeMillis()
        val file = insertOldFile("disabled.jpg", now)
        val cleaner = LocalFileCleaner(context, store)

        val count = cleaner.cleanupExpiredFiles(false, 30, now)

        assertEquals(0, count)
        assertTrue(file.exists())
        assertEquals(SyncStatus.DONE, store.findByMediaId("disabled")?.localStatus)
    }

    @Test
    fun expiredCleanup_shouldDeleteFileAndKeepDoneStatus() = runBlocking {
        val now = System.currentTimeMillis()
        val file = insertOldFile("expired.jpg", now)
        val cleaner = LocalFileCleaner(context, store)

        val count = cleaner.cleanupExpiredFiles(true, 7, now)

        assertEquals(1, count)
        assertFalse(file.exists())
        val item = store.findByMediaId("expired")!!
        assertEquals(SyncStatus.DONE, item.localStatus)
        assertEquals(now, item.localDeletedAtMillis)
        assertNotNull(item.localUri)
    }

    private suspend fun insertOldFile(name: String, now: Long): File {
        val mediaId = name.substringBeforeLast('.')
        val file = File(galleryRoot, "KidsBackup/$name").apply {
            parentFile?.mkdirs()
            writeText("old media")
        }
        store.insertIgnore(
            StoredSyncItem(
                mediaId = mediaId,
                sourceType = "kidsnote",
                childName = "아기",
                boardType = BoardType.REPORT,
                fileName = name,
                mediaType = MediaType.IMAGE,
                mimeType = "image/jpeg",
                downloadUrl = "https://example.com/$name",
                fileSize = file.length(),
                takenAtMillis = now - 10L * 86_400_000L,
                localStatus = SyncStatus.DONE,
                localUri = file.absolutePath,
                downloadedAtMillis = now - 10L * 86_400_000L,
                createdAtMillis = now - 10L * 86_400_000L,
                updatedAtMillis = now - 10L * 86_400_000L,
            ),
        )
        return file
    }
}
