package com.personal.bebesync.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.personal.bebesync.data.source.MediaType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncItemDaoTest {
    private lateinit var db: AppDatabase
    private lateinit var dao: SyncItemDao
    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.syncItemDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun createTestEntity(
        mediaId: String = "test_media_1",
        sha256: String? = null,
        localStatus: SyncStatus = SyncStatus.PENDING,
    ) = SyncItemEntity(
        mediaId = mediaId,
        sourceType = "kidsnote",
        childName = "테스트자녀",
        fileName = "test.jpg",
        mediaType = MediaType.IMAGE.name,
        mimeType = "image/jpeg",
        fileSize = 1024L,
        sha256 = sha256,
        takenAtMillis = System.currentTimeMillis(),
        localStatus = localStatus,
        createdAtMillis = System.currentTimeMillis(),
        updatedAtMillis = System.currentTimeMillis(),
    )

    @Test
    fun insertIgnore_shouldInsertNewItem() = runBlocking {
        val entity = createTestEntity()
        val result = dao.insertIgnore(entity)
        
        assertTrue(result > 0)
        val found = dao.findByMediaId("test_media_1")
        assertNotNull(found)
        assertEquals("test_media_1", found?.mediaId)
    }

    @Test
    fun insertIgnore_shouldIgnoreDuplicateMediaId() = runBlocking {
        val entity1 = createTestEntity(mediaId = "duplicate_id")
        val entity2 = createTestEntity(mediaId = "duplicate_id")
        
        dao.insertIgnore(entity1)
        val result = dao.insertIgnore(entity2)
        
        assertEquals(-1L, result)
        val all = dao.getAll()
        assertEquals(1, all.size)
    }

    @Test
    fun findBySha256AndLocalStatus_shouldFindMatchingRecord() = runBlocking {
        val entity = createTestEntity(
            mediaId = "sha_test",
            sha256 = "abc123hash",
            localStatus = SyncStatus.DONE,
        )
        dao.insertIgnore(entity)
        
        val found = dao.findBySha256AndLocalStatus("abc123hash", SyncStatus.DONE)
        assertNotNull(found)
        assertEquals("sha_test", found?.mediaId)
    }

    @Test
    fun findBySha256AndLocalStatus_shouldNotFindWrongStatus() = runBlocking {
        val entity = createTestEntity(
            mediaId = "sha_test2",
            sha256 = "def456hash",
            localStatus = SyncStatus.PENDING,
        )
        dao.insertIgnore(entity)
        
        val found = dao.findBySha256AndLocalStatus("def456hash", SyncStatus.DONE)
        assertNull(found)
    }

    @Test
    fun updateLocalStatus_shouldTransitionPendingToInProgress() = runBlocking {
        val entity = createTestEntity(localStatus = SyncStatus.PENDING)
        dao.insertIgnore(entity)
        
        dao.updateLocalStatus(
            mediaId = "test_media_1",
            status = SyncStatus.IN_PROGRESS,
            updatedAtMillis = System.currentTimeMillis(),
        )
        
        val updated = dao.findByMediaId("test_media_1")
        assertEquals(SyncStatus.IN_PROGRESS, updated?.localStatus)
    }

    @Test
    fun updateLocalStatus_shouldTransitionToDone() = runBlocking {
        val entity = createTestEntity(localStatus = SyncStatus.IN_PROGRESS)
        dao.insertIgnore(entity)
        
        dao.updateLocalStatus(
            mediaId = "test_media_1",
            status = SyncStatus.DONE,
            sha256 = "newhash",
            fileSize = 2048L,
            localUri = "content://media/123",
            updatedAtMillis = System.currentTimeMillis(),
        )
        
        val updated = dao.findByMediaId("test_media_1")
        assertEquals(SyncStatus.DONE, updated?.localStatus)
        assertEquals("newhash", updated?.sha256)
        assertEquals(2048L, updated?.fileSize)
        assertEquals("content://media/123", updated?.localUri)
    }

    @Test
    fun updateLocalStatus_shouldTransitionToFailed() = runBlocking {
        val entity = createTestEntity(localStatus = SyncStatus.IN_PROGRESS)
        dao.insertIgnore(entity)
        
        dao.updateLocalStatus(
            mediaId = "test_media_1",
            status = SyncStatus.FAILED,
            errorMessage = "Network error",
            updatedAtMillis = System.currentTimeMillis(),
        )
        
        val updated = dao.findByMediaId("test_media_1")
        assertEquals(SyncStatus.FAILED, updated?.localStatus)
        assertEquals("Network error", updated?.errorMessage)
    }

    @Test
    fun observeRecent_shouldReturnItemsOrderedByUpdatedAt() = runBlocking {
        val now = System.currentTimeMillis()
        val entity1 = createTestEntity(mediaId = "recent_1").copy(updatedAtMillis = now - 1000)
        val entity2 = createTestEntity(mediaId = "recent_2").copy(updatedAtMillis = now)
        val entity3 = createTestEntity(mediaId = "recent_3").copy(updatedAtMillis = now - 2000)
        
        dao.insertIgnore(entity1)
        dao.insertIgnore(entity2)
        dao.insertIgnore(entity3)
        
        val recent = dao.observeRecent(10).first()
        assertEquals(3, recent.size)
        assertEquals("recent_2", recent[0].mediaId) // 가장 최근
        assertEquals("recent_1", recent[1].mediaId)
        assertEquals("recent_3", recent[2].mediaId) // 가장 오래됨
    }

    @Test
    fun observeCountByLocalStatus_shouldCountCorrectly() = runBlocking {
        dao.insertIgnore(createTestEntity(mediaId = "count_1", localStatus = SyncStatus.DONE))
        dao.insertIgnore(createTestEntity(mediaId = "count_2", localStatus = SyncStatus.DONE))
        dao.insertIgnore(createTestEntity(mediaId = "count_3", localStatus = SyncStatus.FAILED))
        
        val doneCount = dao.observeCountByLocalStatus(SyncStatus.DONE).first()
        val failedCount = dao.observeCountByLocalStatus(SyncStatus.FAILED).first()
        
        assertEquals(2, doneCount)
        assertEquals(1, failedCount)
    }

    @Test
    fun observeTotalCount_shouldReturnTotalItems() = runBlocking {
        dao.insertIgnore(createTestEntity(mediaId = "total_1"))
        dao.insertIgnore(createTestEntity(mediaId = "total_2"))
        dao.insertIgnore(createTestEntity(mediaId = "total_3"))
        
        val total = dao.observeTotalCount().first()
        assertEquals(3, total)
    }

    @Test
    fun v2Columns_shouldPersistBoardPostAndDownloadMetadata() = runBlocking {
        val entity = createTestEntity().copy(
            childId = 7L,
            boardType = "NOTICE",
            postTitle = "공지",
            attachmentIndex = 2,
            downloadUrl = "https://example.com/file.jpg",
            downloadedAtMillis = 1234L,
            localDeletedAtMillis = 5678L,
        )
        dao.insertIgnore(entity)

        val found = dao.findByMediaId(entity.mediaId)
        assertEquals(7L, found?.childId)
        assertEquals("NOTICE", found?.boardType)
        assertEquals("공지", found?.postTitle)
        assertEquals(2, found?.attachmentIndex)
        assertEquals("https://example.com/file.jpg", found?.downloadUrl)
        assertEquals(1234L, found?.downloadedAtMillis)
        assertEquals(5678L, found?.localDeletedAtMillis)
    }

    @Test
    fun findByLocalStatus_shouldReturnOnlyRequestedStatus() = runBlocking {
        dao.insertIgnore(createTestEntity(mediaId = "done", localStatus = SyncStatus.DONE))
        dao.insertIgnore(createTestEntity(mediaId = "failed", localStatus = SyncStatus.FAILED))

        val failed = dao.findByLocalStatus(SyncStatus.FAILED)
        assertEquals(1, failed.size)
        assertEquals("failed", failed[0].mediaId)
    }

    @Test
    fun markLocalDeleted_shouldSetDeletionTimestamp() = runBlocking {
        dao.insertIgnore(createTestEntity(mediaId = "delete_me", localStatus = SyncStatus.DONE))
        dao.markLocalDeleted("delete_me", 999L, 1000L)

        val found = dao.findByMediaId("delete_me")
        assertEquals(999L, found?.localDeletedAtMillis)
        assertEquals(1000L, found?.updatedAtMillis)
    }

    @Test
    fun findLocalCleanupCandidates_shouldExcludeDeletedAndRecentItems() = runBlocking {
        dao.insertIgnore(createTestEntity(mediaId = "old").copy(
            localStatus = SyncStatus.DONE,
            localUri = "content://old",
            downloadedAtMillis = 1000L,
            updatedAtMillis = 1000L,
        ))
        dao.insertIgnore(createTestEntity(mediaId = "deleted").copy(
            localStatus = SyncStatus.DONE,
            localUri = "content://deleted",
            downloadedAtMillis = 1000L,
            updatedAtMillis = 1000L,
            localDeletedAtMillis = 2000L,
        ))
        dao.insertIgnore(createTestEntity(mediaId = "recent").copy(
            localStatus = SyncStatus.DONE,
            localUri = "content://recent",
            downloadedAtMillis = 5000L,
            updatedAtMillis = 5000L,
        ))

        val candidates = dao.findLocalCleanupCandidates(2000L)
        assertEquals(listOf("old"), candidates.map { it.mediaId })
    }

    @Test
    fun entityToString_shouldMaskSensitiveFields() {
        val entity = createTestEntity().copy(
            childName = "private-child",
            postTitle = "private-title",
            downloadUrl = "https://example.com/private.jpg",
        )

        val rendered = entity.toString()
        assertFalse(rendered.contains("private-child"))
        assertFalse(rendered.contains("private-title"))
        assertFalse(rendered.contains("private.jpg"))
    }
}
