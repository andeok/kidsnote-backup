package com.personal.bebesync.domain.model

import com.personal.bebesync.data.source.BoardType

data class SyncFilter(
    val selectedChildIds: Set<Long> = emptySet(),
    val enabledBoards: Set<BoardType> = BoardType.entries.toSet(),
    val includeVideos: Boolean = true,
)

sealed class SyncMode {
    /**
     * 수동 날짜 지정 백업: 지정된 startDateMillis 이후 게시물을 끝까지 스캔한다.
     */
    data class ManualFromDate(
        val startDateMillis: Long,
    ) : SyncMode()

    /**
     * 자동 증분 백업: 최신순 조회 중 (마지막 성공 시각 - 4일) 이전 게시물을 만나면 조기 종료한다.
     */
    data class AutoIncremental(
        val lastSuccessAtMillis: Long?,
        val fallbackStartDateMillis: Long,
        val lookbackDays: Int = DEFAULT_AUTO_LOOKBACK_DAYS,
    ) : SyncMode() {
        fun effectiveCutoffMillis(): Long {
            val safeLookbackDays = lookbackDays.coerceAtLeast(0)
            val lookbackMillis = safeLookbackDays.toLong() * MILLIS_PER_DAY
            return if (lastSuccessAtMillis != null) {
                val incrementalCutoff = (lastSuccessAtMillis - lookbackMillis).coerceAtLeast(0L)
                maxOf(fallbackStartDateMillis, incrementalCutoff)
            } else {
                fallbackStartDateMillis
            }
        }
    }

    /**
     * 이력 화면에서 실패 항목만 재시도하는 모드.
     */
    data object RetryFailedOnly : SyncMode()

    companion object {
        const val DEFAULT_AUTO_LOOKBACK_DAYS = 4
        const val MILLIS_PER_DAY = 86_400_000L
    }
}

data class SyncPreview(
    val totalMatched: Int,
    val alreadySyncedCount: Int,
    val pendingDownloadCount: Int,
    val photoCount: Int,
    val videoCount: Int,
    val estimatedBytes: Long,
)
