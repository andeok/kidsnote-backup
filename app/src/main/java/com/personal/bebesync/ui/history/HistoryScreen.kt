package com.personal.bebesync.ui.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.domain.model.HistoryPostGroup
import com.personal.bebesync.domain.model.SyncRunRecord
import com.personal.bebesync.domain.model.SyncRunStatus
import com.personal.bebesync.domain.model.SyncTriggerType
import com.personal.bebesync.ui.AppViewModel
import com.personal.bebesync.ui.HistoryFilter
import com.personal.bebesync.ui.HistoryTab
import com.personal.bebesync.ui.components.TossBadge
import com.personal.bebesync.ui.components.TossBoardBadge
import com.personal.bebesync.ui.components.TossCard
import com.personal.bebesync.ui.components.TossFilterChip
import com.personal.bebesync.ui.components.TossStatusBadge
import com.personal.bebesync.ui.theme.tossColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun HistoryScreen(viewModel: AppViewModel) {
    val state by viewModel.uiState.collectAsState()
    val colors = MaterialTheme.tossColors

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(20.dp),
    ) {
        // 헤더
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "백업 이력",
                    style = MaterialTheme.typography.headlineLarge,
                    color = colors.textPrimary,
                )
                Text(
                    text = "게시물별·실행별로 백업 상태를 확인해요",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textSecondary,
                )
            }
        }

        // 2단 세그먼트 탭
        item {
            TossSegmentedControl(
                tabs = listOf("게시물별" to HistoryTab.POSTS, "실행 기록" to HistoryTab.RUNS),
                selectedTab = state.historyTab,
                onTabSelected = { viewModel.selectHistoryTab(it) },
            )
        }

        when (state.historyTab) {
            HistoryTab.POSTS -> {
                // 실패 배너: 탭하면 실패 항목 재시도 (동기화 중에는 비활성)
                if (state.failedCount > 0) {
                    item {
                        TossCard(
                            modifier = Modifier.alpha(if (state.isSyncing) 0.6f else 1f),
                            onClick = {
                                if (!state.isSyncing) viewModel.retryFailedItems()
                            },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "실패한 ${state.failedCount}건이 있어요",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.error,
                                )
                                TossBadge(
                                    text = if (state.isSyncing) "재시도 중..." else "다시 받기",
                                    backgroundColor = colors.errorBg,
                                    contentColor = colors.error,
                                )
                            }
                        }
                    }
                }

                // 필터 칩
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TossFilterChip(
                            text = "전체",
                            selected = state.historyFilter == HistoryFilter.ALL,
                            onClick = { viewModel.setHistoryFilter(HistoryFilter.ALL) },
                        )
                        TossFilterChip(
                            text = "완료",
                            selected = state.historyFilter == HistoryFilter.DONE,
                            onClick = { viewModel.setHistoryFilter(HistoryFilter.DONE) },
                        )
                        TossFilterChip(
                            text = "실패",
                            selected = state.historyFilter == HistoryFilter.FAILED,
                            onClick = { viewModel.setHistoryFilter(HistoryFilter.FAILED) },
                        )
                    }
                }

                // 빈 상태
                if (state.filteredHistoryPostGroups.isEmpty()) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Image,
                                contentDescription = null,
                                tint = colors.textTertiary,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                            Text(
                                text = "백업 이력이 없습니다",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textTertiary,
                            )
                        }
                    }
                }

                // 게시물별 카드 리스트
                items(state.filteredHistoryPostGroups, key = { it.postKey }) { group ->
                    HistoryPostCard(
                        group = group,
                        onClick = { viewModel.selectHistoryPost(group.postKey) },
                    )
                }
            }

            HistoryTab.RUNS -> {
                // 빈 상태
                if (state.syncRuns.isEmpty()) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Image,
                                contentDescription = null,
                                tint = colors.textTertiary,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                            Text(
                                text = "아직 실행 기록이 없어요",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textTertiary,
                            )
                        }
                    }
                }

                // 실행 기록 카드 리스트
                items(state.syncRuns, key = { it.id }) { run ->
                    SyncRunCard(run = run)
                }
            }
        }
    }
}

@Composable
private fun TossSegmentedControl(
    tabs: List<Pair<String, HistoryTab>>,
    selectedTab: HistoryTab,
    onTabSelected: (HistoryTab) -> Unit,
) {
    val colors = MaterialTheme.tossColors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp)),
        shape = RoundedCornerShape(12.dp),
        color = colors.canvas,
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tabs.forEach { (label, tab) ->
                val selected = selectedTab == tab
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp)),
                    shape = RoundedCornerShape(8.dp),
                    color = if (selected) colors.surface else colors.canvas,
                    shadowElevation = if (selected) 1.dp else 0.dp,
                    onClick = { onTabSelected(tab) },
                ) {
                    Text(
                        text = label,
                        modifier = Modifier.padding(vertical = 10.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) colors.textPrimary else colors.textSecondary,
                        maxLines = 1,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun HistoryPostCard(
    group: HistoryPostGroup,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.tossColors
    val dateText = formatDate(group.takenAtMillis)
    val mediaSummary = buildMediaSummary(group)
    val statusText = when (group.aggregateStatus) {
        SyncStatus.DONE -> "완료"
        SyncStatus.FAILED -> if (group.failedCount > 0) "실패 ${group.failedCount}" else "실패"
        SyncStatus.IN_PROGRESS -> "진행 중"
        else -> "대기"
    }

    TossCard(onClick = onClick) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // 상단: 게시판 배지 + 날짜 + 자녀명 (좌측, 좁은 화면 대비 축소) + 상태 배지 (우측)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TossBoardBadge(boardType = group.boardType.name)
                    Text(
                        text = dateText,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = group.childName,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // 상태 기반 색상으로 "실패 N"도 에러 색상이 적용된다
                TossStatusBadge(status = group.aggregateStatus, text = statusText)
            }

            // 중단: 게시물 제목
            Text(
                text = group.postTitle.ifBlank { "제목 없는 게시물" },
                style = MaterialTheme.typography.titleMedium,
                color = colors.textPrimary,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            // 하단: 미디어 요약 + 화살표
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = mediaSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = Icons.Filled.ChevronRight,
                    contentDescription = "상세 보기",
                    tint = colors.textTertiary,
                )
            }
        }
    }
}

@Composable
private fun SyncRunCard(run: SyncRunRecord) {
    val colors = MaterialTheme.tossColors
    val triggerLabel = when (run.triggerType) {
        SyncTriggerType.AUTO -> "자동 백업"
        SyncTriggerType.MANUAL -> "수동 백업"
        SyncTriggerType.RETRY -> "실패 재시도"
    }
    val triggerColor = when (run.triggerType) {
        SyncTriggerType.AUTO -> colors.primary to colors.primarySoft
        SyncTriggerType.MANUAL -> colors.textSecondary to colors.canvas
        SyncTriggerType.RETRY -> colors.warning to colors.warningBg
    }
    val statusLabel = when (run.status) {
        SyncRunStatus.SUCCESS -> "완료"
        SyncRunStatus.PARTIAL_FAILED -> "일부 실패"
        SyncRunStatus.FAILED -> "실패"
        SyncRunStatus.STOPPED_LOW_STORAGE -> "용량 부족"
        SyncRunStatus.SESSION_EXPIRED -> "세션 만료"
        SyncRunStatus.CANCELLED -> "취소됨"
    }
    val statusColor = when (run.status) {
        SyncRunStatus.SUCCESS -> colors.success to colors.successBg
        SyncRunStatus.PARTIAL_FAILED -> colors.warning to colors.warningBg
        SyncRunStatus.FAILED -> colors.error to colors.errorBg
        SyncRunStatus.STOPPED_LOW_STORAGE -> colors.warning to colors.warningBg
        SyncRunStatus.SESSION_EXPIRED -> colors.error to colors.errorBg
        SyncRunStatus.CANCELLED -> colors.textSecondary to colors.canvas
    }
    val summaryText = when {
        run.status == SyncRunStatus.SUCCESS && run.successCount == 0 && run.skippedCount > 0 ->
            "새 사진 없음 · 건너뜀 ${run.skippedCount}건"
        run.status == SyncRunStatus.SUCCESS && run.totalCount == 0 ->
            "새 게시물 없음"
        run.status == SyncRunStatus.SUCCESS ->
            "성공 ${run.successCount}건 · 건너뜀 ${run.skippedCount}건"
        run.status == SyncRunStatus.PARTIAL_FAILED ->
            "성공 ${run.successCount}건 · 실패 ${run.failedCount}건 · 건너뜀 ${run.skippedCount}건"
        run.status == SyncRunStatus.STOPPED_LOW_STORAGE ->
            "잔여 용량 부족으로 중단 (성공 ${run.successCount}건)"
        run.status == SyncRunStatus.SESSION_EXPIRED ->
            "세션 만료로 중단 — 다시 로그인해 주세요"
        run.status == SyncRunStatus.CANCELLED ->
            "사용자 요청으로 중지됨 (성공 ${run.successCount}건)"
        run.status == SyncRunStatus.FAILED ->
            if (run.failedCount > 0) "백업 실패 (실패 ${run.failedCount}건)" else "백업 실패"
        else -> ""
    }
    val durationText = formatDuration(run.durationMillis)
    val dateText = formatDateTime(run.startedAtMillis)

    TossCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // 상단: 실행 유형 배지 + 일시 + 상태 배지
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TossBadge(
                        text = triggerLabel,
                        backgroundColor = triggerColor.second,
                        contentColor = triggerColor.first,
                    )
                    Text(
                        text = dateText,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TossBadge(
                    text = statusLabel,
                    backgroundColor = statusColor.second,
                    contentColor = statusColor.first,
                )
            }

            // 중단: 요약 텍스트 (Bold 15sp)
            Text(
                text = summaryText,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textPrimary,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            // 하단: 소요 시간 + 오류 코드
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "소요 $durationText",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textTertiary,
                )
                run.errorMessage?.let { error ->
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private fun buildMediaSummary(group: HistoryPostGroup): String {
    val parts = mutableListOf<String>()
    if (group.photoCount > 0) parts.add("사진 ${group.photoCount}장")
    if (group.videoCount > 0) parts.add("영상 ${group.videoCount}개")
    val sizeMb = group.totalBytes / (1024.0 * 1024.0)
    val sizeText = if (sizeMb >= 1.0) "${"%.1f".format(sizeMb)}MB" else "${group.totalBytes / 1024}KB"
    parts.add(sizeText)
    return parts.joinToString(" · ")
}

private fun formatDate(millis: Long): String =
    DateTimeFormatter.ofPattern("yyyy.MM.dd")
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(millis))

private fun formatDateTime(millis: Long): String =
    DateTimeFormatter.ofPattern("MM.dd HH:mm")
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(millis))

private fun formatDuration(millis: Long): String {
    if (millis < 1000L) return "1초 미만"
    val seconds = millis / 1000.0
    return if (seconds < 60.0) {
        "%.1f초".format(seconds)
    } else {
        val minutes = (seconds / 60.0).toInt()
        val remainingSeconds = (seconds % 60.0).toInt()
        "${minutes}분 ${remainingSeconds}초"
    }
}
