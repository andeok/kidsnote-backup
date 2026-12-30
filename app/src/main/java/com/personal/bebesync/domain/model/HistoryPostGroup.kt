package com.personal.bebesync.domain.model

import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.data.source.BoardType
import com.personal.bebesync.data.source.MediaType
import com.personal.bebesync.domain.engine.StoredSyncItem

/**
 * 게시물 단위로 그룹화된 이력 데이터.
 * 순수 Kotlin 데이터 클래스로 android.* / Room 엔티티 의존성 없음.
 * items는 domain.engine.StoredSyncItem(이중 toString 마스킹 적용)을 사용한다.
 */
data class HistoryPostGroup(
    val postKey: String,
    val boardType: BoardType,
    val childName: String,
    val postTitle: String,
    val takenAtMillis: Long,
    val latestUpdatedAtMillis: Long,
    val items: List<StoredSyncItem>,
) {
    val totalCount: Int get() = items.size
    val photoCount: Int get() = items.count { it.mediaType == MediaType.IMAGE }
    val videoCount: Int get() = items.count { it.mediaType == MediaType.VIDEO }
    val doneCount: Int get() = items.count { it.localStatus == SyncStatus.DONE }
    val failedCount: Int get() = items.count { it.localStatus == SyncStatus.FAILED }
    val pendingCount: Int get() = items.count { it.localStatus == SyncStatus.PENDING }
    val totalBytes: Long get() = items.sumOf { it.fileSize }

    val aggregateStatus: SyncStatus
        get() = when {
            items.any { it.localStatus == SyncStatus.FAILED } -> SyncStatus.FAILED
            items.any { it.localStatus == SyncStatus.IN_PROGRESS } -> SyncStatus.IN_PROGRESS
            // 빈 리스트는 DONE이 아니어야 한다 (items.all {}는 true를 반환하므로 별도 방어)
            items.isNotEmpty() && items.all { it.localStatus == SyncStatus.DONE } -> SyncStatus.DONE
            else -> SyncStatus.PENDING
        }

    override fun toString(): String =
        "HistoryPostGroup(postKey=$postKey, boardType=$boardType, childName=***, postTitle=***, " +
                "takenAtMillis=$takenAtMillis, latestUpdatedAtMillis=$latestUpdatedAtMillis, " +
                "totalCount=$totalCount, photoCount=$photoCount, videoCount=$videoCount, " +
                "doneCount=$doneCount, failedCount=$failedCount, aggregateStatus=$aggregateStatus)"
}
