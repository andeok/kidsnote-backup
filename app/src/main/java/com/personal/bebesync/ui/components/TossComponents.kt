package com.personal.bebesync.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.ui.theme.tossColors

// ============ TossCard ============

@Composable
fun TossCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.tossColors
    val shape = RoundedCornerShape(20.dp)
    val cardModifier = if (onClick != null) {
        modifier
            .clip(shape)
            .clickable { onClick() }
    } else {
        modifier
    }

    Surface(
        modifier = cardModifier,
        shape = shape,
        color = colors.surface,
        shadowElevation = 0.dp,
    ) {
        Box(modifier = Modifier.padding(20.dp)) {
            content()
        }
    }
}

// ============ TossPrimaryButton ============

@Composable
fun TossPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.tossColors
    Button(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp),
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.primary,
            contentColor = androidx.compose.ui.graphics.Color.White,
            disabledContainerColor = colors.primary.copy(alpha = 0.4f),
            disabledContentColor = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.6f),
        ),
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        Text(
            text = text,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

// ============ TossSecondaryButton ============

@Composable
fun TossSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.tossColors
    Button(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp),
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.primarySoft,
            contentColor = colors.primary,
            disabledContainerColor = colors.primarySoft.copy(alpha = 0.5f),
            disabledContentColor = colors.primary.copy(alpha = 0.4f),
        ),
        contentPadding = PaddingValues(horizontal = 16.dp),
    ) {
        Text(
            text = text,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

// ============ TossBadge ============

@Composable
fun TossBadge(
    text: String,
    modifier: Modifier = Modifier,
    backgroundColor: androidx.compose.ui.graphics.Color? = null,
    contentColor: androidx.compose.ui.graphics.Color? = null,
) {
    val colors = MaterialTheme.tossColors
    val bg = backgroundColor ?: colors.primarySoft
    val fg = contentColor ?: colors.primary

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        color = bg,
        shadowElevation = 0.dp,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1,
            softWrap = false,
        )
    }
}

// ============ TossProgressBar ============

@Composable
fun TossProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.tossColors
    LinearProgressIndicator(
        progress = { progress.coerceIn(0f, 1f) },
        modifier = modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(RoundedCornerShape(4.dp)),
        color = colors.primary,
        trackColor = colors.primarySoft,
    )
}

// ============ TossFilterChip ============

@Composable
fun TossFilterChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.tossColors
    val bg = if (selected) colors.primary else colors.surface
    val fg = if (selected) androidx.compose.ui.graphics.Color.White else colors.textSecondary
    val borderColor = if (selected) colors.primary else colors.divider

    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .clickable { onClick() },
        shape = RoundedCornerShape(20.dp),
        color = bg,
        border = androidx.compose.foundation.BorderStroke(1.dp, borderColor),
        shadowElevation = 0.dp,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg,
        )
    }
}

// ============ TossDivider ============

@Composable
fun TossDivider(modifier: Modifier = Modifier) {
    val colors = MaterialTheme.tossColors
    androidx.compose.material3.HorizontalDivider(
        modifier = modifier.fillMaxWidth(),
        color = colors.divider,
        thickness = 1.dp,
    )
}

// ============ TossStatusBadge ============

/** 상태별 기본 라벨. */
fun defaultStatusText(status: SyncStatus): String = when (status) {
    SyncStatus.DONE -> "완료"
    SyncStatus.FAILED -> "실패"
    SyncStatus.IN_PROGRESS -> "진행 중"
    SyncStatus.PENDING -> "대기"
    SyncStatus.SKIPPED -> "건너뜀"
}

/**
 * 상태(SyncStatus)로 색상을 결정하고, text는 별도 제공하거나 기본 라벨을 사용한다.
 * "실패 2"처럼 수량이 붙은 라벨에도 상태 기반 색상(error/errorBg)이 반드시 적용된다.
 */
@Composable
fun TossStatusBadge(
    status: SyncStatus,
    modifier: Modifier = Modifier,
    text: String = defaultStatusText(status),
) {
    val colors = MaterialTheme.tossColors
    val (bg, fg) = when (status) {
        SyncStatus.DONE -> colors.successBg to colors.success
        SyncStatus.FAILED -> colors.errorBg to colors.error
        SyncStatus.IN_PROGRESS -> colors.warningBg to colors.warning
        SyncStatus.PENDING -> colors.primarySoft to colors.primary
        SyncStatus.SKIPPED -> colors.canvas to colors.textTertiary
    }
    TossBadge(
        text = text,
        modifier = modifier,
        backgroundColor = bg,
        contentColor = fg,
    )
}

// ============ TossBoardBadge ============

@Composable
fun TossBoardBadge(
    boardType: String,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.tossColors
    val (bg, fg, label) = when (boardType) {
        "REPORT" -> Triple(colors.primarySoft, colors.primary, "알림장")
        "ALBUM" -> Triple(colors.successBg, colors.success, "앨범")
        "NOTICE" -> Triple(colors.warningBg, colors.warning, "공지")
        else -> Triple(colors.canvas, colors.textSecondary, boardType)
    }
    TossBadge(
        text = label,
        modifier = modifier,
        backgroundColor = bg,
        contentColor = fg,
    )
}
