package com.personal.bebesync.data.local

import com.personal.bebesync.data.source.BoardType
import com.personal.bebesync.data.source.MediaType
import com.personal.bebesync.domain.engine.StoredSyncItem

/**
 * Room 엔티티를 순수 Kotlin 도메인 모델로 변환하는 매퍼.
 * data/local 계층에만 두며, domain/model·engine에서 SyncItemEntity를 참조하지 않는다.
 */
fun SyncItemEntity.toStoredSyncItem(): StoredSyncItem = StoredSyncItem(
    mediaId = mediaId,
    sourceType = sourceType,
    childId = childId,
    childName = childName,
    boardType = runCatching { BoardType.valueOf(boardType) }.getOrDefault(BoardType.REPORT),
    postTitle = postTitle,
    attachmentIndex = attachmentIndex,
    fileName = fileName,
    mediaType = runCatching { MediaType.valueOf(mediaType) }.getOrDefault(MediaType.IMAGE),
    mimeType = mimeType,
    downloadUrl = downloadUrl,
    fileSize = fileSize,
    sha256 = sha256,
    takenAtMillis = takenAtMillis,
    localStatus = localStatus,
    myboxStatus = myboxStatus,
    gdriveStatus = gdriveStatus,
    localUri = localUri,
    downloadedAtMillis = downloadedAtMillis,
    localDeletedAtMillis = localDeletedAtMillis,
    errorMessage = errorMessage,
    createdAtMillis = createdAtMillis,
    updatedAtMillis = updatedAtMillis,
)
