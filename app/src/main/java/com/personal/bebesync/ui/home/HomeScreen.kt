package com.personal.bebesync.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.personal.bebesync.domain.model.SyncPhase
import com.personal.bebesync.domain.model.SyncRunRecord
import com.personal.bebesync.domain.model.SyncRunStatus
import com.personal.bebesync.domain.model.SyncTriggerType
import com.personal.bebesync.ui.AppViewModel
import com.personal.bebesync.ui.components.TossBadge
import com.personal.bebesync.ui.components.TossCard
import com.personal.bebesync.ui.components.TossDivider
import com.personal.bebesync.ui.components.TossPrimaryButton
import com.personal.bebesync.ui.components.TossProgressBar
import com.personal.bebesync.ui.components.TossSecondaryButton
import com.personal.bebesync.ui.theme.tossColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun HomeScreen(viewModel: AppViewModel) {
    val state by viewModel.uiState.collectAsState()
    val colors = MaterialTheme.tossColors

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(20.dp),
    ) {
        // 헤더
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "BebeSync",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textTertiary,
                )
                Text(
                    text = "우리 아이 사진 백업",
                    style = MaterialTheme.typography.headlineLarge,
                    color = colors.textPrimary,
                )
            }
        }

        // 업데이트 배너
        state.availableUpdate?.let { update ->
            item {
                UpdateBanner(
                    update = update,
                    isDownloading = state.isDownloadingUpdate,
                    progress = state.updateDownloadProgress,
                    downloadedApkPath = state.downloadedApkPath,
                    statusMessage = state.updateStatusMessage,
                    onDownloadAndInstall = viewModel::downloadAndInstallUpdate,
                )
            }
        }

        // 히어로 현황 카드
        item {
            TossCard {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(
                                text = "${state.doneCount}장",
                                style = MaterialTheme.typography.headlineLarge,
                                color = colors.textPrimary,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "안전하게 백업됨",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.textSecondary,
                            )
                        }
                        val autoBackupText = if (state.settings.autoBackupEnabled) "자동 백업 ON" else "자동 백업 OFF"
                        TossBadge(
                            text = autoBackupText,
                            backgroundColor = if (state.settings.autoBackupEnabled) colors.successBg else colors.canvas,
                            contentColor = if (state.settings.autoBackupEnabled) colors.success else colors.textTertiary,
                        )
                    }

                    TossDivider()

                    // 보조 칩들
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        InfoChip(label = "저장 경로", value = state.settings.saveBasePath)
                        InfoChip(label = "기준 날짜", value = state.startDateText)
                        InfoChip(
                            label = "폴더 방식",
                            value = if (state.settings.useYearMonthSubfolders) "연/월 하위 폴더" else "단일 Flat 폴더"
                        )
                        state.nextAutoBackupMillis?.let { nextMillis ->
                            InfoChip(
                                label = "다음 자동 백업",
                                value = formatDateTime(nextMillis)
                            )
                        }
                    }

                    TossDivider()

                    // 미니 통계
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        MiniStat(label = "전체", value = state.totalCount.toString(), color = colors.textPrimary)
                        MiniStat(label = "완료", value = state.doneCount.toString(), color = colors.success)
                        MiniStat(label = "실패", value = state.failedCount.toString(), color = colors.error)
                    }
                }
            }
        }

        // 최근 실행 한 줄 요약 (백그라운드 자동 백업 결과 확인용)
        state.latestSyncRun?.let { run ->
            item {
                LatestRunSummary(run = run)
            }
        }

        // 액션 버튼들
        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TossPrimaryButton(
                    text = "지금 백업하기",
                    onClick = viewModel::startManualSync,
                    enabled = !state.isSyncing,
                )
                TossSecondaryButton(
                    text = "백업 대상 미리보기",
                    onClick = viewModel::loadPreview,
                    enabled = !state.isSyncing && !state.isPreviewLoading,
                )
            }
        }

        // 상태/오류 배너
        state.errorMessage?.let { error ->
            item {
                TossCard {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.error,
                    )
                }
            }
        }

        // 진행률 카드
        if (state.isSyncing) {
            item {
                TossCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = syncStatusText(
                                    state.syncProgress.phase,
                                    state.syncProgress.currentItem,
                                    state.syncProgress.totalItems
                                ),
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.textPrimary,
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${state.syncProgress.currentItem}/${state.syncProgress.totalItems}",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                                maxLines = 1,
                            )
                        }
                        TossProgressBar(progress = state.syncProgress.progressPercent / 100f)
                        TossSecondaryButton(
                            text = "중지",
                            onClick = viewModel::cancelSync,
                        )
                    }
                }
            }
        }

        // 미리보기 결과 카드
        state.preview?.let { preview ->
            item {
                TossCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = "백업 대상 미리보기",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.textPrimary,
                        )
                        TossDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                        ) {
                            PreviewStat(modifier = Modifier.weight(1f), label = "사진", value = "${preview.photoCount}장")
                            PreviewStat(modifier = Modifier.weight(1f), label = "영상", value = "${preview.videoCount}개")
                            PreviewStat(modifier = Modifier.weight(1f), label = "기백업", value = "${preview.alreadySyncedCount}건")
                            PreviewStat(
                                modifier = Modifier.weight(1f),
                                label = "예상 용량",
                                value = "${preview.estimatedBytes / (1024L * 1024L)}MB"
                            )
                        }
                    }
                }
            }
        }

        // 최근 결과
        state.lastSummary?.let { summary ->
            item {
                TossCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        MiniStat(label = "성공", value = summary.successCount.toString(), color = colors.success)
                        MiniStat(label = "실패", value = summary.failedCount.toString(), color = colors.error)
                        MiniStat(label = "건너뜀", value = summary.skippedCount.toString(), color = colors.textTertiary)
                    }
                }
            }
        }
    }
}

@Composable
private fun LatestRunSummary(run: SyncRunRecord) {
    val colors = MaterialTheme.tossColors
    val triggerLabel = when (run.triggerType) {
        SyncTriggerType.AUTO -> "자동 백업"
        SyncTriggerType.MANUAL -> "수동 백업"
        SyncTriggerType.RETRY -> "실패 재시도"
    }
    val summaryText = when {
        run.status == SyncRunStatus.SUCCESS && run.successCount == 0 && run.skippedCount > 0 ->
            "건너뜀 ${run.skippedCount}건"
        run.status == SyncRunStatus.SUCCESS && run.totalCount == 0 ->
            "새 게시물 없음"
        run.status == SyncRunStatus.SUCCESS ->
            "성공 ${run.successCount}건 · 건너뜀 ${run.skippedCount}건"
        run.status == SyncRunStatus.PARTIAL_FAILED ->
            "성공 ${run.successCount}건 · 실패 ${run.failedCount}건"
        run.status == SyncRunStatus.STOPPED_LOW_STORAGE ->
            "용량 부족으로 중단"
        run.status == SyncRunStatus.SESSION_EXPIRED ->
            "세션 만료"
        run.status == SyncRunStatus.CANCELLED ->
            "취소됨"
        run.status == SyncRunStatus.FAILED ->
            if (run.failedCount > 0) "백업 실패 (실패 ${run.failedCount}건)" else "백업 실패"
        else -> ""
    }
    val statusColor = when (run.status) {
        SyncRunStatus.SUCCESS -> colors.success
        SyncRunStatus.PARTIAL_FAILED -> colors.warning
        SyncRunStatus.FAILED -> colors.error
        SyncRunStatus.STOPPED_LOW_STORAGE -> colors.warning
        SyncRunStatus.SESSION_EXPIRED -> colors.error
        SyncRunStatus.CANCELLED -> colors.textSecondary
    }
    val dateText = formatShortDateTime(run.startedAtMillis)

    TossCard {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // 1줄: "최근 실행" + 일시
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "최근 실행",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textTertiary,
                )
                Text(
                    text = dateText,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textTertiary,
                )
            }
            // 2줄: 실행 유형 + 요약
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = triggerLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textSecondary,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = statusColor,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                    textAlign = TextAlign.End,
                )
            }
        }
    }
}

@Composable
private fun UpdateBanner(
    update: com.personal.bebesync.domain.model.AppUpdateInfo,
    isDownloading: Boolean,
    progress: Float,
    downloadedApkPath: String?,
    statusMessage: String?,
    onDownloadAndInstall: () -> Unit,
) {
    val colors = MaterialTheme.tossColors
    val isInstallReady = downloadedApkPath != null && !isDownloading
    TossCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TossBadge(
                    text = "업데이트",
                    backgroundColor = colors.primarySoft,
                    contentColor = colors.primary,
                )
                Text(
                    text = "새 버전 ${update.tagName} 출시",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textSecondary,
                )
            }
            Text(
                text = update.releaseNotes.take(200),
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (isDownloading) {
                TossProgressBar(progress = progress)
                Text(
                    text = "다운로드 중... ${"%.0f".format(progress * 100)}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textTertiary,
                )
            } else if (!statusMessage.isNullOrBlank()) {
                Text(
                    text = statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
            }
            TossPrimaryButton(
                text = if (isInstallReady) "설치하기" else "지금 업데이트",
                onClick = onDownloadAndInstall,
                enabled = !isDownloading,
            )
        }
    }
}

@Composable
private fun InfoChip(label: String, value: String) {
    val colors = MaterialTheme.tossColors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textTertiary,
            maxLines = 1,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textSecondary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun MiniStat(label: String, value: String, color: androidx.compose.ui.graphics.Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge,
            color = color,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.tossColors.textTertiary,
        )
    }
}

@Composable
private fun PreviewStat(
    modifier: Modifier = Modifier,
    label: String,
    value: String,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.tossColors.textPrimary,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.tossColors.textTertiary,
            maxLines = 1,
        )
    }
}

private fun syncStatusText(phase: SyncPhase, current: Int, total: Int): String = when (phase) {
    SyncPhase.AUTHENTICATING -> "로그인 확인 중..."
    SyncPhase.FETCHING_LIST -> "게시물 목록 조회 중..."
    SyncPhase.DOWNLOADING -> "다운로드 중..."
    SyncPhase.BACKING_UP -> "갤러리에 저장 중..."
    SyncPhase.IDLE -> "준비 중..."
    else -> "진행 중..."
}

private fun formatDateTime(millis: Long): String =
    DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm")
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(millis))

private fun formatShortDateTime(millis: Long): String =
    DateTimeFormatter.ofPattern("MM.dd HH:mm")
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(millis))
