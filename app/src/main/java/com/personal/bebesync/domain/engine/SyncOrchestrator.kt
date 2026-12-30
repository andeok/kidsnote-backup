package com.personal.bebesync.domain.engine

import com.personal.bebesync.data.destination.BackupDestination
import com.personal.bebesync.data.destination.BackupPayload
import com.personal.bebesync.data.destination.BackupResult
import com.personal.bebesync.data.local.SyncStatus
import com.personal.bebesync.data.security.CredentialStore
import com.personal.bebesync.data.source.MediaItem
import com.personal.bebesync.data.source.MediaQuery
import com.personal.bebesync.data.source.MediaSource
import com.personal.bebesync.data.source.MediaType
import com.personal.bebesync.data.source.SourceCredentials
import com.personal.bebesync.data.source.SourceException
import com.personal.bebesync.domain.model.SyncFilter
import com.personal.bebesync.domain.model.SyncMode
import com.personal.bebesync.domain.model.SyncPhase
import com.personal.bebesync.domain.model.SyncPreview
import com.personal.bebesync.domain.model.SyncProgress
import com.personal.bebesync.domain.model.SyncRunRecord
import com.personal.bebesync.domain.model.SyncRunStatus
import com.personal.bebesync.domain.model.SyncRunSummary
import com.personal.bebesync.domain.model.SyncTriggerType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class SyncOrchestrator(
    private val tempDir: File,
    private val itemStore: SyncItemStore,
    private val mediaSource: MediaSource,
    private val destinations: List<BackupDestination>,
    private val credentialStore: CredentialStore,
    private val storageSpaceProvider: StorageSpaceProvider = StorageSpaceProvider { Long.MAX_VALUE },
    private val runStore: SyncRunStore? = null,
) {
    /**
     * Downloads and database writes are deliberately excluded from previewing.
     */
    suspend fun previewSync(
        credentials: SourceCredentials? = null,
        filter: SyncFilter = SyncFilter(),
        mode: SyncMode = SyncMode.ManualFromDate(0L),
    ): SyncPreview = withContext(Dispatchers.IO) {
        val items = if (mode is SyncMode.RetryFailedOnly) {
            itemStore.findByLocalStatus(SyncStatus.FAILED).mapNotNull { it.toMediaItem() }
        } else {
            val query = when (mode) {
                is SyncMode.ManualFromDate -> MediaQuery(
                    selectedChildIds = filter.selectedChildIds,
                    enabledBoards = filter.enabledBoards,
                    includeVideos = filter.includeVideos,
                    cutoffMillis = mode.startDateMillis,
                )
                is SyncMode.AutoIncremental -> MediaQuery(
                    selectedChildIds = filter.selectedChildIds,
                    enabledBoards = filter.enabledBoards,
                    includeVideos = filter.includeVideos,
                    cutoffMillis = mode.effectiveCutoffMillis(),
                )
                is SyncMode.RetryFailedOnly -> error("Unreachable")
            }
            fetchWithSessionRetry(query, credentials)
        }

        var alreadySyncedCount = 0
        var pendingDownloadCount = 0
        var photoCount = 0
        var videoCount = 0
        var estimatedBytes = 0L
        for (item in items) {
            val existing = itemStore.findByMediaId(item.mediaId)
            if (existing?.localStatus == SyncStatus.DONE) {
                alreadySyncedCount++
                continue
            }
            pendingDownloadCount++
            when (item.mediaType) {
                MediaType.IMAGE -> photoCount++
                MediaType.VIDEO -> videoCount++
            }
            estimatedBytes += item.expectedFileSize?.takeIf { it > 0L } ?: 0L
        }
        return@withContext SyncPreview(
            totalMatched = items.size,
            alreadySyncedCount = alreadySyncedCount,
            pendingDownloadCount = pendingDownloadCount,
            photoCount = photoCount,
            videoCount = videoCount,
            estimatedBytes = estimatedBytes,
        )
    }

    suspend fun runSync(
        credentials: SourceCredentials? = null,
        filter: SyncFilter = SyncFilter(),
        mode: SyncMode = SyncMode.ManualFromDate(0L),
        minFreeSpaceBytes: Long = 0L,
        onProgress: (SyncProgress) -> Unit = {},
    ): SyncRunSummary = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val triggerType = when (mode) {
            is SyncMode.ManualFromDate -> SyncTriggerType.MANUAL
            is SyncMode.AutoIncremental -> SyncTriggerType.AUTO
            is SyncMode.RetryFailedOnly -> SyncTriggerType.RETRY
        }
        tempDir.mkdirs()
        var successCount = 0
        var failedCount = 0
        var skippedCount = 0
        var sessionExpired = false
        var totalItems = 0
        var runRecorded = false

        suspend fun recordRun(
            status: SyncRunStatus,
            errorMessage: String? = null,
        ) {
            if (runRecorded) return
            runRecorded = true
            val record = SyncRunRecord(
                triggerType = triggerType,
                status = status,
                totalCount = totalItems,
                successCount = successCount,
                skippedCount = skippedCount,
                failedCount = failedCount,
                startedAtMillis = startedAt,
                completedAtMillis = System.currentTimeMillis(),
                errorMessage = errorMessage,
            )
            try {
                runStore?.recordRun(record)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 실행 기록 DB 오류가 메인 동기화 흐름을 깨뜨리지 않도록 무시한다.
            }
        }

        fun summary(
            totalCount: Int,
            stoppedDueToLowStorage: Boolean = false,
            failed: Int = failedCount,
        ): SyncRunSummary = SyncRunSummary(
            totalCount = totalCount,
            successCount = successCount,
            failedCount = failed,
            skippedCount = skippedCount,
            startedAtMillis = startedAt,
            completedAtMillis = System.currentTimeMillis(),
            stoppedDueToLowStorage = stoppedDueToLowStorage,
            sessionExpired = sessionExpired,
        )

        try {
            if (minFreeSpaceBytes > 0L &&
                !StorageCleanupGuard.hasSufficientFreeSpace(
                    storageSpaceProvider.getAvailableBytes(),
                    minFreeSpaceBytes,
                )
            ) {
                onProgress(SyncProgress(SyncPhase.STOPPED_LOW_STORAGE))
                recordRun(SyncRunStatus.STOPPED_LOW_STORAGE)
                return@withContext summary(0, stoppedDueToLowStorage = true)
            }

            if (credentials != null) {
                onProgress(SyncProgress(SyncPhase.AUTHENTICATING))
                try {
                    mediaSource.authenticate(credentials)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SourceException.AuthenticationFailed) {
                    onProgress(SyncProgress(SyncPhase.FAILED, errorMessage = "Authentication failed"))
                    recordRun(SyncRunStatus.FAILED, "Authentication failed")
                    return@withContext summary(0, failed = 1)
                }
            } else {
                val saved = credentialStore.getCredentials()
                if (saved != null) {
                    onProgress(SyncProgress(SyncPhase.AUTHENTICATING))
                    try {
                        mediaSource.authenticate(saved)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SourceException.AuthenticationFailed) {
                        // 저장된 자격증명이 무효하면 재로그인까지 진행하지 않는다.
                    }
                }
            }

            val enabledDestinations = destinations.filter { it.isEnabled() }
            if (enabledDestinations.isEmpty()) {
                onProgress(SyncProgress(SyncPhase.FAILED, errorMessage = "No backup destination enabled"))
                recordRun(SyncRunStatus.FAILED, "No backup destination enabled")
                return@withContext summary(0, failed = 1)
            }

            val items = if (mode is SyncMode.RetryFailedOnly) {
                itemStore.findByLocalStatus(SyncStatus.FAILED).mapNotNull { it.toMediaItem() }
            } else {
                val query = when (mode) {
                    is SyncMode.ManualFromDate -> MediaQuery(
                        selectedChildIds = filter.selectedChildIds,
                        enabledBoards = filter.enabledBoards,
                        includeVideos = filter.includeVideos,
                        cutoffMillis = mode.startDateMillis,
                    )
                    is SyncMode.AutoIncremental -> MediaQuery(
                        selectedChildIds = filter.selectedChildIds,
                        enabledBoards = filter.enabledBoards,
                        includeVideos = filter.includeVideos,
                        cutoffMillis = mode.effectiveCutoffMillis(),
                    )
                    is SyncMode.RetryFailedOnly -> error("Unreachable")
                }
                onProgress(SyncProgress(SyncPhase.FETCHING_LIST))
                try {
                    fetchWithSessionRetry(query, credentials)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    sessionExpired = sessionExpired || e is SourceException.SessionExpired
                    val safeErrorMessage = (e as? SourceException.NetworkError)?.message
                        ?.takeIf { it.startsWith("HTTP error:") || it.startsWith("Error (") }
                    onProgress(SyncProgress(SyncPhase.FAILED, errorMessage = safeErrorMessage))
                    val status = if (sessionExpired) SyncRunStatus.SESSION_EXPIRED else SyncRunStatus.FAILED
                    recordRun(status, safeErrorMessage)
                    return@withContext summary(0, failed = 1)
                }
            }

            totalItems = items.size
            for ((index, item) in items.withIndex()) {
                if (minFreeSpaceBytes > 0L &&
                    !StorageCleanupGuard.hasSufficientFreeSpace(
                        storageSpaceProvider.getAvailableBytes(),
                        minFreeSpaceBytes,
                    )
                ) {
                    onProgress(SyncProgress(SyncPhase.STOPPED_LOW_STORAGE))
                    recordRun(SyncRunStatus.STOPPED_LOW_STORAGE)
                    return@withContext summary(totalItems, stoppedDueToLowStorage = true)
                }

                onProgress(SyncProgress(
                    phase = SyncPhase.DOWNLOADING,
                    currentItem = index + 1,
                    totalItems = totalItems,
                    currentFileName = item.fileName,
                ))

                val existing = itemStore.findByMediaId(item.mediaId)
                if (existing?.localStatus == SyncStatus.DONE) {
                    // 로컬 파일이 삭제돼도 이미 완료된 항목은 절대 다시 다운로드하지 않는다.
                    skippedCount++
                    continue
                }

                val previousStatus = existing?.localStatus ?: SyncStatus.PENDING
                val previousErrorMessage = existing?.errorMessage
                val now = System.currentTimeMillis()
                try {
                    if (existing == null) {
                        itemStore.insertIgnore(
                            StoredSyncItem(
                                mediaId = item.mediaId,
                                sourceType = item.sourceType,
                                childId = item.childId,
                                childName = item.childName,
                                boardType = item.boardType,
                                postTitle = item.postTitle,
                                attachmentIndex = item.attachmentIndex,
                                fileName = item.fileName,
                                mediaType = item.mediaType,
                                mimeType = item.mimeType,
                                downloadUrl = item.downloadUrl,
                                takenAtMillis = item.takenAtMillis,
                                localStatus = SyncStatus.IN_PROGRESS,
                                createdAtMillis = now,
                                updatedAtMillis = now,
                            )
                        )
                    } else {
                        itemStore.updateLocalStatus(
                            mediaId = item.mediaId,
                            status = SyncStatus.IN_PROGRESS,
                            updatedAtMillis = now,
                        )
                    }
                } catch (e: CancellationException) {
                    restorePreviousStatus(item.mediaId, previousStatus, previousErrorMessage)
                    throw e
                }

                val tempFile = File(tempDir, "${UUID.randomUUID()}.tmp")
                try {
                    try {
                        mediaSource.downloadToFile(item, tempFile)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SourceException.SessionExpired) {
                        tempFile.delete()
                        reauthenticateAfterSessionExpired(credentials, e)
                        mediaSource.downloadToFile(item, tempFile)
                    }

                    val sha256 = HashUtils.sha256(tempFile)
                    val fileSize = tempFile.length()
                    val existingBySha = itemStore.findBySha256AndLocalStatus(sha256, SyncStatus.DONE)
                    if (existingBySha != null && existingBySha.mediaId != item.mediaId) {
                        val committedAt = System.currentTimeMillis()
                        itemStore.updateLocalStatus(
                            mediaId = item.mediaId,
                            status = SyncStatus.DONE,
                            sha256 = sha256,
                            fileSize = fileSize,
                            localUri = existingBySha.localUri,
                            downloadedAtMillis = committedAt,
                            updatedAtMillis = committedAt,
                        )
                        skippedCount++
                        continue
                    }

                    var backupSuccess = true
                    var lastResult: BackupResult? = null
                    for (destination in enabledDestinations) {
                        onProgress(SyncProgress(
                            phase = SyncPhase.BACKING_UP,
                            currentItem = index + 1,
                            totalItems = totalItems,
                            currentFileName = item.fileName,
                        ))
                        try {
                            val result = destination.backup(
                                BackupPayload(
                                    item = item,
                                    tempFile = tempFile,
                                    sha256 = sha256,
                                    fileSize = fileSize,
                                )
                            )
                            lastResult = result
                            if (result.verifiedBytes <= 0L || result.verifiedBytes != result.expectedBytes) {
                                throw IllegalStateException("Backup byte verification failed")
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            itemStore.updateLocalStatus(
                                mediaId = item.mediaId,
                                status = SyncStatus.FAILED,
                                errorMessage = "Backup failed: ${e.javaClass.simpleName}",
                                updatedAtMillis = System.currentTimeMillis(),
                            )
                            failedCount++
                            backupSuccess = false
                            break
                        }
                    }

                    if (backupSuccess && lastResult != null) {
                        val committedAt = System.currentTimeMillis()
                        itemStore.updateLocalStatus(
                            mediaId = item.mediaId,
                            status = SyncStatus.DONE,
                            sha256 = sha256,
                            fileSize = fileSize,
                            localUri = lastResult.remoteOrLocalUri,
                            downloadedAtMillis = committedAt,
                            errorMessage = null,
                            updatedAtMillis = committedAt,
                        )
                        successCount++
                    }
                } catch (e: CancellationException) {
                    restorePreviousStatus(item.mediaId, previousStatus, previousErrorMessage)
                    throw e
                } catch (e: SourceException.IntegrityError) {
                    itemStore.updateLocalStatus(
                        mediaId = item.mediaId,
                        status = SyncStatus.FAILED,
                        errorMessage = "Integrity check failed",
                        updatedAtMillis = System.currentTimeMillis(),
                    )
                    failedCount++
                } catch (e: SourceException.SessionExpired) {
                    sessionExpired = true
                    itemStore.updateLocalStatus(
                        mediaId = item.mediaId,
                        status = SyncStatus.FAILED,
                        errorMessage = "Session expired",
                        updatedAtMillis = System.currentTimeMillis(),
                    )
                    failedCount++
                } catch (e: Exception) {
                    itemStore.updateLocalStatus(
                        mediaId = item.mediaId,
                        status = SyncStatus.FAILED,
                        errorMessage = "Sync failed: ${e.javaClass.simpleName}",
                        updatedAtMillis = System.currentTimeMillis(),
                    )
                    failedCount++
                } finally {
                    tempFile.delete()
                }
            }

            onProgress(SyncProgress(SyncPhase.COMPLETED))
            val finalStatus = when {
                sessionExpired -> SyncRunStatus.SESSION_EXPIRED
                failedCount > 0 && (successCount > 0 || skippedCount > 0) -> SyncRunStatus.PARTIAL_FAILED
                failedCount > 0 -> SyncRunStatus.FAILED
                else -> SyncRunStatus.SUCCESS
            }
            recordRun(finalStatus)
            summary(totalItems)
        } catch (e: CancellationException) {
            onProgress(SyncProgress(SyncPhase.CANCELLED))
            withContext(NonCancellable) {
                recordRun(SyncRunStatus.CANCELLED)
            }
            throw e
        } catch (e: Exception) {
            onProgress(SyncProgress(SyncPhase.FAILED, errorMessage = "Sync failed"))
            withContext(NonCancellable) {
                recordRun(SyncRunStatus.FAILED, "Sync failed")
            }
            throw e
        }
    }

    private suspend fun fetchWithSessionRetry(
        query: MediaQuery,
        credentials: SourceCredentials?,
    ): List<MediaItem> {
        try {
            return mediaSource.fetchMediaItems(query)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SourceException.SessionExpired) {
            reauthenticateAfterSessionExpired(credentials, e)
            return mediaSource.fetchMediaItems(query)
        }
    }

    private suspend fun reauthenticateAfterSessionExpired(
        credentials: SourceCredentials?,
        originalError: SourceException.SessionExpired,
    ) {
        val saved = credentials ?: credentialStore.getCredentials() ?: throw originalError
        try {
            mediaSource.authenticate(saved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SourceException.SessionExpired("Session reauthentication failed", e)
        }
    }

    private fun StoredSyncItem.toMediaItem(): MediaItem? {
        val url = downloadUrl ?: return null
        return MediaItem(
            mediaId = mediaId,
            sourceType = sourceType,
            childName = childName,
            fileName = fileName,
            mediaType = mediaType,
            mimeType = mimeType,
            downloadUrl = url,
            expectedFileSize = fileSize.takeIf { it > 0L },
            takenAtMillis = takenAtMillis,
            childId = childId,
            boardType = boardType,
            postTitle = postTitle,
            attachmentIndex = attachmentIndex,
        )
    }

    private suspend fun restorePreviousStatus(
        mediaId: String,
        previousStatus: SyncStatus,
        previousErrorMessage: String?,
    ) {
        withContext(NonCancellable) {
            if (itemStore.findByMediaId(mediaId) == null) return@withContext
            itemStore.updateLocalStatus(
                mediaId = mediaId,
                status = previousStatus,
                errorMessage = previousErrorMessage,
                updatedAtMillis = System.currentTimeMillis(),
            )
        }
    }
}
