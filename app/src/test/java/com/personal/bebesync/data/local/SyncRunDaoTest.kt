package com.personal.bebesync.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SyncRunDaoTest {
    private lateinit var db: AppDatabase
    private lateinit var dao: SyncRunDao

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.syncRunDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun insert_shouldReturnPositiveId() = runBlocking {
        val id = dao.insert(createEntity(triggerType = "AUTO", status = "SUCCESS"))
        assertTrue(id > 0)
    }

    @Test
    fun observeRecent_shouldReturnLatestFirst() = runBlocking {
        dao.insert(createEntity(triggerType = "MANUAL", status = "SUCCESS", startedAt = 1000L))
        dao.insert(createEntity(triggerType = "AUTO", status = "FAILED", startedAt = 3000L))
        dao.insert(createEntity(triggerType = "RETRY", status = "PARTIAL_FAILED", startedAt = 2000L))

        val results = dao.observeRecent(10).first()

        assertEquals(3, results.size)
        assertEquals("AUTO", results[0].triggerType)   // startedAt=3000
        assertEquals("RETRY", results[1].triggerType)  // startedAt=2000
        assertEquals("MANUAL", results[2].triggerType) // startedAt=1000
    }

    @Test
    fun observeRecent_shouldRespectLimit() = runBlocking {
        repeat(5) { i ->
            dao.insert(createEntity(startedAt = (i + 1) * 1000L))
        }

        val results = dao.observeRecent(3).first()

        assertEquals(3, results.size)
    }

    @Test
    fun observeLatest_shouldReturnMostRecent() = runBlocking {
        dao.insert(createEntity(triggerType = "MANUAL", startedAt = 1000L))
        dao.insert(createEntity(triggerType = "AUTO", startedAt = 3000L))
        dao.insert(createEntity(triggerType = "RETRY", startedAt = 2000L))

        val latest = dao.observeLatest().first()

        assertNotNull(latest)
        assertEquals("AUTO", latest!!.triggerType)
        assertEquals(3000L, latest.startedAtMillis)
    }

    @Test
    fun observeLatest_shouldReturnNullWhenEmpty() = runBlocking {
        val latest = dao.observeLatest().first()
        assertNull(latest)
    }

    @Test
    fun getAll_shouldReturnAllInDescendingOrder() = runBlocking {
        dao.insert(createEntity(triggerType = "MANUAL", startedAt = 1000L))
        dao.insert(createEntity(triggerType = "AUTO", startedAt = 3000L))
        dao.insert(createEntity(triggerType = "RETRY", startedAt = 2000L))

        val all = dao.getAll()

        assertEquals(3, all.size)
        assertEquals("AUTO", all[0].triggerType)
        assertEquals("RETRY", all[1].triggerType)
        assertEquals("MANUAL", all[2].triggerType)
    }

    private fun createEntity(
        triggerType: String = "MANUAL",
        status: String = "SUCCESS",
        startedAt: Long = 1000L,
    ) = SyncRunEntity(
        triggerType = triggerType,
        status = status,
        totalCount = 5,
        successCount = 3,
        skippedCount = 2,
        failedCount = 0,
        startedAtMillis = startedAt,
        completedAtMillis = startedAt + 1000L,
    )
}
