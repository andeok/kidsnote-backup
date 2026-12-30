package com.personal.bebesync.domain.engine

import com.personal.bebesync.data.destination.BackupDestination
import com.personal.bebesync.data.destination.BackupPayload
import com.personal.bebesync.data.destination.BackupResult
import com.personal.bebesync.data.destination.DestinationType
import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.data.source.MediaType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StorageCleanupGuardTest {

    private fun createTestItem(
        localStatus: SyncStatus = SyncStatus.DONE,
        myboxStatus: SyncStatus = SyncStatus.DONE,
        gdriveStatus: SyncStatus = SyncStatus.DONE,
        localDeletedAtMillis: Long? = null,
        updatedAtMillis: Long = System.currentTimeMillis() - 10 * 86_400_000L, // 10일 전
    ) = StoredSyncItem(
        mediaId = "test_1",
        sourceType = "kidsnote",
        childName = "아기",
        fileName = "test.jpg",
        mediaType = MediaType.IMAGE,
        mimeType = "image/jpeg",
        takenAtMillis = System.currentTimeMillis(),
        localStatus = localStatus,
        myboxStatus = myboxStatus,
        gdriveStatus = gdriveStatus,
        localDeletedAtMillis = localDeletedAtMillis,
        createdAtMillis = System.currentTimeMillis() - 20 * 86_400_000L,
        updatedAtMillis = updatedAtMillis,
    )

    private fun createMockDestination(type: DestinationType): BackupDestination {
        return object : BackupDestination {
            override val destinationType: DestinationType = type
            override val isCloudDestination: Boolean = type != DestinationType.LOCAL_GALLERY
            override suspend fun isEnabled(): Boolean = true
            override suspend fun backup(payload: BackupPayload): BackupResult {
                return BackupResult(type, "mock://uri", payload.fileSize, payload.fileSize)
            }
        }
    }

    @Test
    fun canSafelyDeleteLocal_shouldReturnFalseWhenNoCloudDestinations() {
        val item = createTestItem()
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = item,
            enabledCloudDestinations = emptyList(),
            retentionDays = 7,
            freeSpaceBytes = 1000L,
            thresholdBytes = 10000L,
        )
        assertFalse(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldReturnFalseWhenCloudNotDone() {
        val item = createTestItem(myboxStatus = SyncStatus.PENDING)
        val destinations = listOf(createMockDestination(DestinationType.MYBOX))
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = item,
            enabledCloudDestinations = destinations,
            retentionDays = 7,
            freeSpaceBytes = 1000L,
            thresholdBytes = 10000L,
        )
        assertFalse(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldReturnFalseWhenLocalNotDone() {
        val item = createTestItem(localStatus = SyncStatus.FAILED)
        val destinations = listOf(createMockDestination(DestinationType.MYBOX))
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = item,
            enabledCloudDestinations = destinations,
            retentionDays = 7,
            freeSpaceBytes = 1000L,
            thresholdBytes = 10000L,
        )
        assertFalse(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldReturnFalseWhenAlreadyDeleted() {
        val item = createTestItem(localDeletedAtMillis = System.currentTimeMillis())
        val destinations = listOf(createMockDestination(DestinationType.MYBOX))
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = item,
            enabledCloudDestinations = destinations,
            retentionDays = 7,
            freeSpaceBytes = 1000L,
            thresholdBytes = 10000L,
        )
        assertFalse(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldReturnFalseWhenRetentionNotMet() {
        val item = createTestItem(
            updatedAtMillis = System.currentTimeMillis() - 3 * 86_400_000L // 3일 전
        )
        val destinations = listOf(createMockDestination(DestinationType.MYBOX))
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = item,
            enabledCloudDestinations = destinations,
            retentionDays = 7,
            freeSpaceBytes = 1000L,
            thresholdBytes = 10000L,
        )
        assertFalse(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldReturnFalseWhenFreeSpaceAboveThreshold() {
        val item = createTestItem()
        val destinations = listOf(createMockDestination(DestinationType.MYBOX))
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = item,
            enabledCloudDestinations = destinations,
            retentionDays = 7,
            freeSpaceBytes = 20000L,
            thresholdBytes = 10000L,
        )
        assertFalse(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldReturnTrueWhenAllConditionsMet() {
        val item = createTestItem(
            updatedAtMillis = System.currentTimeMillis() - 10 * 86_400_000L // 10일 전
        )
        val destinations = listOf(createMockDestination(DestinationType.MYBOX))
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = item,
            enabledCloudDestinations = destinations,
            retentionDays = 7,
            freeSpaceBytes = 1000L,
            thresholdBytes = 10000L,
        )
        assertTrue(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldReturnTrueAtRetentionBoundary() {
        val now = System.currentTimeMillis()
        val item = createTestItem(
            updatedAtMillis = now - 7 * 86_400_000L // 정확히 7일 전
        )
        val destinations = listOf(createMockDestination(DestinationType.MYBOX))
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = item,
            enabledCloudDestinations = destinations,
            retentionDays = 7,
            freeSpaceBytes = 1000L,
            thresholdBytes = 10000L,
            nowMillis = now,
        )
        assertTrue(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldReturnFalseWhenFreeSpaceAtThreshold() {
        val item = createTestItem()
        val destinations = listOf(createMockDestination(DestinationType.MYBOX))
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = item,
            enabledCloudDestinations = destinations,
            retentionDays = 7,
            freeSpaceBytes = 10000L,
            thresholdBytes = 10000L,
        )
        assertFalse(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldHandleMultipleCloudDestinations() {
        val item = createTestItem(
            myboxStatus = SyncStatus.DONE,
            gdriveStatus = SyncStatus.DONE,
        )
        val destinations = listOf(
            createMockDestination(DestinationType.MYBOX),
            createMockDestination(DestinationType.GOOGLE_DRIVE),
        )
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = item,
            enabledCloudDestinations = destinations,
            retentionDays = 7,
            freeSpaceBytes = 1000L,
            thresholdBytes = 10000L,
        )
        assertTrue(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldReturnFalseWhenOneCloudNotDone() {
        val item = createTestItem(
            myboxStatus = SyncStatus.DONE,
            gdriveStatus = SyncStatus.FAILED,
        )
        val destinations = listOf(
            createMockDestination(DestinationType.MYBOX),
            createMockDestination(DestinationType.GOOGLE_DRIVE),
        )
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = item,
            enabledCloudDestinations = destinations,
            retentionDays = 7,
            freeSpaceBytes = 1000L,
            thresholdBytes = 10000L,
        )
        assertFalse(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldReturnFalseWhenOnlyLocalGalleryIsEnabled() {
        val result = StorageCleanupGuard.canSafelyDeleteLocal(
            item = createTestItem(),
            enabledCloudDestinations = listOf(createMockDestination(DestinationType.LOCAL_GALLERY)),
            retentionDays = 7,
            freeSpaceBytes = 1000L,
            thresholdBytes = 10000L,
        )
        assertFalse(result)
    }

    @Test
    fun canSafelyDeleteLocal_shouldRejectInvalidRetentionAndSpaceValues() {
        val item = createTestItem()
        val destinations = listOf(createMockDestination(DestinationType.MYBOX))

        assertFalse(StorageCleanupGuard.canSafelyDeleteLocal(item, destinations, 0, 1000L, 10000L))
        assertFalse(StorageCleanupGuard.canSafelyDeleteLocal(item, destinations, -1, 1000L, 10000L))
        assertFalse(StorageCleanupGuard.canSafelyDeleteLocal(item, destinations, 7, -1L, 10000L))
        assertFalse(StorageCleanupGuard.canSafelyDeleteLocal(item, destinations, 7, 1000L, 0L))
        assertFalse(StorageCleanupGuard.canSafelyDeleteLocal(item, destinations, 7, 1000L, -1L))
    }

    @Test
    fun canCleanupLocalV1_shouldRequireOptInAndRetention() {
        val now = System.currentTimeMillis()
        val oldItem = createTestItem().copy(
            localUri = "content://media/old",
            downloadedAtMillis = now - 10 * 86_400_000L,
        )
        assertFalse(StorageCleanupGuard.canCleanupLocalV1(oldItem, false, 7, now))
        assertFalse(StorageCleanupGuard.canCleanupLocalV1(oldItem, true, 30, now))
        assertFalse(StorageCleanupGuard.canCleanupLocalV1(oldItem, true, 0, now))
    }

    @Test
    fun canCleanupLocalV1_shouldRejectAlreadyDeletedOrMissingUri() {
        val now = System.currentTimeMillis()
        val oldItem = createTestItem().copy(
            localUri = "content://media/old",
            downloadedAtMillis = now - 10 * 86_400_000L,
        )
        assertFalse(StorageCleanupGuard.canCleanupLocalV1(oldItem.copy(localDeletedAtMillis = now), true, 7, now))
        assertFalse(StorageCleanupGuard.canCleanupLocalV1(oldItem.copy(localUri = null), true, 7, now))
        assertFalse(StorageCleanupGuard.canCleanupLocalV1(oldItem.copy(localUri = " "), true, 7, now))
    }

    @Test
    fun canCleanupLocalV1_shouldReturnTrueAtRetentionBoundary() {
        val now = System.currentTimeMillis()
        val item = createTestItem().copy(
            localStatus = SyncStatus.DONE,
            localUri = "content://media/done",
            downloadedAtMillis = now - 7 * 86_400_000L,
            localDeletedAtMillis = null,
        )
        assertTrue(StorageCleanupGuard.canCleanupLocalV1(item, true, 7, now))
    }

    @Test
    fun hasSufficientFreeSpace_shouldUseInclusiveThreshold() {
        assertTrue(StorageCleanupGuard.hasSufficientFreeSpace(100L, 100L))
        assertTrue(StorageCleanupGuard.hasSufficientFreeSpace(101L, 100L))
        assertTrue(StorageCleanupGuard.hasSufficientFreeSpace(0L, 0L))
        assertFalse(StorageCleanupGuard.hasSufficientFreeSpace(99L, 100L))
        assertFalse(StorageCleanupGuard.hasSufficientFreeSpace(-1L, 0L))
    }
}
