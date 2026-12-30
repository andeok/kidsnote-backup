package com.personal.bebesync.ui.history

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.data.source.MediaType
import com.personal.bebesync.domain.engine.StoredSyncItem
import com.personal.bebesync.ui.AppViewModel
import com.personal.bebesync.ui.components.TossBadge
import com.personal.bebesync.ui.components.TossBoardBadge
import com.personal.bebesync.ui.components.TossCard
import com.personal.bebesync.ui.components.TossDivider
import com.personal.bebesync.ui.components.TossStatusBadge
import com.personal.bebesync.ui.theme.tossColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun HistoryDetailScreen(
    viewModel: AppViewModel,
    postKey: String,
    onBack: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    val colors = MaterialTheme.tossColors
    val context = LocalContext.current
    val group = state.historyPostGroups.find { it.postKey == postKey }

    BackHandler(enabled = true) { onBack() }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(20.dp),
    ) {
        // 상단 바 (-group이 null이어도 항상 표시)
        item {
            DetailTopBar(onBack = onBack)
        }

        if (group == null) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "게시물을 찾을 수 없습니다",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.textTertiary,
                    )
                    TextButton(onClick = onBack) {
                        Text(
                            text = "목록으로 돌아가기",
                            color = colors.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        } else {
            // 게시물 요약 카드
            item {
                TossCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                                    text = formatDateLong(group.takenAtMillis),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TossStatusBadge(status = group.aggregateStatus)
                        }

                        Text(
                            text = group.postTitle.ifBlank { "제목 없는 게시물" },
                            style = MaterialTheme.typography.titleLarge,
                            color = colors.textPrimary,
                            fontWeight = FontWeight.Bold,
                        )

                        Text(
                            text = group.childName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textSecondary,
                        )

                        TossDivider()

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (group.photoCount > 0) {
                                SummaryItem(icon = Icons.Filled.Image, text = "사진 ${group.photoCount}장")
                            }
                            if (group.videoCount > 0) {
                                SummaryItem(icon = Icons.Filled.Videocam, text = "영상 ${group.videoCount}개")
                            }
                            val sizeMb = group.totalBytes / (1024.0 * 1024.0)
                            val sizeText = if (sizeMb >= 1.0) "${"%.1f".format(sizeMb)}MB" else "${group.totalBytes / 1024}KB"
                            Text(
                                text = "총 $sizeText",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        if (group.failedCount > 0) {
                            TextButton(
                                onClick = { viewModel.retryFailedItems() },
                                enabled = !state.isSyncing,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "실패 항목 다시 받기",
                                    color = colors.error,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }

            // 개별 미디어 리스트
            item {
                Text(
                    text = "미디어 목록",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.textPrimary,
                    fontWeight = FontWeight.Bold,
                )
            }

            item {
                TossCard {
                    Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                        group.items.forEachIndexed { index, item ->
                            if (index > 0) {
                                TossDivider(modifier = Modifier.padding(vertical = 4.dp))
                            }
                            MediaItemRow(
                                item = item,
                                onOpen = {
                                    openMedia(context, item)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailTopBar(onBack: () -> Unit) {
    val colors = MaterialTheme.tossColors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "뒤로가기",
                tint = colors.textPrimary,
            )
        }
        Text(
            text = "게시물 상세",
            style = MaterialTheme.typography.titleLarge,
            color = colors.textPrimary,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@Composable
private fun SummaryItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
) {
    val colors = MaterialTheme.tossColors
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.padding(end = 2.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun MediaItemRow(
    item: StoredSyncItem,
    onOpen: () -> Unit,
) {
    val colors = MaterialTheme.tossColors
    val isImage = item.mediaType == MediaType.IMAGE
    val canOpen = item.localStatus == SyncStatus.DONE &&
            item.localDeletedAtMillis == null &&
            !item.localUri.isNullOrBlank() &&
            item.localUri.startsWith("content://", ignoreCase = true)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            // 좌측 아이콘 원형 배지
            androidx.compose.material3.Surface(
                shape = androidx.compose.foundation.shape.CircleShape,
                color = if (isImage) colors.primarySoft else colors.warningBg,
                shadowElevation = 0.dp,
            ) {
                Icon(
                    imageVector = if (isImage) Icons.Filled.Image else Icons.Filled.Videocam,
                    contentDescription = null,
                    tint = if (isImage) colors.primary else colors.warning,
                    modifier = Modifier.padding(8.dp),
                )
            }

            // 중앙: 파일명 + 크기 + 상태
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = item.fileName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = formatFileSize(item.fileSize),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textTertiary,
                    )
                    if (item.localDeletedAtMillis != null) {
                        TossBadge(
                            text = "로컬 정리됨",
                            backgroundColor = colors.canvas,
                            contentColor = colors.textTertiary,
                        )
                    } else {
                        // 상태 기반 색상: 실패 항목은 에러 색상이 적용된다
                        TossStatusBadge(status = item.localStatus)
                    }
                }
                if (item.localStatus == SyncStatus.FAILED) {
                    Text(
                        text = "백업에 실패했습니다. 다시 시도해 주세요.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                    )
                }
            }
        }

        // 우측: 열기 버튼
        if (canOpen) {
            TextButton(onClick = onOpen) {
                Text(
                    text = "열기",
                    color = colors.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

private fun openMedia(context: Context, item: StoredSyncItem) {
    val uriString = item.localUri ?: return
    if (!uriString.startsWith("content://", ignoreCase = true)) return
    val mimeType = item.mimeType.ifBlank {
        if (item.mediaType == MediaType.VIDEO) "video/*" else "image/*"
    }
    try {
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse(uriString), mimeType)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // 열 수 있는 앱이 없음 — 조용히 무시
    } catch (_: SecurityException) {
        // 권한 없음 — 조용히 무시
    }
}

private fun formatFileSize(bytes: Long): String {
    return when {
        bytes >= 1024 * 1024 -> "%.1fMB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> "%.0fKB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}

private fun formatDateLong(millis: Long): String =
    DateTimeFormatter.ofPattern("yyyy년 M월 d일")
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(millis))
