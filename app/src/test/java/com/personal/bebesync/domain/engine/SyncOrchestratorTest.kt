package com.personal.bebesync.domain.engine

import com.personal.bebesync.data.destination.BackupDestination
import com.personal.bebesync.data.destination.BackupPayload
import com.personal.bebesync.data.destination.BackupResult
import com.personal.bebesync.data.destination.DestinationType
import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.data.security.CredentialStore
import com.personal.bebesync.data.source.BoardType
import com.personal.bebesync.data.source.DownloadResult
import com.personal.bebesync.data.source.MediaItem
import com.personal.bebesync.data.source.MediaQuery
import com.personal.bebesync.data.source.MediaSource
import com.personal.bebesync.data.source.MediaType
import com.personal.bebesync.data.source.SourceCredentials
import com.personal.bebesync.data.source.SourceException
import com.personal.bebesync.domain.model.SyncFilter
import com.personal.bebesync.domain.model.SyncMode
import com.personal.bebesync.domain.model.SyncPhase
import com.personal.bebesync.domain.model.SyncRunRecord
import com.personal.bebesync.domain.model.SyncRunStatus
import com.personal.bebesync.domain.model.SyncTriggerType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SyncOrchestratorTest {
    private lateinit var tempDir: File

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("sync-orchestrator-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun item(mediaId: String = "item_1") = MediaItem(
        mediaId = mediaId,
        sourceType = "kidsnote",
        childId = 1L,
        childName = "아기",
        boardType = BoardType.REPORT,
        postTitle = "제목",
        attachmentIndex = 1,
        fileName = "source.jpg",
        mediaType = MediaType.IMAGE,
        mimeType = "image/jpeg",
        downloadUrl = "https://example.com/$mediaId.jpg",
        expectedFileSize = null,
        takenAtMillis = 1_000L,
    )

    private fun stored(
        mediaId: String,
        status: SyncStatus,
        downloadUrl: String? = "https://example.com/$mediaId.jpg",
        localDeletedAtMillis: Long? = null,
    ) = StoredSyncItem(
        mediaId = mediaId,
        sourceType = "kidsnote",
        childId = 1L,
        childName = "아기",
        boardType = BoardType.REPORT,
        postTitle = "제목",
        attachmentIndex = 1,
        fileName = "source.jpg",
        mediaType = MediaType.IMAGE,
        mimeType = "image/jpeg",
        downloadUrl = downloadUrl,
        fileSize = 7L,
        sha256 = "hash_$mediaId",
        takenAtMillis = 1_000L,
        localStatus = status,
        localUri = "content://$mediaId",
        downloadedAtMillis = 1_000L,
        localDeletedAtMillis = localDeletedAtMillis,
        createdAtMillis = 1_000L,
        updatedAtMillis = 1_000L,
    )

    private fun orchestrator(
        source: FakeMediaSource,
        store: FakeSyncItemStore,
        destination: FakeDestination = FakeDestination(),
        credentials: FakeCredentialStore = FakeCredentialStore(),
        availableBytes: Long = Long.MAX_VALUE,
        runStore: FakeSyncRunStore? = null,
    ) = SyncOrchestrator(
        tempDir = tempDir,
        itemStore = store,
        mediaSource = source,
        destinations = listOf(destination),
        credentialStore = credentials,
        storageSpaceProvider = StorageSpaceProvider { availableBytes },
        runStore = runStore,
    )

    @Test
    fun manualFromDate_shouldPassFilterAndRecordDownloadedAt() = runBlocking {
        val source = FakeMediaSource(items = listOf(item()))
        val store = FakeSyncItemStore()
        val summary = orchestrator(source, store).runSync(
            credentials = SourceCredentials("user", "pass"),
            filter = SyncFilter(
                selectedChildIds = setOf(1L),
                enabledBoards = setOf(BoardType.NOTICE),
                includeVideos = false,
            ),
            mode = SyncMode.ManualFromDate(1234L),
        )

        assertEquals(1, summary.successCount)
        val query = source.fetchQueries.single()
        assertEquals(setOf(1L), query.selectedChildIds)
        assertEquals(setOf(BoardType.NOTICE), query.enabledBoards)
        assertEquals(false, query.includeVideos)
        assertEquals(1234L, query.cutoffMillis)
        assertNotNull(store.items.getValue("item_1").downloadedAtMillis)
    }

    @Test
    fun autoIncremental_shouldUseEffectiveCutoff() = runBlocking {
        val source = FakeMediaSource(items = emptyList())
        val store = FakeSyncItemStore()
        val lastSuccess = 10_000_000L
        val fallback = 1_000_000L
        orchestrator(source, store).runSync(
            mode = SyncMode.AutoIncremental(
                lastSuccessAtMillis = lastSuccess,
                fallbackStartDateMillis = fallback,
                lookbackDays = 4,
            )
        )

        val expected = maxOf(fallback, lastSuccess - 4L * 86_400_000L)
        assertEquals(expected, source.fetchQueries.single().cutoffMillis)
    }

    @Test
    fun doneItemWithLocalDeletedAt_shouldNeverDownloadAgain() = runBlocking {
        val source = FakeMediaSource(items = listOf(item()))
        val store = FakeSyncItemStore().apply {
            items["item_1"] = stored("item_1", SyncStatus.DONE, localDeletedAtMillis = 2_000L)
        }
        val destination = FakeDestination()
        val summary = orchestrator(source, store, destination).runSync()

        assertEquals(1, summary.skippedCount)
        assertEquals(0, source.downloadCount)
        assertEquals(0, destination.backupCount)
        assertEquals(SyncStatus.DONE, store.items.getValue("item_1").localStatus)
    }

    @Test
    fun lowStorage_shouldStopBeforeDownload() = runBlocking {
        val source = FakeMediaSource(items = listOf(item()))
        val store = FakeSyncItemStore()
        val phases = mutableListOf<SyncPhase>()
        val summary = orchestrator(source, store, availableBytes = 99L).runSync(
            minFreeSpaceBytes = 100L,
            onProgress = { phases += it.phase },
        )

        assertTrue(summary.stoppedDueToLowStorage)
        assertTrue(phases.contains(SyncPhase.STOPPED_LOW_STORAGE))
        assertEquals(0, source.downloadCount)
        assertTrue(store.items.isEmpty())
    }

    @Test
    fun downloadSessionExpired_shouldUseSavedCredentialsFallback() = runBlocking {
        val saved = SourceCredentials("saved", "password")
        val credentials = FakeCredentialStore().apply { saveCredentials(saved) }
        val source = FakeMediaSource(items = listOf(item()))
        source.downloadHandler = { mediaItem, destinationFile ->
            if (source.downloadCount == 1) {
                throw SourceException.SessionExpired("Session expired")
            }
            destinationFile.writeBytes("content".toByteArray())
            DownloadResult(destinationFile, destinationFile.length(), destinationFile.length())
        }
        val store = FakeSyncItemStore()
        val summary = orchestrator(source, store, credentials = credentials).runSync()

        assertEquals(1, summary.successCount)
        assertEquals(2, source.authCount)
        assertEquals(2, source.downloadCount)
        assertEquals(saved, source.lastAuthenticatedCredentials)
        assertFalse(summary.sessionExpired)
    }

    @Test
    fun fetchSessionExpired_shouldNotSetFlagAfterSuccessfulReauthentication() = runBlocking {
        val saved = SourceCredentials("saved", "password")
        val credentials = FakeCredentialStore().apply { saveCredentials(saved) }
        val source = FakeMediaSource(items = listOf(item()))
        var fetchCount = 0
        source.fetchHandler = {
            fetchCount++
            if (fetchCount == 1) throw SourceException.SessionExpired("Session expired")
            listOf(item())
        }
        val store = FakeSyncItemStore()

        val summary = orchestrator(source, store, credentials = credentials).runSync()

        assertEquals(1, summary.successCount)
        assertEquals(2, fetchCount)
        assertEquals(2, source.authCount)
        assertFalse(summary.sessionExpired)
    }

    @Test
    fun fetchSessionExpired_shouldSetFlagWhenReauthenticationFails() = runBlocking {
        val saved = SourceCredentials("saved", "password")
        val credentials = FakeCredentialStore().apply { saveCredentials(saved) }
        val source = FakeMediaSource(items = emptyList())
        var authCount = 0
        source.authenticateHandler = {
            authCount++
            if (authCount >= 2) throw SourceException.AuthenticationFailed("Authentication failed")
        }
        source.fetchHandler = { throw SourceException.SessionExpired("Session expired") }
        val store = FakeSyncItemStore()

        val summary = orchestrator(source, store, credentials = credentials).runSync()

        assertEquals(1, summary.failedCount)
        assertTrue(summary.sessionExpired)
        assertEquals(2, authCount)
    }

    @Test
    fun retryFailedOnly_shouldRestoreFailedItemsWithoutFetching() = runBlocking {
        val source = FakeMediaSource(items = emptyList())
        val store = FakeSyncItemStore().apply {
            items["failed_item"] = stored("failed_item", SyncStatus.FAILED)
        }
        val summary = orchestrator(source, store).runSync(mode = SyncMode.RetryFailedOnly)

        assertEquals(1, summary.successCount)
        assertTrue(source.fetchQueries.isEmpty())
        assertEquals(SyncStatus.DONE, store.items.getValue("failed_item").localStatus)
    }

    @Test
    fun cancellation_shouldRollbackToPending() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val source = FakeMediaSource(items = listOf(item("cancel_item")))
        source.downloadHandler = { _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        val store = FakeSyncItemStore()
        val orchestrator = orchestrator(source, store)
        var cancelled: Throwable? = null
        val job = launch {
            try {
                orchestrator.runSync()
            } catch (e: CancellationException) {
                cancelled = e
                throw e
            }
        }

        started.await()
        job.cancelAndJoin()

        assertTrue(cancelled is CancellationException)
        assertEquals(SyncStatus.PENDING, store.items.getValue("cancel_item").localStatus)
    }

    @Test
    fun cancellationDuringFailedRetry_shouldRestoreFailedStatus() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val source = FakeMediaSource(items = emptyList())
        source.downloadHandler = { _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        val store = FakeSyncItemStore().apply {
            items["failed_item"] = stored("failed_item", SyncStatus.FAILED)
                .copy(errorMessage = "previous failure")
        }
        val orchestrator = orchestrator(source, store)
        val job = launch {
            orchestrator.runSync(mode = SyncMode.RetryFailedOnly)
        }

        started.await()
        job.cancelAndJoin()

        val restored = store.items.getValue("failed_item")
        assertEquals(SyncStatus.FAILED, restored.localStatus)
        assertEquals("previous failure", restored.errorMessage)
    }

    @Test
    fun previewSync_shouldCountPendingMediaWithoutWritingOrDownloading() = runBlocking {
        val newPhoto = item("new_photo").copy(expectedFileSize = 100L)
        val newVideo = item("new_video").copy(
            mediaType = MediaType.VIDEO,
            mimeType = "video/mp4",
            expectedFileSize = 200L,
        )
        val done = item("done_item").copy(expectedFileSize = 999L)
        val source = FakeMediaSource(items = listOf(newPhoto, newVideo, done))
        val store = FakeSyncItemStore().apply {
            items["done_item"] = stored("done_item", SyncStatus.DONE)
        }
        val originalItems = store.items.toMap()

        val preview = orchestrator(source, store).previewSync(
            filter = SyncFilter(enabledBoards = setOf(BoardType.REPORT)),
            mode = SyncMode.ManualFromDate(1_000L),
        )

        assertEquals(3, preview.totalMatched)
        assertEquals(1, preview.alreadySyncedCount)
        assertEquals(2, preview.pendingDownloadCount)
        assertEquals(1, preview.photoCount)
        assertEquals(1, preview.videoCount)
        assertEquals(300L, preview.estimatedBytes)
        assertEquals(0, source.downloadCount)
        assertEquals(originalItems, store.items)
    }

    @Test
    fun autoIncrementalFridayToMonday_shouldKeepFourDayLookbackCutoff() = runBlocking {
        val fridaySuccess = java.time.ZonedDateTime.parse("2024-01-19T22:00:00Z")
            .toInstant().toEpochMilli()
        val saturday = java.time.ZonedDateTime.parse("2024-01-20T12:00:00Z")
            .toInstant().toEpochMilli()
        val sunday = java.time.ZonedDateTime.parse("2024-01-21T12:00:00Z")
            .toInstant().toEpochMilli()
        val old = java.time.ZonedDateTime.parse("2024-01-15T12:00:00Z")
            .toInstant().toEpochMilli()
        val candidates = listOf(
            item("sunday").copy(takenAtMillis = sunday),
            item("saturday").copy(takenAtMillis = saturday),
            item("old").copy(takenAtMillis = old),
        )
        val source = FakeMediaSource(items = emptyList())
        source.fetchHandler = { query ->
            val cutoff = query.cutoffMillis!!
            val result = mutableListOf<MediaItem>()
            for (candidate in candidates) {
                if (candidate.takenAtMillis < cutoff) break
                result += candidate
            }
            result
        }
        source.downloadHandler = { mediaItem, destinationFile ->
            destinationFile.writeBytes(mediaItem.mediaId.toByteArray())
            DownloadResult(destinationFile, destinationFile.length(), destinationFile.length())
        }
        val store = FakeSyncItemStore()

        val summary = orchestrator(source, store).runSync(
            mode = SyncMode.AutoIncremental(
                lastSuccessAtMillis = fridaySuccess,
                fallbackStartDateMillis = 0L,
                lookbackDays = 4,
            ),
        )

        val expected = fridaySuccess - 4L * 86_400_000L
        assertEquals(expected, source.fetchQueries.single().cutoffMillis)
        assertEquals(2, summary.successCount)
        assertEquals(setOf("saturday", "sunday"), store.items.keys)
        assertEquals(2, source.downloadCount)
    }

    @Test
    fun retryFailedOnlyLowStorage_shouldStopWithoutTouchingDoneItems() = runBlocking {
        val source = FakeMediaSource(items = emptyList())
        val store = FakeSyncItemStore().apply {
            items["failed_item"] = stored("failed_item", SyncStatus.FAILED)
            items["done_item"] = stored("done_item", SyncStatus.DONE)
        }
        val phases = mutableListOf<SyncPhase>()

        val summary = orchestrator(source, store, availableBytes = 99L).runSync(
            mode = SyncMode.RetryFailedOnly,
            minFreeSpaceBytes = 100L,
            onProgress = { phases += it.phase },
        )

        assertTrue(summary.stoppedDueToLowStorage)
        assertTrue(phases.contains(SyncPhase.STOPPED_LOW_STORAGE))
        assertEquals(0, source.downloadCount)
        assertEquals(SyncStatus.FAILED, store.items.getValue("failed_item").localStatus)
        assertEquals(SyncStatus.DONE, store.items.getValue("done_item").localStatus)
    }

    @Test
    fun runStore_autoIncrementalAllSkipped_shouldRecordSuccessWithSkippedCount() = runBlocking {
        val source = FakeMediaSource(items = listOf(item("item_1")))
        val store = FakeSyncItemStore().apply {
            items["item_1"] = stored("item_1", SyncStatus.DONE)
        }
        val runStore = FakeSyncRunStore()

        orchestrator(source, store, runStore = runStore).runSync(
            mode = SyncMode.AutoIncremental(
                lastSuccessAtMillis = 1_000_000L,
                fallbackStartDateMillis = 0L,
            )
        )

        assertEquals(1, runStore.records.size)
        val record = runStore.records[0]
        assertEquals(SyncTriggerType.AUTO, record.triggerType)
        assertEquals(SyncRunStatus.SUCCESS, record.status)
        assertEquals(0, record.successCount)
        assertEquals(1, record.skippedCount)
        assertEquals(0, record.failedCount)
    }

    @Test
    fun runStore_manualFromDateNoNewItems_shouldRecordSuccess() = runBlocking {
        val source = FakeMediaSource(items = emptyList())
        val store = FakeSyncItemStore()
        val runStore = FakeSyncRunStore()

        orchestrator(source, store, runStore = runStore).runSync(
            mode = SyncMode.ManualFromDate(1234L)
        )

        assertEquals(1, runStore.records.size)
        val record = runStore.records[0]
        assertEquals(SyncTriggerType.MANUAL, record.triggerType)
        assertEquals(SyncRunStatus.SUCCESS, record.status)
        assertEquals(0, record.totalCount)
        assertEquals(0, record.successCount)
        assertEquals(0, record.skippedCount)
        assertEquals(0, record.failedCount)
    }

    @Test
    fun runStore_lowStorageStop_shouldRecordStoppedLowStorage() = runBlocking {
        val source = FakeMediaSource(items = listOf(item()))
        val store = FakeSyncItemStore()
        val runStore = FakeSyncRunStore()

        orchestrator(source, store, availableBytes = 99L, runStore = runStore).runSync(
            minFreeSpaceBytes = 100L,
        )

        assertEquals(1, runStore.records.size)
        val record = runStore.records[0]
        assertEquals(SyncRunStatus.STOPPED_LOW_STORAGE, record.status)
    }

    @Test
    fun runStore_sessionExpired_shouldRecordSessionExpired() = runBlocking {
        val saved = SourceCredentials("saved", "password")
        val credentials = FakeCredentialStore().apply { saveCredentials(saved) }
        val source = FakeMediaSource(items = emptyList())
        var authCount = 0
        source.authenticateHandler = {
            authCount++
            if (authCount >= 2) throw SourceException.AuthenticationFailed("Authentication failed")
        }
        source.fetchHandler = { throw SourceException.SessionExpired("Session expired") }
        val store = FakeSyncItemStore()
        val runStore = FakeSyncRunStore()

        orchestrator(source, store, credentials = credentials, runStore = runStore).runSync()

        assertEquals(1, runStore.records.size)
        val record = runStore.records[0]
        assertEquals(SyncRunStatus.SESSION_EXPIRED, record.status)
    }

    @Test
    fun runStore_cancellation_shouldRecordCancelled() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val source = FakeMediaSource(items = listOf(item("cancel_item")))
        source.downloadHandler = { _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        val store = FakeSyncItemStore()
        val runStore = FakeSyncRunStore()
        val orchestrator = orchestrator(source, store, runStore = runStore)
        val job = launch {
            try {
                orchestrator.runSync()
            } catch (e: CancellationException) {
                throw e
            }
        }

        started.await()
        job.cancelAndJoin()

        assertEquals(1, runStore.records.size)
        val record = runStore.records[0]
        assertEquals(SyncRunStatus.CANCELLED, record.status)
    }

    private class FakeSyncRunStore : SyncRunStore {
        val records = mutableListOf<SyncRunRecord>()
        override suspend fun recordRun(record: SyncRunRecord): Long {
            records += record
            return records.size.toLong()
        }
    }

    private class FakeCredentialStore : CredentialStore {
        private var credentials: SourceCredentials? = null
        private var cookies: String? = null
        override fun saveCredentials(credentials: SourceCredentials) { this.credentials = credentials }
        override fun getCredentials(): SourceCredentials? = credentials
        override fun clearCredentials() { credentials = null }
        override fun saveCookies(cookiesJson: String) { cookies = cookiesJson }
        override fun getCookies(): String? = cookies
        override fun clearCookies() { cookies = null }
    }

    private class FakeMediaSource(
        private val items: List<MediaItem>,
    ) : MediaSource {
        override val sourceType: String = "kidsnote"
        val fetchQueries = mutableListOf<MediaQuery>()
        var authCount = 0
        var downloadCount = 0
        var lastAuthenticatedCredentials: SourceCredentials? = null
        var authenticateHandler: suspend (SourceCredentials) -> Unit = {}
        var fetchHandler: suspend (MediaQuery) -> List<MediaItem> = { items }
        var downloadHandler: suspend (MediaItem, File) -> DownloadResult = { mediaItem, destinationFile ->
            destinationFile.writeBytes("content".toByteArray())
            DownloadResult(destinationFile, destinationFile.length(), destinationFile.length())
        }

        override suspend fun authenticate(credentials: SourceCredentials) {
            authCount++
            lastAuthenticatedCredentials = credentials
            authenticateHandler(credentials)
        }

        override suspend fun fetchChildren() = emptyList<com.personal.bebesync.data.source.ChildProfile>()

        override suspend fun fetchMediaItems(query: MediaQuery): List<MediaItem> {
            fetchQueries += query
            return fetchHandler(query)
        }

        override suspend fun downloadToFile(item: MediaItem, destinationFile: File): DownloadResult {
            downloadCount++
            return downloadHandler(item, destinationFile)
        }
    }

    private class FakeDestination(
        private val type: DestinationType = DestinationType.LOCAL_GALLERY,
    ) : BackupDestination {
        override val destinationType: DestinationType = type
        override val isCloudDestination: Boolean = type != DestinationType.LOCAL_GALLERY
        var backupCount = 0
        override suspend fun isEnabled(): Boolean = true
        override suspend fun backup(payload: BackupPayload): BackupResult {
            backupCount++
            return BackupResult(
                destinationType = type,
                remoteOrLocalUri = "mock://uri/${payload.item.mediaId}",
                verifiedBytes = payload.fileSize,
                expectedBytes = payload.fileSize,
            )
        }
    }

    private class FakeSyncItemStore : SyncItemStore {
        val items = linkedMapOf<String, StoredSyncItem>()

        override suspend fun insertIgnore(item: StoredSyncItem): Long {
            if (items.containsKey(item.mediaId)) return -1L
            items[item.mediaId] = item
            return items.size.toLong()
        }

        override suspend fun findByMediaId(mediaId: String): StoredSyncItem? = items[mediaId]

        override suspend fun findBySha256AndLocalStatus(
            sha256: String,
            status: SyncStatus,
        ): StoredSyncItem? = items.values.firstOrNull { it.sha256 == sha256 && it.localStatus == status }

        override suspend fun findByLocalStatus(status: SyncStatus): List<StoredSyncItem> =
            items.values.filter { it.localStatus == status }

        override suspend fun findLocalCleanupCandidates(downloadedBeforeMillis: Long): List<StoredSyncItem> =
            items.values.filter {
                it.localStatus == SyncStatus.DONE && it.localDeletedAtMillis == null &&
                        it.localUri != null && (it.downloadedAtMillis ?: it.updatedAtMillis) <= downloadedBeforeMillis
            }

        override suspend fun updateLocalStatus(
            mediaId: String,
            status: SyncStatus,
            sha256: String?,
            fileSize: Long,
            localUri: String?,
            downloadedAtMillis: Long?,
            errorMessage: String?,
            updatedAtMillis: Long,
        ) {
            val old = items.getValue(mediaId)
            items[mediaId] = old.copy(
                localStatus = status,
                sha256 = sha256 ?: old.sha256,
                fileSize = if (fileSize > 0L) fileSize else old.fileSize,
                localUri = localUri ?: old.localUri,
                downloadedAtMillis = downloadedAtMillis ?: old.downloadedAtMillis,
                errorMessage = errorMessage,
                updatedAtMillis = updatedAtMillis,
            )
        }

        override suspend fun markLocalDeleted(
            mediaId: String,
            deletedAtMillis: Long,
            updatedAtMillis: Long,
        ) {
            items[mediaId] = items.getValue(mediaId).copy(
                localDeletedAtMillis = deletedAtMillis,
                updatedAtMillis = updatedAtMillis,
            )
        }
    }
}
