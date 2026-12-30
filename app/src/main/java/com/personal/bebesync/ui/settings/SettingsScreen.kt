package com.personal.bebesync.ui.settings

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.personal.bebesync.data.source.BoardType
import com.personal.bebesync.ui.AppViewModel
import com.personal.bebesync.ui.components.TossCard
import com.personal.bebesync.ui.components.TossDivider
import com.personal.bebesync.ui.components.TossFilterChip
import com.personal.bebesync.ui.components.TossPrimaryButton
import com.personal.bebesync.ui.components.TossSecondaryButton
import com.personal.bebesync.ui.theme.tossColors
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

@Composable
fun SettingsScreen(viewModel: AppViewModel) {
    val state by viewModel.uiState.collectAsState()
    val colors = MaterialTheme.tossColors
    val context = LocalContext.current
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> viewModel.onNotificationPermissionResult(granted) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(20.dp),
    ) {
        // 헤더
        item {
            Text(
                text = "설정",
                style = MaterialTheme.typography.headlineLarge,
                color = colors.textPrimary,
            )
        }

        // 1. 계정 & 자녀
        item {
            TossCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "계정 & 자녀",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.textPrimary,
                    )
                    TossDivider()

                    OutlinedTextField(
                        value = state.username,
                        onValueChange = viewModel::onUsernameChange,
                        label = { Text("아이디") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.primary,
                            unfocusedBorderColor = colors.divider,
                            focusedLabelColor = colors.primary,
                            unfocusedLabelColor = colors.textTertiary,
                        ),
                    )
                    OutlinedTextField(
                        value = state.password,
                        onValueChange = viewModel::onPasswordChange,
                        label = { Text("비밀번호") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = if (state.isPasswordVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.primary,
                            unfocusedBorderColor = colors.divider,
                            focusedLabelColor = colors.primary,
                            unfocusedLabelColor = colors.textTertiary,
                        ),
                        trailingIcon = {
                            TextButton(onClick = viewModel::togglePasswordVisibility) {
                                Text(
                                    text = if (state.isPasswordVisible) "숨기기" else "보기",
                                    color = colors.primary,
                                )
                            }
                        },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TossPrimaryButton(
                            text = "저장",
                            onClick = viewModel::saveCredentials,
                            modifier = Modifier.weight(1f),
                        )
                        TossSecondaryButton(
                            text = "초기화",
                            onClick = viewModel::clearCredentials,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    TossSecondaryButton(
                        text = "자녀 목록 불러오기",
                        onClick = viewModel::fetchChildren,
                    )

                    if (state.settings.cachedChildren.isNotEmpty()) {
                        TossDivider()
                        Text(
                            text = "자녀 선택 (비어 있으면 전체)",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                        )
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            state.settings.cachedChildren.forEach { child ->
                                TossFilterChip(
                                    text = child.name,
                                    selected = child.id in state.settings.selectedChildIds,
                                    onClick = { viewModel.toggleChild(child.id) },
                                )
                            }
                        }
                    }
                }
            }
        }

        // Android 8~9 저장소 권한
        if (Build.VERSION.SDK_INT in 26..28) {
            item {
                StoragePermissionCard()
            }
        }

        // 2. 백업 기준 & 저장 경로
        item {
            TossCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "백업 기준 & 저장 경로",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.textPrimary,
                    )
                    TossDivider()

                    // 기준 날짜 선택 (DatePickerDialog)
                    DateSelectorRow(
                        label = "기준 날짜",
                        value = state.startDateText,
                        onClick = {
                            val currentDate = try {
                                LocalDate.parse(state.startDateText)
                            } catch (e: Exception) {
                                LocalDate.now()
                            }
                            DatePickerDialog(
                                context,
                                { _, year, month, dayOfMonth ->
                                    val selected = LocalDate.of(year, month + 1, dayOfMonth)
                                    val millis = selected.atStartOfDay(ZoneId.systemDefault())
                                        .toInstant().toEpochMilli()
                                    viewModel.applyStartDateMillis(millis)
                                },
                                currentDate.year,
                                currentDate.monthValue - 1,
                                currentDate.dayOfMonth,
                            ).show()
                        },
                    )

                    // 저장 경로
                    OutlinedTextField(
                        value = state.basePathText,
                        onValueChange = viewModel::onBasePathTextChange,
                        label = { Text("저장 경로") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = colors.primary,
                            unfocusedBorderColor = colors.divider,
                            focusedLabelColor = colors.primary,
                            unfocusedLabelColor = colors.textTertiary,
                        ),
                    )
                    TossPrimaryButton(
                        text = "경로 저장",
                        onClick = viewModel::applyBasePath,
                    )
                    Text(
                        text = "기본은 DCIM/KidsBackup 단일 Flat 폴더입니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textTertiary,
                    )
                    SettingSwitchRow(
                        text = "연/월 하위 폴더 분리",
                        checked = state.settings.useYearMonthSubfolders,
                        onCheckedChange = viewModel::setUseYearMonthSubfolders,
                    )
                }
            }
        }

        // 3. 게시판 & 미디어 필터
        item {
            TossCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "게시판 & 미디어 필터",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.textPrimary,
                    )
                    TossDivider()
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TossFilterChip(
                            text = "알림장",
                            selected = state.settings.includeReports,
                            onClick = { viewModel.toggleBoard(BoardType.REPORT) },
                        )
                        TossFilterChip(
                            text = "앨범",
                            selected = state.settings.includeAlbums,
                            onClick = { viewModel.toggleBoard(BoardType.ALBUM) },
                        )
                        TossFilterChip(
                            text = "공지",
                            selected = state.settings.includeNotices,
                            onClick = { viewModel.toggleBoard(BoardType.NOTICE) },
                        )
                    }
                    SettingSwitchRow(
                        text = "동영상 포함",
                        checked = state.settings.includeVideos,
                        onCheckedChange = viewModel::setIncludeVideos,
                    )
                }
            }
        }

        // 4. 자동 백업 스케줄
        item {
            TossCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "자동 백업 스케줄",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.textPrimary,
                    )
                    TossDivider()
                    SettingSwitchRow(
                        text = "자동 백업 사용",
                        checked = state.settings.autoBackupEnabled,
                        onCheckedChange = viewModel::setAutoBackupEnabled,
                    )
                    Text(
                        text = "기본: 월~금 22:00 · 마지막 성공 시각에서 4일 전까지 조기 스캔",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textTertiary,
                    )

                    // 요일 멀티 선택 칩
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val dayLabels = listOf("월", "화", "수", "목", "금", "토", "일")
                        dayLabels.forEachIndexed { index, label ->
                            val isoDay = index + 1
                            TossFilterChip(
                                text = label,
                                selected = isoDay in state.settings.autoBackupDays,
                                onClick = { viewModel.toggleAutoBackupDay(isoDay) },
                            )
                        }
                    }

                    // 실행 시각 (TimePickerDialog)
                    TimeSelectorRow(
                        label = "실행 시각",
                        value = "%02d:%02d".format(
                            state.settings.autoBackupHour,
                            state.settings.autoBackupMinute
                        ),
                        onClick = {
                            val current = LocalTime.of(
                                state.settings.autoBackupHour.coerceIn(0, 23),
                                state.settings.autoBackupMinute.coerceIn(0, 59),
                            )
                            TimePickerDialog(
                                context,
                                { _, hour, minute -> viewModel.setAutoBackupTime(hour, minute) },
                                current.hour,
                                current.minute,
                                true,
                            ).show()
                        },
                    )

                    SettingSwitchRow(
                        text = "Wi-Fi 전용",
                        checked = state.settings.requireWifi,
                        onCheckedChange = viewModel::setRequireWifi,
                    )
                    SettingSwitchRow(
                        text = "충전 중일 때만",
                        checked = state.settings.requireCharging,
                        onCheckedChange = viewModel::setRequireCharging,
                    )

                    if (Build.VERSION.SDK_INT >= 33 && state.settings.autoBackupEnabled) {
                        TossSecondaryButton(
                            text = "알림 권한 요청 (선택)",
                            onClick = {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            },
                        )
                    }
                }
            }
        }

        // 5. 기기 용량 보호
        item {
            TossCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "기기 용량 보호",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.textPrimary,
                    )
                    TossDivider()
                    Text(
                        text = "다운로드 전 최소 잔여 용량",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary,
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(1024 to "1GB", 2048 to "2GB", 4096 to "4GB", 8192 to "8GB").forEach { (mb, label) ->
                            TossFilterChip(
                                text = label,
                                selected = state.settings.minFreeSpaceMb == mb,
                                onClick = { viewModel.setMinFreeSpaceMb(mb) },
                            )
                        }
                    }
                    SettingSwitchRow(
                        text = "다운로드 후 N일 경과 로컬 파일 자동 정리",
                        checked = state.settings.autoCleanupEnabled,
                        onCheckedChange = viewModel::setAutoCleanupEnabled,
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(7 to "7일", 14 to "14일", 30 to "30일", 60 to "60일").forEach { (days, label) ->
                            TossFilterChip(
                                text = label,
                                selected = state.settings.autoCleanupDays == days,
                                onClick = { viewModel.setAutoCleanupDays(days) },
                            )
                        }
                    }
                }
            }
        }

        // 오류 메시지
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

        // 앱 정보 및 업데이트
        item {
            AppInfoUpdateCard(
                currentVersion = state.currentVersionName,
                availableUpdate = state.availableUpdate,
                isCheckingUpdate = state.isCheckingUpdate,
                isDownloadingUpdate = state.isDownloadingUpdate,
                updateDownloadProgress = state.updateDownloadProgress,
                updateStatusMessage = state.updateStatusMessage,
                downloadedApkPath = state.downloadedApkPath,
                onCheckForUpdate = { viewModel.checkForUpdate(silent = false) },
                onDownloadAndInstall = viewModel::downloadAndInstallUpdate,
            )
        }
    }
}

@Composable
private fun DateSelectorRow(
    label: String,
    value: String,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.tossColors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textSecondary,
        )
        TextButton(onClick = onClick) {
            Text(
                text = value,
                color = colors.primary,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun TimeSelectorRow(
    label: String,
    value: String,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.tossColors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textSecondary,
        )
        TextButton(onClick = onClick) {
            Text(
                text = value,
                color = colors.primary,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun SettingSwitchRow(
    text: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.tossColors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textPrimary,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = androidx.compose.ui.graphics.Color.White,
                checkedTrackColor = colors.primary,
                uncheckedThumbColor = colors.surface,
                uncheckedTrackColor = colors.divider,
            ),
        )
    }
}

@Composable
private fun StoragePermissionCard() {
    val colors = MaterialTheme.tossColors
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    TossCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "저장소 권한",
                style = MaterialTheme.typography.titleMedium,
                color = colors.textPrimary,
            )
            Text(
                text = "Android 8~9에서는 갤러리 저장을 위해 저장소 권한이 필요합니다.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
            )
            TossPrimaryButton(
                text = "저장소 권한 요청",
                onClick = { permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) },
            )
        }
    }
}

@Composable
private fun AppInfoUpdateCard(
    currentVersion: String,
    availableUpdate: com.personal.bebesync.domain.model.AppUpdateInfo?,
    isCheckingUpdate: Boolean,
    isDownloadingUpdate: Boolean,
    updateDownloadProgress: Float,
    updateStatusMessage: String?,
    downloadedApkPath: String?,
    onCheckForUpdate: () -> Unit,
    onDownloadAndInstall: () -> Unit,
) {
    val colors = MaterialTheme.tossColors
    val isInstallReady = downloadedApkPath != null && !isDownloadingUpdate
    TossCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "앱 정보 및 업데이트",
                style = MaterialTheme.typography.titleMedium,
                color = colors.textPrimary,
            )
            TossDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "현재 버전",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textSecondary,
                )
                Text(
                    text = "v$currentVersion",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textPrimary,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                )
            }
            TossSecondaryButton(
                text = if (isCheckingUpdate) "확인 중..." else "업데이트 확인",
                onClick = onCheckForUpdate,
                enabled = !isCheckingUpdate && !isDownloadingUpdate,
            )
            availableUpdate?.let { update ->
                TossDivider()
                Text(
                    text = "새 버전 ${update.tagName} 사용 가능",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.primary,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                )
                if (isDownloadingUpdate) {
                    com.personal.bebesync.ui.components.TossProgressBar(progress = updateDownloadProgress)
                    Text(
                        text = "다운로드 중... ${"%.0f".format(updateDownloadProgress * 100)}%",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textTertiary,
                    )
                }
                TossPrimaryButton(
                    text = if (isInstallReady) "설치하기" else "${update.tagName} 다운로드 및 설치",
                    onClick = onDownloadAndInstall,
                    enabled = !isDownloadingUpdate,
                )
            }
            updateStatusMessage?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
            }
        }
    }
}
