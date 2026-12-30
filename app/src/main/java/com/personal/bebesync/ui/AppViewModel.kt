package com.personal.bebesync.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.personal.bebesync.BebeSyncApp
import com.personal.bebesync.data.local.AppDatabase
import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.data.local.toStoredSyncItem
import com.personal.bebesync.data.local.toSyncRunRecord
import com.personal.bebesync.data.scheduler.AutoBackupScheduler
import com.personal.bebesync.data.security.CredentialStore
import com.personal.bebesync.data.settings.UserSettings
import com.personal.bebesync.data.settings.UserSettingsRepository
import com.personal.bebesync.data.source.BoardType
import com.personal.bebesync.data.source.MediaSource
import com.personal.bebesync.data.source.SourceCredentials
import com.personal.bebesync.data.source.SourceException
import com.personal.bebesync.data.update.AndroidApkInstaller
import com.personal.bebesync.domain.engine.HistoryPostGrouper
import com.personal.bebesync.domain.engine.ScheduleCalculator
import com.personal.bebesync.domain.engine.SyncOrchestrator
import com.personal.bebesync.domain.engine.UpdateChecker
import com.personal.bebesync.domain.model.AppUpdateInfo
import com.personal.bebesync.domain.model.HistoryPostGroup
import com.personal.bebesync.domain.model.SyncMode
import com.personal.bebesync.domain.model.SyncPhase
import com.personal.bebesync.domain.model.SyncPreview
import com.personal.bebesync.domain.model.SyncProgress
import com.personal.bebesync.domain.model.SyncRunRecord
import com.personal.bebesync.domain.model.SyncRunSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class HistoryFilter {
    ALL,
    DONE,
    FAILED,
}

enum class HistoryTab {
    POSTS,
    RUNS,
}

data class AppUiState(
    val settings: UserSettings = UserSettings(),
    val username: String = "",
    val password: String = "",
    val isPasswordVisible: Boolean = false,
    val startDateText: String = "",
    val basePathText: String = "",
    val syncProgress: SyncProgress = SyncProgress(SyncPhase.IDLE),
    val lastSummary: SyncRunSummary? = null,
    val preview: SyncPreview? = null,
    val isPreviewLoading: Boolean = false,
    val nextAutoBackupMillis: Long? = null,
    val historyFilter: HistoryFilter = HistoryFilter.ALL,
    val historyTab: HistoryTab = HistoryTab.POSTS,
    val historyPostGroups: List<HistoryPostGroup> = emptyList(),
    val syncRuns: List<SyncRunRecord> = emptyList(),
    val latestSyncRun: SyncRunRecord? = null,
    val selectedPostKey: String? = null,
    val totalCount: Int = 0,
    val doneCount: Int = 0,
    val failedCount: Int = 0,
    val isSyncing: Boolean = false,
    val errorMessage: String? = null,
    val currentVersionName: String = "",
    val availableUpdate: AppUpdateInfo? = null,
    val isCheckingUpdate: Boolean = false,
    val isDownloadingUpdate: Boolean = false,
    val updateDownloadProgress: Float = 0f,
    val updateStatusMessage: String? = null,
    val downloadedApkPath: String? = null,
) {
    val filteredHistoryPostGroups: List<HistoryPostGroup>
        get() = when (historyFilter) {
            HistoryFilter.ALL -> historyPostGroups
            HistoryFilter.DONE -> historyPostGroups.filter { it.aggregateStatus == SyncStatus.DONE }
            HistoryFilter.FAILED -> historyPostGroups.filter { it.failedCount > 0 }
        }
}

class AppViewModel(
    private val orchestrator: SyncOrchestrator,
    private val mediaSource: MediaSource,
    private val credentialStore: CredentialStore,
    private val settingsRepository: UserSettingsRepository,
    database: AppDatabase,
    private val autoBackupScheduler: AutoBackupScheduler? = null,
    private val updateChecker: UpdateChecker? = null,
    private val apkInstaller: AndroidApkInstaller? = null,
    currentVersionName: String = "",
) : ViewModel() {
    private val _uiState = MutableStateFlow(AppUiState())
    val uiState: StateFlow<AppUiState> = _uiState.asStateFlow()
    private val dao = database.syncItemDao()
    private val runDao = database.syncRunDao()
    private var syncJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var lastSavedStartDateMillis: Long? = null
    private var lastSavedBasePath: String? = null

    init {
        _uiState.update { it.copy(currentVersionName = currentVersionName) }
        loadAccountAndSettings()
        observeHistory()
        observeSyncRuns()
        viewModelScope.launch {
            val settings = settingsRepository.currentSettings()
            val next = autoBackupScheduler?.scheduleNext(settings) ?: calculateNextTrigger(settings)
            _uiState.update { it.copy(nextAutoBackupMillis = next) }
        }
        // 앱 시작 시 조용히 업데이트 확인 (오프라인/실패 시 에러 배너 절대 안 띄움)
        if (updateChecker != null) {
            viewModelScope.launch {
                checkForUpdate(silent = true)
            }
        }
    }

    private fun loadAccountAndSettings() {
        viewModelScope.launch {
            val credentials = withContext(Dispatchers.IO) { credentialStore.getCredentials() }
            credentials?.let {
                _uiState.update { state ->
                    state.copy(username = it.username, password = it.password)
                }
            }
        }
        viewModelScope.launch {
            settingsRepository.settings.collect { settings ->
                val startDateChanged = lastSavedStartDateMillis != null &&
                        lastSavedStartDateMillis != settings.startDateMillis
                val basePathChanged = lastSavedBasePath != null &&
                        lastSavedBasePath != settings.saveBasePath
                val isInitialEmission = lastSavedStartDateMillis == null || lastSavedBasePath == null
                _uiState.update { state ->
                    state.copy(
                        settings = settings,
                        startDateText = if (isInitialEmission || startDateChanged) {
                            formatDate(settings.startDateMillis)
                        } else {
                            state.startDateText
                        },
                        basePathText = if (isInitialEmission || basePathChanged) {
                            settings.saveBasePath
                        } else {
                            state.basePathText
                        },
                        nextAutoBackupMillis = calculateNextTrigger(settings),
                    )
                }
                lastSavedStartDateMillis = settings.startDateMillis
                lastSavedBasePath = settings.saveBasePath
            }
        }
    }

    private fun observeHistory() {
        viewModelScope.launch {
            dao.observeRecent(500).collect { entities ->
                val storedItems = entities.map { it.toStoredSyncItem() }
                val groups = HistoryPostGrouper.group(storedItems)
                _uiState.update { it.copy(historyPostGroups = groups) }
            }
        }
        viewModelScope.launch {
            dao.observeTotalCount().collect { count ->
                _uiState.update { it.copy(totalCount = count) }
            }
        }
        viewModelScope.launch {
            dao.observeCountByLocalStatus(SyncStatus.DONE).collect { count ->
                _uiState.update { it.copy(doneCount = count) }
            }
        }
        viewModelScope.launch {
            dao.observeCountByLocalStatus(SyncStatus.FAILED).collect { count ->
                _uiState.update { it.copy(failedCount = count) }
            }
        }
    }

    private fun observeSyncRuns() {
        viewModelScope.launch {
            runDao.observeRecent(50).collect { entities ->
                _uiState.update { it.copy(syncRuns = entities.map { e -> e.toSyncRunRecord() }) }
            }
        }
        viewModelScope.launch {
            runDao.observeLatest().collect { entity ->
                _uiState.update { it.copy(latestSyncRun = entity?.toSyncRunRecord()) }
            }
        }
    }

    fun onUsernameChange(value: String) = _uiState.update { it.copy(username = value) }
    fun onPasswordChange(value: String) = _uiState.update { it.copy(password = value) }
    fun onStartDateTextChange(value: String) = _uiState.update { it.copy(startDateText = value) }
    fun onBasePathTextChange(value: String) = _uiState.update { it.copy(basePathText = value) }
    fun togglePasswordVisibility() = _uiState.update { it.copy(isPasswordVisible = !it.isPasswordVisible) }
    fun setHistoryFilter(filter: HistoryFilter) = _uiState.update { it.copy(historyFilter = filter) }
    fun selectHistoryTab(tab: HistoryTab) = _uiState.update { it.copy(historyTab = tab) }
    fun selectHistoryPost(postKey: String?) = _uiState.update { it.copy(selectedPostKey = postKey) }
    fun onNotificationPermissionResult(granted: Boolean) {
        if (!granted) {
            _uiState.update { it.copy(errorMessage = "알림 권한을 허용하면 자동 백업 결과를 확인할 수 있습니다") }
        }
    }

    fun saveCredentials() {
        val state = _uiState.value
        if (state.username.isBlank() || state.password.isBlank()) return
        val credentials = SourceCredentials(state.username, state.password)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { credentialStore.saveCredentials(credentials) }
            _uiState.update { it.copy(errorMessage = null) }
        }
    }

    fun clearCredentials() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                credentialStore.clearCredentials()
                credentialStore.clearCookies()
            }
            _uiState.update { it.copy(username = "", password = "") }
        }
    }

    fun fetchChildren() {
        viewModelScope.launch {
            try {
                val state = _uiState.value
                val credentials = if (state.username.isNotBlank() && state.password.isNotBlank()) {
                    SourceCredentials(state.username, state.password)
                } else {
                    withContext(Dispatchers.IO) { credentialStore.getCredentials() }
                }
                if (credentials != null) {
                    mediaSource.authenticate(credentials)
                }
                val children = mediaSource.fetchChildren()
                settingsRepository.updateSettings { it.copy(cachedChildren = children) }
                _uiState.update { state -> state.copy(errorMessage = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = "자녀 목록을 불러오지 못했습니다") }
            }
        }
    }

    fun toggleChild(childId: Long) {
        viewModelScope.launch {
            settingsRepository.updateSettings { settings ->
                val selected = if (childId in settings.selectedChildIds) {
                    settings.selectedChildIds - childId
                } else {
                    settings.selectedChildIds + childId
                }
                settings.copy(selectedChildIds = selected)
            }
        }
    }

    fun applyStartDate() {
        val value = _uiState.value.startDateText
        try {
            val start = LocalDate.parse(value)
                .atStartOfDay(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
            viewModelScope.launch {
                settingsRepository.updateSettings { it.copy(startDateMillis = start) }
            }
            _uiState.update { it.copy(errorMessage = null) }
        } catch (e: Exception) {
            _uiState.update { it.copy(errorMessage = "기준 날짜 형식을 확인해 주세요") }
        }
    }

    fun applyStartDateMillis(millis: Long) {
        viewModelScope.launch {
            settingsRepository.updateSettings { it.copy(startDateMillis = millis) }
        }
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun applyBasePath() {
        val path = _uiState.value.basePathText.ifBlank { "DCIM/KidsBackup" }
        viewModelScope.launch {
            val normalized = settingsRepository.updateSaveBasePath(path)
            _uiState.update { it.copy(basePathText = normalized, errorMessage = null) }
        }
    }

    fun setUseYearMonthSubfolders(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateSettings { it.copy(useYearMonthSubfolders = enabled) }
        }
    }

    fun toggleBoard(board: BoardType) {
        val settings = _uiState.value.settings
        val enabled = when (board) {
            BoardType.REPORT -> settings.includeReports
            BoardType.ALBUM -> settings.includeAlbums
            BoardType.NOTICE -> settings.includeNotices
        }
        setBoardEnabled(board, !enabled)
    }

    fun setBoardEnabled(board: BoardType, enabled: Boolean) {
        val settings = _uiState.value.settings
        val enabledBoards = settings.toSyncFilter().enabledBoards
        if (!enabled && board in enabledBoards && enabledBoards.size == 1) {
            _uiState.update { it.copy(errorMessage = "최소 하나의 게시판을 선택해 주세요") }
            return
        }
        viewModelScope.launch {
            settingsRepository.updateSettings { current ->
                when (board) {
                    BoardType.REPORT -> current.copy(includeReports = enabled)
                    BoardType.ALBUM -> current.copy(includeAlbums = enabled)
                    BoardType.NOTICE -> current.copy(includeNotices = enabled)
                }
            }
            _uiState.update { it.copy(errorMessage = null) }
        }
    }

    fun setIncludeReports(enabled: Boolean) = setBoardEnabled(BoardType.REPORT, enabled)
    fun setIncludeAlbums(enabled: Boolean) = setBoardEnabled(BoardType.ALBUM, enabled)
    fun setIncludeNotices(enabled: Boolean) = setBoardEnabled(BoardType.NOTICE, enabled)

    fun setIncludeVideos(include: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateSettings { it.copy(includeVideos = include) }
        }
    }

    fun setAutoBackupEnabled(enabled: Boolean) = updateSettingsAndSchedule {
        it.copy(autoBackupEnabled = enabled)
    }

    fun toggleAutoBackupDay(isoDay: Int) {
        if (isoDay !in 1..7) return
        updateSettingsAndSchedule { settings ->
            val days = if (isoDay in settings.autoBackupDays) {
                settings.autoBackupDays - isoDay
            } else {
                settings.autoBackupDays + isoDay
            }
            settings.copy(autoBackupDays = days)
        }
    }

    fun setAutoBackupTime(hour: Int, minute: Int) {
        if (hour !in 0..23 || minute !in 0..59) {
            _uiState.update { it.copy(errorMessage = "실행 시각을 확인해 주세요") }
            return
        }
        updateSettingsAndSchedule { it.copy(autoBackupHour = hour, autoBackupMinute = minute) }
    }

    fun setRequireWifi(required: Boolean) = updateSettingsAndSchedule {
        it.copy(requireWifi = required)
    }

    fun setRequireCharging(required: Boolean) = updateSettingsAndSchedule {
        it.copy(requireCharging = required)
    }

    fun setMinFreeSpaceMb(value: Int) {
        if (value <= 0) {
            _uiState.update { it.copy(errorMessage = "최소 잔여 용량을 확인해 주세요") }
            return
        }
        viewModelScope.launch {
            settingsRepository.updateSettings { it.copy(minFreeSpaceMb = value) }
        }
    }

    fun setAutoCleanupEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.updateSettings { it.copy(autoCleanupEnabled = enabled) }
        }
    }

    fun setAutoCleanupDays(days: Int) {
        if (days <= 0) return
        viewModelScope.launch {
            settingsRepository.updateSettings { it.copy(autoCleanupDays = days) }
        }
    }

    fun loadPreview() {
        val state = _uiState.value
        if (state.isPreviewLoading || state.isSyncing) return
        val credentials = currentCredentials(state)
        viewModelScope.launch {
            _uiState.update { it.copy(isPreviewLoading = true, errorMessage = null) }
            try {
                val preview = orchestrator.previewSync(
                    credentials = credentials,
                    filter = state.settings.toSyncFilter(),
                    mode = SyncMode.ManualFromDate(state.settings.startDateMillis),
                )
                _uiState.update { it.copy(preview = preview, isPreviewLoading = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isPreviewLoading = false,
                        errorMessage = generalizedError(e),
                    )
                }
            }
        }
    }

    fun startManualSync() {
        startSync(SyncMode.ManualFromDate(_uiState.value.settings.startDateMillis))
    }

    fun retryFailedItems() {
        if (_uiState.value.failedCount <= 0) return
        startSync(SyncMode.RetryFailedOnly)
    }

    private fun startSync(mode: SyncMode) {
        if (_uiState.value.isSyncing) return
        val state = _uiState.value
        val settings = state.settings
        val credentials = currentCredentials(state)
        syncJob = viewModelScope.launch {
            _uiState.update {
                it.copy(isSyncing = true, errorMessage = null, syncProgress = SyncProgress(SyncPhase.IDLE))
            }
            var failedProgress: SyncProgress? = null
            try {
                val summary = orchestrator.runSync(
                    credentials = credentials,
                    filter = settings.toSyncFilter(),
                    mode = mode,
                    minFreeSpaceBytes = settings.minFreeSpaceMb.toLong() * 1024L * 1024L,
                ) { progress ->
                    if (progress.phase == SyncPhase.FAILED) failedProgress = progress
                    _uiState.update { current -> current.copy(syncProgress = progress) }
                }
                val finalProgress = when {
                    summary.sessionExpired -> SyncProgress(
                        SyncPhase.FAILED,
                        errorMessage = "세션이 만료되었습니다. 앱에서 다시 로그인해 주세요",
                    )
                    summary.stoppedDueToLowStorage -> SyncProgress(SyncPhase.STOPPED_LOW_STORAGE)
                    failedProgress != null -> failedProgress
                    else -> SyncProgress(SyncPhase.COMPLETED)
                }
                val message = when {
                    summary.sessionExpired -> finalProgress.errorMessage
                    finalProgress.phase == SyncPhase.FAILED -> when {
                        finalProgress.errorMessage == "Authentication failed" ->
                            "로그인에 실패했습니다. 아이디/비밀번호를 확인해 주세요"
                        finalProgress.errorMessage?.startsWith("HTTP error:") == true ||
                                finalProgress.errorMessage?.startsWith("Error (") == true ->
                            generalizedError(
                                SourceException.NetworkError(finalProgress.errorMessage.orEmpty())
                            )
                        else -> "일부 항목을 백업하지 못했습니다"
                    }
                    else -> null
                }
                _uiState.update { current ->
                    current.copy(
                        isSyncing = false,
                        lastSummary = summary,
                        syncProgress = finalProgress,
                        errorMessage = message,
                    )
                }
            } catch (e: CancellationException) {
                _uiState.update { it.copy(isSyncing = false, syncProgress = SyncProgress(SyncPhase.CANCELLED)) }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        errorMessage = generalizedError(e),
                        syncProgress = SyncProgress(SyncPhase.FAILED),
                    )
                }
            }
        }
    }

    fun cancelSync() {
        syncJob?.cancel()
    }

    // ============ 업데이트 관련 ============

    fun checkForUpdate(silent: Boolean = false) {
        val checker = updateChecker ?: return
        if (_uiState.value.isCheckingUpdate) return
        viewModelScope.launch {
            _uiState.update { it.copy(isCheckingUpdate = true) }
            try {
                val update = checker.checkForUpdate()
                if (update != null) {
                    _uiState.update {
                        it.copy(
                            availableUpdate = update,
                            isCheckingUpdate = false,
                            updateStatusMessage = if (silent) null else "새 버전이 있습니다",
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            isCheckingUpdate = false,
                            updateStatusMessage = if (silent) null else
                                "최신 버전(v${it.currentVersionName})을 사용 중이에요",
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isCheckingUpdate = false,
                        updateStatusMessage = if (silent) null else "업데이트를 확인하지 못했습니다",
                    )
                }
            }
        }
    }

    fun downloadAndInstallUpdate() {
        val installer = apkInstaller ?: return
        val checker = updateChecker ?: return
        val update = _uiState.value.availableUpdate ?: return
        if (updateDownloadJob?.isActive == true || _uiState.value.isDownloadingUpdate) return

        updateDownloadJob = viewModelScope.launch {
            try {
                val (targetFile, alreadyDownloaded) = withContext(Dispatchers.IO) {
                    val file = installer.resolveApkFile(update.tagName)
                    file to (file.exists() && file.length() > 0L)
                }

                if (alreadyDownloaded) {
                    val launched = installer.launchInstall(targetFile)
                    _uiState.update {
                        it.copy(
                            downloadedApkPath = targetFile.absolutePath,
                            updateStatusMessage = if (launched) {
                                "설치를 진행합니다"
                            } else {
                                "알 수 없는 앱 설치 권한을 허용한 뒤 다시 '설치하기'를 눌러주세요"
                            },
                        )
                    }
                    return@launch
                }

                _uiState.update {
                    it.copy(
                        isDownloadingUpdate = true,
                        updateDownloadProgress = 0f,
                        updateStatusMessage = "업데이트를 다운로드하는 중...",
                    )
                }

                withContext(Dispatchers.IO) {
                    installer.cleanupOldApks()
                }
                val downloadedFile = checker.downloadApk(
                    update.apkDownloadUrl,
                    targetFile,
                ) { downloaded, total ->
                    val progress = if (total > 0) downloaded.toFloat() / total.toFloat() else 0f
                    _uiState.update { it.copy(updateDownloadProgress = progress) }
                }
                val launched = installer.launchInstall(downloadedFile)
                _uiState.update {
                    it.copy(
                        isDownloadingUpdate = false,
                        updateDownloadProgress = 1f,
                        downloadedApkPath = downloadedFile.absolutePath,
                        updateStatusMessage = if (launched) {
                            "다운로드 완료. 설치를 진행합니다"
                        } else {
                            "알 수 없는 앱 설치 권한을 허용한 뒤 다시 '설치하기'를 눌러주세요"
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isDownloadingUpdate = false,
                        updateStatusMessage = "다운로드에 실패했습니다. 네트워크 연결을 확인해 주세요",
                    )
                }
            }
        }
    }

    // ============ 끝 업데이트 관련 ============

    private fun generalizedError(e: Exception): String = when (e) {
        is SourceException.AuthenticationFailed ->
            "로그인에 실패했습니다. 아이디/비밀번호를 확인해 주세요"
        is SourceException.SessionExpired ->
            "세션이 만료되었습니다. 앱에서 다시 로그인해 주세요"
        is SourceException.NetworkError -> {
            val detail = e.message?.takeIf {
                it.startsWith("HTTP error:") || it.startsWith("Error (")
            }
            "네트워크/API 오류가 발생했습니다 (${detail ?: "연결 확인 필요"})"
        }
        else -> "작업을 완료하지 못했습니다 (${e.javaClass.simpleName})"
    }

    private fun currentCredentials(state: AppUiState): SourceCredentials? {
        return if (state.username.isNotBlank() && state.password.isNotBlank()) {
            SourceCredentials(state.username, state.password)
        } else {
            null
        }
    }

    private fun updateSettingsAndSchedule(transform: (UserSettings) -> UserSettings) {
        viewModelScope.launch {
            settingsRepository.updateSettings(transform)
            val updated = settingsRepository.currentSettings()
            val next = autoBackupScheduler?.scheduleNext(updated) ?: calculateNextTrigger(updated)
            _uiState.update {
                it.copy(settings = updated, nextAutoBackupMillis = next, errorMessage = null)
            }
        }
    }

    private fun calculateNextTrigger(settings: UserSettings): Long? {
        if (!settings.autoBackupEnabled || settings.autoBackupDays.isEmpty()) return null
        return ScheduleCalculator.computeNextTriggerMillis(
            nowMillis = System.currentTimeMillis(),
            selectedIsoDays = settings.autoBackupDays,
            hour = settings.autoBackupHour,
            minute = settings.autoBackupMinute,
        )
    }

    private fun formatDate(millis: Long): String = Instant.ofEpochMilli(millis)
        .atZone(ZoneId.systemDefault())
        .toLocalDate()
        .toString()
}

class AppViewModelFactory(
    private val app: BebeSyncApp,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        val container = app.container
        return AppViewModel(
            orchestrator = container.syncOrchestrator,
            mediaSource = container.mediaSource,
            credentialStore = container.credentialStore,
            settingsRepository = container.settingsRepository,
            database = container.database,
            autoBackupScheduler = container.autoBackupScheduler,
            updateChecker = container.updateChecker,
            apkInstaller = container.apkInstaller,
            currentVersionName = com.personal.bebesync.BuildConfig.VERSION_NAME,
        ) as T
    }
}
