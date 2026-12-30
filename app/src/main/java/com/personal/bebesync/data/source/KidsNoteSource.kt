package com.personal.bebesync.data.source

import com.personal.bebesync.data.security.CredentialStore
import com.personal.bebesync.data.security.PersistentCookieJar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

internal data class ParsedChild(
    val id: Long,
    val name: String,
    val centerId: Long? = null,
) {
    override fun toString(): String = "ParsedChild(id=$id, name=***, centerId=$centerId)"
}

private data class ParsedPage(
    val results: List<JsonElement>,
    val next: String?,
)

class KidsNoteSource(
    private val okHttpClient: OkHttpClient,
    private val api: KidsNoteApi,
    private val cookieJar: PersistentCookieJar,
) : MediaSource {

    override val sourceType: String = "kidsnote"

    override suspend fun authenticate(credentials: SourceCredentials) {
        withContext(Dispatchers.IO) {
            try {
                cookieJar.clear()
                val response = api.login(
                    WebLoginRequest(
                        username = credentials.username,
                        password = credentials.password,
                        rememberMe = true,
                    )
                )
                try {
                    if (!response.isSuccessful) {
                        throw SourceException.AuthenticationFailed(
                            "Login failed (HTTP ${response.code()})"
                        )
                    }
                } finally {
                    response.body()?.close()
                    response.errorBody()?.close()
                }
                try {
                    fetchChildren()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw SourceException.AuthenticationFailed("Session validation failed", e)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SourceException) {
                throw e
            } catch (e: Exception) {
                throw SourceException.AuthenticationFailed("Authentication failed", e)
            }
        }
    }

    override suspend fun fetchChildren(): List<ChildProfile> =
        fetchChildInfos().map { ChildProfile(it.id, it.name) }

    private suspend fun fetchChildInfos(): List<ParsedChild> = withContext(Dispatchers.IO) {
        try {
            val primary = try {
                api.getMyChildren(pageSize = 1000)
            } catch (e: retrofit2.HttpException) {
                when (e.code()) {
                    401, 403 -> throw SourceException.SessionExpired("Session expired")
                    404 -> null
                    else -> throw SourceException.NetworkError("HTTP error: ${e.code()} (children)", e)
                }
            }
            val primaryChildren = primary?.let { parseChildren(it) }.orEmpty()
            if (primary == null || primaryChildren.isEmpty()) {
                try {
                    parseChildren(api.getMyInfo())
                } catch (e: retrofit2.HttpException) {
                    when (e.code()) {
                        401, 403 -> throw SourceException.SessionExpired("Session expired")
                        404 -> emptyList()
                        else -> throw SourceException.NetworkError("HTTP error: ${e.code()} (children)", e)
                    }
                }
            } else {
                primaryChildren
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: retrofit2.HttpException) {
            when (e.code()) {
                401, 403 -> throw SourceException.SessionExpired("Session expired")
                else -> throw SourceException.NetworkError("HTTP error: ${e.code()} (children)", e)
            }
        } catch (e: SourceException) {
            throw e
        } catch (e: Exception) {
            throw SourceException.NetworkError("Error (children: ${e.javaClass.simpleName})", e)
        }
    }

    override suspend fun fetchMediaItems(query: MediaQuery): List<MediaItem> {
        return withContext(Dispatchers.IO) {
            try {
                if (query.enabledBoards.isEmpty()) return@withContext emptyList<MediaItem>()
                val selectedIds = query.selectedChildIds
                val childInfos = fetchChildInfos().filter {
                    selectedIds.isEmpty() || it.id in selectedIds
                }
                val result = mutableListOf<MediaItem>()

                for (childInfo in childInfos) {
                    if (BoardType.REPORT in query.enabledBoards) {
                        result += fetchStage("reports") {
                            fetchPaginated(
                                firstPage = { api.getReports(childInfo.id, pageSize = 50) },
                                nextPage = { url -> api.getReportsByUrl(url) },
                                cutoffMillis = query.cutoffMillis,
                                child = childInfo,
                                boardType = BoardType.REPORT,
                                includeVideos = query.includeVideos,
                            )
                        }
                    }
                    if (BoardType.ALBUM in query.enabledBoards) {
                        result += fetchStage("albums") {
                            fetchPaginated(
                                firstPage = { api.getAlbums(childInfo.id, pageSize = 50) },
                                nextPage = { url -> api.getAlbumsByUrl(url) },
                                cutoffMillis = query.cutoffMillis,
                                child = childInfo,
                                boardType = BoardType.ALBUM,
                                includeVideos = query.includeVideos,
                            )
                        }
                    }
                    val centerId = childInfo.centerId
                    if (BoardType.NOTICE in query.enabledBoards && centerId != null) {
                        result += fetchStage("notices") {
                            fetchPaginated(
                                firstPage = {
                                    api.getCenterNotices(centerId, childInfo.id, pageSize = 50)
                                },
                                nextPage = { url -> api.getNoticesByUrl(url) },
                                cutoffMillis = query.cutoffMillis,
                                child = childInfo,
                                boardType = BoardType.NOTICE,
                                includeVideos = query.includeVideos,
                            )
                        }
                    }
                }
                result
            } catch (e: CancellationException) {
                throw e
            } catch (e: SourceException) {
                throw e
            } catch (e: retrofit2.HttpException) {
                when (e.code()) {
                    401, 403 -> throw SourceException.SessionExpired("Session expired")
                    else -> throw SourceException.NetworkError("HTTP error: ${e.code()} (media)", e)
                }
            } catch (e: Exception) {
                throw SourceException.NetworkError("Error (media: ${e.javaClass.simpleName})", e)
            }
        }
    }

    private suspend fun fetchStage(
        stage: String,
        block: suspend () -> List<MediaItem>,
    ): List<MediaItem> {
        try {
            return block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: retrofit2.HttpException) {
            when {
                e.code() == 401 -> throw SourceException.SessionExpired("Session expired")
                stage == "notices" && (e.code() == 403 || e.code() == 404) -> return emptyList()
                e.code() == 403 -> throw SourceException.SessionExpired("Session expired")
                else -> throw SourceException.NetworkError("HTTP error: ${e.code()} ($stage)", e)
            }
        } catch (e: SourceException) {
            throw e
        } catch (e: Exception) {
            throw SourceException.NetworkError("Error ($stage: ${e.javaClass.simpleName})", e)
        }
    }

    private suspend fun fetchPaginated(
        firstPage: suspend () -> JsonElement,
        nextPage: suspend (String) -> JsonElement,
        cutoffMillis: Long?,
        child: ParsedChild,
        boardType: BoardType,
        includeVideos: Boolean,
    ): List<MediaItem> {
        val result = mutableListOf<MediaItem>()
        val visitedUrls = mutableSetOf<String>()
        var page = parsePage(firstPage())
        var pageCount = 0

        while (pageCount < MAX_PAGES) {
            pageCount++
            for (element in page.results) {
                val post = element as? JsonObject ?: continue
                val createdAt = parseDate(firstString(post, DATE_FIELDS))
                if (cutoffMillis != null && createdAt < cutoffMillis) return result
                result += parsePostToMediaItems(post, child, boardType, includeVideos)
            }
            val nextUrl = page.next ?: return result
            if (!visitedUrls.add(nextUrl)) return result
            page = parsePage(nextPage(nextUrl))
        }
        return result
    }

    private fun parsePage(element: JsonElement): ParsedPage {
        if (element is JsonArray) return ParsedPage(element.toList(), next = null)
        val obj = element as? JsonObject ?: return ParsedPage(emptyList(), next = null)
        val results = firstArray(obj, listOf("results", "items", "data"))?.toList().orEmpty()
        val next = (obj["next"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?.takeIf { value ->
                value.isNotBlank() && (value.startsWith("http") || value.startsWith("/"))
            }
        return ParsedPage(results, next)
    }

    private fun parseChildren(element: JsonElement): List<ParsedChild> {
        val array = when (element) {
            is JsonArray -> element
            is JsonObject -> firstArray(element, listOf("results", "children", "data"))
                ?: return emptyList()
            else -> return emptyList()
        }
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.asLong() ?: return@mapNotNull null
            val name = obj["name"]?.asString() ?: "child_$id"
            val enrollment = obj["enrollment"] as? JsonObject
            val enrollmentCenterId = enrollment?.get("center_id")?.asLong()
                ?: (enrollment?.get("center") as? JsonObject)?.get("id")?.asLong()
            val enrollmentsCenterId = (obj["enrollments"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.firstNotNullOfOrNull { enrollmentItem ->
                    enrollmentItem["center_id"]?.asLong()
                        ?: (enrollmentItem["center"] as? JsonObject)?.get("id")?.asLong()
                }
            val centerId = obj["center_id"]?.asLong()
                ?: (obj["center"] as? JsonObject)?.get("id")?.asLong()
                ?: enrollmentCenterId
                ?: enrollmentsCenterId
            ParsedChild(id = id, name = name, centerId = centerId)
        }
    }

    private fun parsePostToMediaItems(
        post: JsonObject,
        child: ParsedChild,
        boardType: BoardType,
        includeVideos: Boolean,
    ): List<MediaItem> {
        val postIdElement = post["id"]
        val postId = postIdElement?.asIdString()
            ?: postIdElement?.asLong()?.toString()
            ?: return emptyList()
        val title = firstString(post, listOf("title", "subject")) ?: ""
        val createdAt = parseDate(firstString(post, DATE_FIELDS))
        val prefix = when (boardType) {
            BoardType.REPORT -> "report"
            BoardType.ALBUM -> "album"
            BoardType.NOTICE -> "notice"
        }
        val result = mutableListOf<MediaItem>()
        var imageIndex = 0
        val seenImageIds = mutableSetOf<String>()
        val seenImageUrls = mutableSetOf<String>()

        for (key in IMAGE_KEYS) {
            for (element in attachmentElements(post[key])) {
                val obj = element as? JsonObject
                val url = when (element) {
                    is JsonObject -> firstString(element, IMAGE_URL_FIELDS)
                    is JsonPrimitive -> element.asString()
                    else -> null
                } ?: continue
                val id = obj?.get("id")?.asIdString()
                // 중복 이미지 제거 (동일 게시물 내 attached_images와 images에 같은 이미지가 함께 올 수 있음)
                if ((id != null && id in seenImageIds) || url in seenImageUrls) continue
                if (id != null) seenImageIds += id
                seenImageUrls += url
                imageIndex++
                result += MediaItem(
                    mediaId = "${prefix}_${postId}_img_${id ?: imageIndex}",
                    sourceType = sourceType,
                    childName = child.name,
                    fileName = attachmentFileName(obj, url, "image.jpg"),
                    mediaType = MediaType.IMAGE,
                    mimeType = obj?.get("mime_type")?.asString() ?: "image/jpeg",
                    downloadUrl = url,
                    expectedFileSize = obj?.get("file_size")?.asLong(),
                    takenAtMillis = createdAt,
                    childId = child.id,
                    boardType = boardType,
                    postTitle = title,
                    attachmentIndex = imageIndex,
                )
            }
        }

        if (includeVideos) {
            val seenIds = mutableSetOf<String>()
            val seenUrls = mutableSetOf<String>()
            var videoIndex = 0
            for (key in VIDEO_KEYS) {
                for (element in attachmentElements(post[key])) {
                    val obj = element as? JsonObject
                    val url = when (element) {
                        is JsonObject -> firstString(element, VIDEO_URL_FIELDS)
                        is JsonPrimitive -> element.asString()
                        else -> null
                    } ?: continue
                    val id = obj?.get("id")?.asIdString()
                    if ((id != null && id in seenIds) || url in seenUrls) continue
                    if (id != null) seenIds += id
                    seenUrls += url
                    videoIndex++
                    result += MediaItem(
                        mediaId = "${prefix}_${postId}_vid_${id ?: videoIndex}",
                        sourceType = sourceType,
                        childName = child.name,
                        fileName = attachmentFileName(obj, url, "video.mp4"),
                        mediaType = MediaType.VIDEO,
                        mimeType = obj?.get("mime_type")?.asString() ?: "video/mp4",
                        downloadUrl = url,
                        expectedFileSize = obj?.get("file_size")?.asLong(),
                        takenAtMillis = createdAt,
                        childId = child.id,
                        boardType = boardType,
                        postTitle = title,
                        attachmentIndex = videoIndex,
                    )
                }
            }
        }
        return result
    }

    private fun firstArray(obj: JsonObject, keys: List<String>): JsonArray? =
        keys.firstNotNullOfOrNull { key -> obj[key] as? JsonArray }

    private fun firstString(obj: JsonObject, keys: List<String>): String? =
        keys.firstNotNullOfOrNull { key -> obj[key]?.asString() }

    private fun attachmentElements(element: JsonElement?): List<JsonElement> = when (element) {
        null -> emptyList()
        is JsonArray -> element.toList()
        else -> listOf(element)
    }

    private fun JsonElement?.asString(): String? =
        (this as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            ?.takeIf { it.isNotBlank() }

    private fun JsonElement?.asIdString(): String? {
        val primitive = this as? JsonPrimitive ?: return null
        val value = primitive.content.trim()
        return value.takeIf {
            it.isNotBlank() && (primitive.isString || it.toLongOrNull() != null)
        }
    }

    private fun JsonElement?.asLong(): Long? {
        val primitive = this as? JsonPrimitive ?: return null
        val value = primitive.content.trim()
        return value.toLongOrNull()
            ?: value.toDoubleOrNull()?.takeIf { it.isFinite() }?.toLong()
    }

    private fun attachmentFileName(obj: JsonObject?, url: String, defaultName: String): String =
        obj?.get("original_file_name")?.asString()
            ?: obj?.get("file_name")?.asString()
            ?: extractFileName(url, defaultName)

    override suspend fun downloadToFile(item: MediaItem, destinationFile: File): DownloadResult {
        return withContext(Dispatchers.IO) {
            var bytesWritten = 0L
            var contentLength: Long? = null
            var activeCall: okhttp3.Call? = null

            try {
                val request = Request.Builder()
                    .url(item.downloadUrl)
                    .header("Accept", "*/*")
                    .build()
                val call = okHttpClient.newCall(request)
                activeCall = call
                currentCoroutineContext().ensureActive()
                val cancellationHandle = currentCoroutineContext().job.invokeOnCompletion {
                    call.cancel()
                }
                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) {
                            when (response.code) {
                                401, 403 -> throw SourceException.SessionExpired("Session expired during download")
                                else -> throw SourceException.NetworkError("Download failed: HTTP ${response.code}")
                            }
                        }

                        val responseBody = response.body
                            ?: throw SourceException.NetworkError("Download response body is empty")
                        val responseContentLength = responseBody.contentLength()
                        contentLength = responseContentLength
                        destinationFile.parentFile?.mkdirs()
                        responseBody.byteStream().use { input ->
                            FileOutputStream(destinationFile).use { out ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    out.write(buffer, 0, read)
                                    bytesWritten += read
                                }
                            }
                        }

                        if (bytesWritten <= 0L) {
                            throw SourceException.IntegrityError("Downloaded file is empty")
                        }
                        if (responseContentLength > 0 && bytesWritten != responseContentLength) {
                            throw SourceException.IntegrityError(
                                "Size mismatch: expected $responseContentLength, got $bytesWritten"
                            )
                        }
                        if (item.expectedFileSize != null && item.expectedFileSize > 0 &&
                            bytesWritten != item.expectedFileSize
                        ) {
                            throw SourceException.IntegrityError(
                                "Size mismatch: expected ${item.expectedFileSize}, got $bytesWritten"
                            )
                        }

                        DownloadResult(
                            file = destinationFile,
                            bytesWritten = bytesWritten,
                            expectedBytes = item.expectedFileSize ?: responseContentLength,
                        )
                    }
                } finally {
                    cancellationHandle.dispose()
                }
            } catch (e: CancellationException) {
                activeCall?.cancel()
                destinationFile.delete()
                throw e
            } catch (e: SourceException) {
                destinationFile.delete()
                throw e
            } catch (e: IOException) {
                destinationFile.delete()
                currentCoroutineContext().ensureActive()
                val expectedContentLength = contentLength
                if (expectedContentLength != null && expectedContentLength > 0 &&
                    bytesWritten != expectedContentLength
                ) {
                    throw SourceException.IntegrityError(
                        "Size mismatch: expected $expectedContentLength, got $bytesWritten",
                        e,
                    )
                }
                throw SourceException.NetworkError("Download failed", e)
            } catch (e: Exception) {
                destinationFile.delete()
                throw SourceException.NetworkError("Download failed", e)
            } finally {
                activeCall?.cancel()
            }
        }
    }

    private fun parseDate(dateString: String?): Long {
        if (dateString.isNullOrBlank()) return System.currentTimeMillis()
        val value = dateString.trim()
        val parsers = listOf<() -> Long>(
            { Instant.parse(value).toEpochMilli() },
            {
                OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    .toInstant().toEpochMilli()
            },
            {
                LocalDateTime.parse(
                    value.replace(' ', 'T'),
                    DateTimeFormatter.ISO_LOCAL_DATE_TIME,
                ).toInstant(ZoneOffset.UTC).toEpochMilli()
            },
            {
                LocalDate.parse(value)
                    .atStartOfDay(ZoneId.systemDefault())
                    .toInstant().toEpochMilli()
            },
        )
        for (parser in parsers) {
            try {
                return parser()
            } catch (_: DateTimeParseException) {
                // Try the next supported server date format.
            }
        }
        return System.currentTimeMillis()
    }

    private fun extractFileName(url: String, defaultName: String): String {
        return try {
            val httpUrl = url.toHttpUrlOrNull() ?: return defaultName
            httpUrl.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() } ?: defaultName
        } catch (e: Exception) {
            defaultName
        }
    }

    companion object {
        private const val MAX_PAGES = 100
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        private val DATE_FIELDS = listOf(
            "created", "date_written", "date", "modified", "published_at", "created_at",
        )
        private val IMAGE_KEYS = listOf("attached_images", "images")
        private val VIDEO_KEYS = listOf("attached_video", "attached_videos", "videos")
        private val IMAGE_URL_FIELDS = listOf("original", "large", "image", "url", "src", "small")
        private val VIDEO_URL_FIELDS = listOf(
            "high", "high_url", "original", "video", "url", "low", "low_url",
        )

        fun create(
            credentialStore: CredentialStore,
            baseUrl: String = "https://www.kidsnote.com/",
        ): KidsNoteSource {
            val cookieJar = PersistentCookieJar(credentialStore)
            val webHeaderInterceptor = okhttp3.Interceptor { chain ->
                val builder = chain.request().newBuilder()
                    .header("User-Agent", BROWSER_USER_AGENT)
                if (chain.request().header("Accept") == null) {
                    builder.header("Accept", "application/json")
                }
                chain.proceed(builder.build())
            }
            val okHttpClient = OkHttpClient.Builder()
                .cookieJar(cookieJar)
                .addInterceptor(webHeaderInterceptor)
                .build()
            val json = Json {
                ignoreUnknownKeys = true
                coerceInputValues = true
                encodeDefaults = true
            }
            val retrofit = Retrofit.Builder()
                .baseUrl(baseUrl)
                .client(okHttpClient)
                .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
                .build()
            val api = retrofit.create(KidsNoteApi::class.java)
            return KidsNoteSource(okHttpClient, api, cookieJar)
        }
    }
}
