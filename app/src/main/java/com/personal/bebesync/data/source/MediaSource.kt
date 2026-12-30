package com.personal.bebesync.data.source

import kotlinx.serialization.Serializable
import java.io.File

enum class MediaType {
    IMAGE,
    VIDEO,
}

enum class BoardType {
    REPORT,
    ALBUM,
    NOTICE,
}

@Serializable
data class ChildProfile(
    val id: Long,
    val name: String,
) {
    override fun toString(): String = "ChildProfile(id=$id, name=***)"
}

data class SourceCredentials(
    val username: String,
    val password: String,
) {
    override fun toString(): String = "SourceCredentials(username=***, password=***)"
}

data class MediaQuery(
    val selectedChildIds: Set<Long> = emptySet(),
    val enabledBoards: Set<BoardType> = BoardType.entries.toSet(),
    val includeVideos: Boolean = true,
    val cutoffMillis: Long? = null,
)

data class MediaItem(
    val mediaId: String,
    val sourceType: String,
    val childName: String,
    val fileName: String,
    val mediaType: MediaType,
    val mimeType: String,
    val downloadUrl: String,
    val expectedFileSize: Long?,
    val takenAtMillis: Long,
    val childId: Long = 0L,
    val boardType: BoardType = BoardType.REPORT,
    val postTitle: String = "",
    val attachmentIndex: Int = 1,
) {
    override fun toString(): String =
        "MediaItem(mediaId=$mediaId, sourceType=$sourceType, childId=$childId, boardType=$boardType, mediaType=$mediaType, mimeType=$mimeType, expectedFileSize=$expectedFileSize, takenAtMillis=$takenAtMillis)"
}

data class DownloadResult(
    val file: File,
    val bytesWritten: Long,
    val expectedBytes: Long?,
)

sealed class SourceException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class AuthenticationFailed(message: String, cause: Throwable? = null) :
        SourceException(message, cause)

    class SessionExpired(message: String, cause: Throwable? = null) :
        SourceException(message, cause)

    class NetworkError(message: String, cause: Throwable? = null) :
        SourceException(message, cause)

    class IntegrityError(message: String, cause: Throwable? = null) :
        SourceException(message, cause)
}

interface MediaSource {
    val sourceType: String

    suspend fun authenticate(credentials: SourceCredentials)

    suspend fun fetchChildren(): List<ChildProfile>

    suspend fun fetchMediaItems(query: MediaQuery = MediaQuery()): List<MediaItem>

    suspend fun downloadToFile(item: MediaItem, destinationFile: File): DownloadResult
}
