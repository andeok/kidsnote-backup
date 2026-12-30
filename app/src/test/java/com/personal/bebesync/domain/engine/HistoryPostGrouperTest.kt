package com.personal.bebesync.domain.engine

import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.data.source.BoardType
import com.personal.bebesync.data.source.MediaType
import com.personal.bebesync.domain.model.HistoryPostGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryPostGrouperTest {

    private fun createItem(
        mediaId: String,
        boardType: BoardType = BoardType.REPORT,
        childId: Long = 1L,
        childName: String = "아기",
        postTitle: String = "테스트 제목",
        attachmentIndex: Int = 1,
        mediaType: MediaType = MediaType.IMAGE,
        fileSize: Long = 1024L,
        takenAtMillis: Long = 1704067200000L, // 2024-01-01
        localStatus: SyncStatus = SyncStatus.DONE,
        updatedAtMillis: Long = 1704067200000L,
    ) = StoredSyncItem(
        mediaId = mediaId,
        sourceType = "kidsnote",
        childId = childId,
        childName = childName,
        boardType = boardType,
        postTitle = postTitle,
        attachmentIndex = attachmentIndex,
        fileName = "test_$mediaId.jpg",
        mediaType = mediaType,
        mimeType = if (mediaType == MediaType.IMAGE) "image/jpeg" else "video/mp4",
        fileSize = fileSize,
        takenAtMillis = takenAtMillis,
        localStatus = localStatus,
        createdAtMillis = takenAtMillis,
        updatedAtMillis = updatedAtMillis,
    )

    @Test
    fun group_shouldGroupSamePostImagesAndVideo() {
        val items = listOf(
            createItem("report_10_img_1", attachmentIndex = 1, mediaType = MediaType.IMAGE),
            createItem("report_10_img_2", attachmentIndex = 2, mediaType = MediaType.IMAGE),
            createItem("report_10_vid_1", attachmentIndex = 3, mediaType = MediaType.VIDEO),
        )

        val groups = HistoryPostGrouper.group(items)

        assertEquals(1, groups.size)
        val group = groups[0]
        assertEquals("report_10", group.postKey)
        assertEquals(3, group.totalCount)
        assertEquals(2, group.photoCount)
        assertEquals(1, group.videoCount)
        // 이미지가 먼저, attachmentIndex 순 정렬
        assertEquals(listOf(1, 2, 3), group.items.map { it.attachmentIndex })
    }

    @Test
    fun group_shouldSortImagesBeforeVideosRegardlessOfAttachmentIndex() {
        // 비디오 attachmentIndex가 더 빨라도 이미지가 먼저 정렬되도록(인터리빙 방지)
        val items = listOf(
            createItem("report_10_vid_1", attachmentIndex = 1, mediaType = MediaType.VIDEO),
            createItem("report_10_img_2", attachmentIndex = 2, mediaType = MediaType.IMAGE),
            createItem("report_10_img_1", attachmentIndex = 1, mediaType = MediaType.IMAGE),
        )

        val groups = HistoryPostGrouper.group(items)

        assertEquals(1, groups.size)
        assertEquals(
            listOf("report_10_img_1", "report_10_img_2", "report_10_vid_1"),
            groups[0].items.map { it.mediaId },
        )
    }

    @Test
    fun group_shouldSortItemsByAttachmentIndexThenMediaId() {
        val items = listOf(
            createItem("report_10_img_2", attachmentIndex = 2),
            createItem("report_10_img_1", attachmentIndex = 1),
            createItem("report_10_img_3", attachmentIndex = 1), // 같은 index, mediaId로 정렬
        )

        val groups = HistoryPostGrouper.group(items)

        assertEquals(1, groups.size)
        val sortedIds = groups[0].items.map { it.mediaId }
        assertEquals(
            listOf("report_10_img_1", "report_10_img_3", "report_10_img_2"),
            sortedIds,
        )
    }

    @Test
    fun group_shouldSeparateDifferentBoards() {
        val items = listOf(
            createItem("report_10_img_1", boardType = BoardType.REPORT),
            createItem("album_10_img_1", boardType = BoardType.ALBUM),
        )

        val groups = HistoryPostGrouper.group(items)

        assertEquals(2, groups.size)
        val postKeys = groups.map { it.postKey }.toSet()
        assertEquals(setOf("report_10", "album_10"), postKeys)
    }

    @Test
    fun group_shouldSortGroupsByTakenAtDesc() {
        val items = listOf(
            createItem("report_1_img_1", takenAtMillis = 1704067200000L), // 2024-01-01
            createItem("report_2_img_1", takenAtMillis = 1706745600000L), // 2024-02-01
            createItem("report_3_img_1", takenAtMillis = 1704153600000L), // 2024-01-02
        )

        val groups = HistoryPostGrouper.group(items)

        assertEquals(3, groups.size)
        assertEquals("report_2", groups[0].postKey) // 가장 최근
        assertEquals("report_3", groups[1].postKey)
        assertEquals("report_1", groups[2].postKey) // 가장 오래됨
    }

    @Test
    fun aggregateStatus_shouldBeFailedWhenAnyFailed() {
        val items = listOf(
            createItem("report_10_img_1", localStatus = SyncStatus.DONE),
            createItem("report_10_img_2", localStatus = SyncStatus.FAILED),
        )

        val groups = HistoryPostGrouper.group(items)

        assertEquals(1, groups.size)
        assertEquals(SyncStatus.FAILED, groups[0].aggregateStatus)
        assertEquals(1, groups[0].failedCount)
        assertEquals(1, groups[0].doneCount)
    }

    @Test
    fun aggregateStatus_shouldBeDoneWhenAllDone() {
        val items = listOf(
            createItem("report_10_img_1", localStatus = SyncStatus.DONE),
            createItem("report_10_img_2", localStatus = SyncStatus.DONE),
        )

        val groups = HistoryPostGrouper.group(items)

        assertEquals(1, groups.size)
        assertEquals(SyncStatus.DONE, groups[0].aggregateStatus)
    }

    @Test
    fun aggregateStatus_shouldNotBeDoneWhenItemsEmpty() {
        val group = HistoryPostGroup(
            postKey = "report_10",
            boardType = BoardType.REPORT,
            childName = "아기",
            postTitle = "제목",
            takenAtMillis = 1704067200000L,
            latestUpdatedAtMillis = 1704067200000L,
            items = emptyList(),
        )

        // items.all {}는 true를 반환하므로 빈 리스트는 DONE이 되어서는 안 된다
        assertNotEquals(SyncStatus.DONE, group.aggregateStatus)
        assertEquals(SyncStatus.PENDING, group.aggregateStatus)
    }

    @Test
    fun aggregateStatus_shouldBeInProgressWhenAnyInProgress() {
        val items = listOf(
            createItem("report_10_img_1", localStatus = SyncStatus.DONE),
            createItem("report_10_img_2", localStatus = SyncStatus.IN_PROGRESS),
        )

        val groups = HistoryPostGrouper.group(items)

        assertEquals(1, groups.size)
        assertEquals(SyncStatus.IN_PROGRESS, groups[0].aggregateStatus)
    }

    @Test
    fun filterDone_shouldReturnOnlyDoneGroups() {
        val items = listOf(
            createItem("report_10_img_1", localStatus = SyncStatus.DONE),
            createItem("report_20_img_1", localStatus = SyncStatus.FAILED),
        )

        val groups = HistoryPostGrouper.group(items, filterStatus = SyncStatus.DONE)

        assertEquals(1, groups.size)
        assertEquals("report_10", groups[0].postKey)
        assertEquals(SyncStatus.DONE, groups[0].aggregateStatus)
    }

    @Test
    fun filterFailed_shouldReturnGroupsWithFailures() {
        val items = listOf(
            createItem("report_10_img_1", localStatus = SyncStatus.DONE),
            createItem("report_10_img_2", localStatus = SyncStatus.FAILED),
            createItem("report_20_img_1", localStatus = SyncStatus.DONE),
        )

        val groups = HistoryPostGrouper.group(items, filterStatus = SyncStatus.FAILED)

        assertEquals(1, groups.size)
        assertEquals("report_10", groups[0].postKey)
        assertTrue(groups[0].failedCount > 0)
    }

    @Test
    fun extractPostKey_shouldUseStandardPattern() {
        val item = createItem("report_123_img_1")

        val key = HistoryPostGrouper.extractPostKey(item)

        assertEquals("report_123", key)
    }

    @Test
    fun extractPostKey_fallbackShouldNotExposePostTitlePlaintext() {
        val item = createItem(
            mediaId = "custom_media_id",
            boardType = BoardType.REPORT,
            childId = 42L,
            postTitle = "커스텀 제목",
            takenAtMillis = 1704067200000L,
        )

        val key = HistoryPostGrouper.extractPostKey(item)

        // postTitle 평문이 postKey에 노출되면 안 된다
        assertFalse(key.contains("커스텀 제목"))
        // boardType_childId_takenDay_hash8 형식이어야 한다
        assertTrue(
            key.matches(Regex("REPORT_42_\\d{4}-\\d{2}-\\d{2}_[0-9a-f]{8}")),
        )
    }

    @Test
    fun extractPostKey_fallbackWithBlankTitleShouldHashMediaId() {
        val item = createItem(
            mediaId = "custom_media_id",
            boardType = BoardType.ALBUM,
            childId = 99L,
            postTitle = "",
            takenAtMillis = 1704067200000L,
        )

        val key = HistoryPostGrouper.extractPostKey(item)

        // 빈 제목일 때 mediaId 평문도 노출되면 안 된다
        assertFalse(key.contains("custom_media_id"))
        assertTrue(
            key.matches(Regex("ALBUM_99_\\d{4}-\\d{2}-\\d{2}_[0-9a-f]{8}")),
        )
    }

    @Test
    fun fallbackGroup_toStringShouldNotExposePostTitle() {
        val item = createItem(
            mediaId = "custom_media_id",
            postTitle = "비밀 게시물 제목",
            childName = "비밀아이름",
        )

        val groups = HistoryPostGrouper.group(listOf(item))

        assertEquals(1, groups.size)
        val rendered = groups[0].toString()
        assertFalse(rendered.contains("비밀 게시물 제목"))
        assertFalse(rendered.contains("비밀아이름"))
        // postKey에도 평문이 없어야 한다
        assertFalse(groups[0].postKey.contains("비밀 게시물 제목"))
        assertTrue(rendered.contains("childName=***"))
        assertTrue(rendered.contains("postTitle=***"))
    }

    @Test
    fun toString_shouldMaskChildNameAndPostTitle() {
        val group = HistoryPostGroup(
            postKey = "report_10",
            boardType = BoardType.REPORT,
            childName = "비밀아이름",
            postTitle = "비밀제목",
            takenAtMillis = 1704067200000L,
            latestUpdatedAtMillis = 1704067200000L,
            items = emptyList(),
        )

        val rendered = group.toString()

        assertFalse(rendered.contains("비밀아이름"))
        assertFalse(rendered.contains("비밀제목"))
        assertTrue(rendered.contains("childName=***"))
        assertTrue(rendered.contains("postTitle=***"))
    }

    @Test
    fun group_shouldHandleEmptyList() {
        val groups = HistoryPostGrouper.group(emptyList())
        assertTrue(groups.isEmpty())
    }

    @Test
    fun totalBytes_shouldSumAllFileSizes() {
        val items = listOf(
            createItem("report_10_img_1", fileSize = 1000L),
            createItem("report_10_img_2", fileSize = 2000L),
            createItem("report_10_vid_1", fileSize = 5000L, mediaType = MediaType.VIDEO),
        )

        val groups = HistoryPostGrouper.group(items)

        assertEquals(1, groups.size)
        assertEquals(8000L, groups[0].totalBytes)
    }
}
