package com.personal.bebesync.domain.engine

import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.domain.model.HistoryPostGroup

/**
 * StoredSyncItem 리스트를 게시물 단위로 그룹화하는 순수 Kotlin 엔진.
 * android.* / androidx.* / Room 엔티티 의존성 없음.
 */
object HistoryPostGrouper {

    private val POST_KEY_PATTERN = Regex("^(report|album|notice)_([^_]+)_(?:img|vid)_")

    /**
     * mediaId에서 postKey를 추출.
     * 표준 포맷: report_123_img_1 → report_123
     * 비표준 포맷: boardType_childId_takenDay_hash 형태.
     * postTitle/mediaId 평문은 postKey에 넣지 않고 SHA-256 앞 8자리를 사용한다
     * (postKey가 toString/로그를 통해 노출될 수 있으므로).
     */
    fun extractPostKey(item: StoredSyncItem): String {
        val match = POST_KEY_PATTERN.find(item.mediaId)
        if (match != null) {
            val prefix = match.groupValues[1]
            val postId = match.groupValues[2]
            return "${prefix}_${postId}"
        }
        val takenDay = java.time.Instant.ofEpochMilli(item.takenAtMillis)
            .atZone(java.time.ZoneId.systemDefault())
            .toLocalDate()
            .toString()
        val sensitivePart = item.postTitle.ifBlank { item.mediaId }
        val hash = HashUtils.sha256Hex(sensitivePart).take(8)
        return "${item.boardType.name}_${item.childId}_${takenDay}_$hash"
    }

    /**
     * StoredSyncItem 리스트를 게시물 단위로 그룹화.
     *
     * @param items 그룹화할 StoredSyncItem 리스트
     * @param filterStatus 상태 필터 (null이면 전체)
     * @return 게시물별 그룹 리스트 (takenAtMillis DESC, latestUpdatedAtMillis DESC 정렬)
     */
    fun group(
        items: List<StoredSyncItem>,
        filterStatus: SyncStatus? = null,
    ): List<HistoryPostGroup> {
        if (items.isEmpty()) return emptyList()

        // postKey로 그룹화
        val grouped = items.groupBy { extractPostKey(it) }

        val result = grouped.map { (postKey, groupItems) ->
            // 그룹 내 정렬: 이미지/-video 인터리빙 방지(mediaType.ordinal) → attachmentIndex → mediaId
            val sortedItems = groupItems.sortedWith(
                compareBy<StoredSyncItem>(
                    { it.mediaType.ordinal },
                    { it.attachmentIndex },
                    { it.mediaId },
                )
            )
            val first = sortedItems.first()
            HistoryPostGroup(
                postKey = postKey,
                boardType = first.boardType,
                childName = first.childName,
                postTitle = first.postTitle,
                takenAtMillis = first.takenAtMillis,
                latestUpdatedAtMillis = sortedItems.maxOf { it.updatedAtMillis },
                items = sortedItems,
            )
        }

        // 필터 적용
        val filtered = when (filterStatus) {
            null -> result
            SyncStatus.DONE -> result.filter { it.aggregateStatus == SyncStatus.DONE }
            SyncStatus.FAILED -> result.filter { it.failedCount > 0 }
            else -> result.filter { it.aggregateStatus == filterStatus }
        }

        // 그룹 목록 정렬: takenAtMillis DESC, latestUpdatedAtMillis DESC
        return filtered.sortedWith(
            compareByDescending<HistoryPostGroup> { it.takenAtMillis }
                .thenByDescending { it.latestUpdatedAtMillis }
        )
    }
}
