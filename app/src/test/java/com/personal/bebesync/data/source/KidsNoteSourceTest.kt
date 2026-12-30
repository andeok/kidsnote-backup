package com.personal.bebesync.data.source

import com.personal.bebesync.data.security.InMemoryCredentialStore
import com.personal.bebesync.data.security.PersistentCookieJar
import com.personal.bebesync.data.security.PersistedCookie
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

class KidsNoteSourceTest {
    private lateinit var server: MockWebServer
    private lateinit var credentialStore: InMemoryCredentialStore
    private lateinit var cookieJar: PersistentCookieJar
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var tempDir: File

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        credentialStore = InMemoryCredentialStore()
        cookieJar = PersistentCookieJar(credentialStore)
        okHttpClient = OkHttpClient.Builder().cookieJar(cookieJar).build()
        tempDir = File.createTempFile("test", "download").apply {
            delete()
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun createSource(): KidsNoteSource {
        val json = kotlinx.serialization.json.Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            encodeDefaults = true
        }
        val retrofit = retrofit2.Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(okHttpClient)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
        return KidsNoteSource(okHttpClient, retrofit.create(KidsNoteApi::class.java), cookieJar)
    }

    private fun json(body: String) = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun childrenJson() = """{"results":[{"id":1,"name":"아기"}]}"""
    private fun childrenWithCenterJson() = """{"results":[{"id":1,"name":"아기","enrollment":{"center_id":99}}]}"""
    private fun meInfoJson() = """{"children":[{"id":1,"name":"아기"}]}"""

    private fun imageJson(id: Long, url: String) =
        """{"id":$id,"url":"$url","file_size":10,"mime_type":"image/jpeg"}"""

    private fun videoJson(id: Long, url: String) =
        """{"id":$id,"url":"$url","file_size":20,"mime_type":"video/mp4"}"""

    private fun postJson(
        id: Long,
        title: String,
        created: String,
        images: String = "",
        video: String = "null",
    ) = """{"id":$id,"title":"$title","attached_images":[$images],"attached_video":$video,"created":"$created"}"""

    private fun pageJson(results: String, next: String? = null) = """{"results":[$results],"next":${next?.let { "\"$it\"" } ?: "null"},"count":1}"""

    private fun query(
        vararg boards: BoardType,
        includeVideos: Boolean = true,
        cutoffMillis: Long? = null,
    ) = MediaQuery(
        enabledBoards = boards.toSet(),
        includeVideos = includeVideos,
        cutoffMillis = cutoffMillis,
    )

    @Test
    fun fetchChildren_shouldReturnProfiles() = runBlocking {
        server.enqueue(json(childrenJson()))
        val children = createSource().fetchChildren()
        assertEquals(1, children.size)
        assertEquals(1L, children[0].id)
        assertEquals("아기", children[0].name)
        assertEquals("/api/v1/me/children?page_size=1000", server.takeRequest().path)
    }

    @Test
    fun fetchChildren_shouldThrowSessionExpiredOn401() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        try {
            createSource().fetchChildren()
            fail("Expected SessionExpired")
        } catch (e: SourceException.SessionExpired) {
            // expected
        }
    }

    @Test
    fun fetchChildren_shouldFallbackToMyInfoOn404() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(json(meInfoJson()))

        val children = createSource().fetchChildren()

        assertEquals(1, children.size)
        assertEquals("아기", children.single().name)
        assertEquals("/api/v1/me/children?page_size=1000", server.takeRequest().path)
        assertEquals("/api/v1/me/info", server.takeRequest().path)
    }

    @Test
    fun fetchChildren_shouldFallbackToMyInfoWhenResultsAreEmpty() = runBlocking {
        server.enqueue(json("""{"results":[]}"""))
        server.enqueue(json(meInfoJson()))

        val children = createSource().fetchChildren()

        assertEquals(1, children.size)
        assertEquals("/api/v1/me/children?page_size=1000", server.takeRequest().path)
        assertEquals("/api/v1/me/info", server.takeRequest().path)
    }

    @Test
    fun authenticate_shouldPostJsonLoginAndValidateChildren() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Set-Cookie", "sessionid=abc123; Path=/; HttpOnly")
                .setBody("{}"),
        )
        server.enqueue(json(childrenJson()))

        cookieJar.saveFromResponse(
            server.url("/"),
            listOf(
                okhttp3.Cookie.Builder()
                    .name("old_session")
                    .value("old-value")
                    .domain("localhost")
                    .path("/")
                    .build(),
            ),
        )
        KidsNoteSource.create(
            credentialStore,
            baseUrl = server.url("/").toString(),
        ).authenticate(SourceCredentials("test-user", "test-password"))

        val loginRequest = server.takeRequest()
        assertEquals("/api/web/login/", loginRequest.path)
        assertNull(loginRequest.getHeader("Cookie"))
        assertTrue(loginRequest.getHeader("Content-Type")?.startsWith("application/json") == true)
        assertEquals("application/json", loginRequest.getHeader("Accept"))
        assertTrue(loginRequest.getHeader("User-Agent")?.contains("Mozilla/5.0") == true)
        val body = loginRequest.body.readUtf8()
        assertTrue(body.contains("\"username\":\"test-user\""))
        assertTrue(body.contains("\"password\":\"test-password\""))
        assertTrue(body.contains("\"remember_me\":true"))
        assertEquals("/api/v1/me/children?page_size=1000", server.takeRequest().path)
        assertTrue(credentialStore.getCookies()!!.contains("sessionid"))
    }

    @Test
    fun authenticate_shouldThrowAuthenticationFailedOn400() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"err_code\":\"invalid_login\"}"),
        )

        try {
            createSource().authenticate(SourceCredentials("test-user", "bad-password"))
            fail("Expected AuthenticationFailed")
        } catch (e: SourceException.AuthenticationFailed) {
            assertTrue(e.message.orEmpty().contains("400"))
            assertFalse(e.message.orEmpty().contains("invalid_login"))
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun webLoginRequestToString_shouldMaskCredentials() {
        val rendered = WebLoginRequest("secret-user", "secret-password").toString()

        assertFalse(rendered.contains("secret-user"))
        assertFalse(rendered.contains("secret-password"))
        assertTrue(rendered.contains("username=***"))
        assertTrue(rendered.contains("password=***"))
    }

    @Test
    fun fetchMediaItems_shouldFetchNoticeWithMetadata() = runBlocking {
        server.enqueue(json(childrenWithCenterJson()))
        server.enqueue(json(pageJson(postJson(
            id = 300,
            title = "공지사항",
            created = "2024-01-15T10:30:00Z",
            images = "${imageJson(1, "https://example.com/a.jpg")},${imageJson(2, "https://example.com/b.jpg")}",
        ))))

        val items = createSource().fetchMediaItems(query(BoardType.NOTICE))

        assertEquals(2, items.size)
        assertTrue(items.all { it.boardType == BoardType.NOTICE })
        assertTrue(items.all { it.postTitle == "공지사항" })
        assertTrue(items.all { it.childId == 1L })
        assertEquals(listOf(1, 2), items.map { it.attachmentIndex })
        server.takeRequest()
        assertEquals("/api/v1/centers/99/notices/?child=1&page_size=50", server.takeRequest().path)
    }

    @Test
    fun fetchMediaItems_shouldSkipNoticesWhenCenterIsMissing() = runBlocking {
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson(postJson(1, "알림장", "2024-01-15T10:30:00Z", imageJson(1, "https://example.com/report.jpg")))))
        server.enqueue(json(pageJson(postJson(2, "앨범", "2024-01-15T10:30:00Z", imageJson(2, "https://example.com/album.jpg")))))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT, BoardType.ALBUM, BoardType.NOTICE))

        assertEquals(2, items.size)
        assertEquals(setOf(BoardType.REPORT, BoardType.ALBUM), items.map { it.boardType }.toSet())
        assertEquals(3, server.requestCount)
    }

    @Test
    fun fetchMediaItems_shouldSkipNotice404AndKeepOtherBoards() = runBlocking {
        server.enqueue(json(childrenWithCenterJson()))
        server.enqueue(json(pageJson(postJson(1, "알림장", "2024-01-15T10:30:00Z", imageJson(1, "https://example.com/report.jpg")))))
        server.enqueue(json(pageJson(postJson(2, "앨범", "2024-01-15T10:30:00Z", imageJson(2, "https://example.com/album.jpg")))))
        server.enqueue(MockResponse().setResponseCode(404))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT, BoardType.ALBUM, BoardType.NOTICE))

        assertEquals(2, items.size)
        assertEquals(setOf(BoardType.REPORT, BoardType.ALBUM), items.map { it.boardType }.toSet())
        assertEquals(4, server.requestCount)
    }

    @Test
    fun fetchMediaItems_shouldThrowSessionExpiredOnNotice401() = runBlocking {
        server.enqueue(json(childrenWithCenterJson()))
        server.enqueue(MockResponse().setResponseCode(401))

        try {
            createSource().fetchMediaItems(query(BoardType.NOTICE))
            fail("Expected SessionExpired")
        } catch (e: SourceException.SessionExpired) {
            // expected
        }
    }

    @Test
    fun fetchMediaItems_shouldSkipNotice403() = runBlocking {
        server.enqueue(json(childrenWithCenterJson()))
        server.enqueue(MockResponse().setResponseCode(403))

        val items = createSource().fetchMediaItems(query(BoardType.NOTICE))

        assertTrue(items.isEmpty())
    }

    @Test
    fun fetchMediaItems_shouldOnlyCallEnabledBoard() = runBlocking {
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson("")))
        createSource().fetchMediaItems(query(BoardType.REPORT))

        assertEquals(2, server.requestCount)
        server.takeRequest()
        assertTrue(server.takeRequest().path?.contains("/reports/") == true)
    }

    @Test
    fun fetchMediaItems_shouldExcludeVideosWhenDisabled() = runBlocking {
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson(postJson(
            id = 100,
            title = "알림장",
            created = "2024-01-15T10:30:00Z",
            images = imageJson(1, "https://example.com/a.jpg"),
            video = videoJson(2, "https://example.com/v.mp4"),
        ))))

        val items = createSource().fetchMediaItems(
            query(BoardType.REPORT, includeVideos = false)
        )
        assertEquals(1, items.size)
        assertEquals(MediaType.IMAGE, items[0].mediaType)
    }

    @Test
    fun fetchMediaItems_shouldStopBeforeNextPageAtCutoff() = runBlocking {
        val cutoff = Instant.parse("2024-01-15T10:00:00Z").toEpochMilli()
        val newPost = postJson(
            id = 101,
            title = "새 글",
            created = "2024-01-15T10:30:00Z",
            images = imageJson(1, "https://example.com/new.jpg"),
        )
        val oldPost = postJson(
            id = 100,
            title = "이전 글",
            created = "2024-01-14T10:30:00Z",
            images = imageJson(2, "https://example.com/old.jpg"),
        )
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson("$newPost,$oldPost", "/reports/page2")))
        server.enqueue(json(pageJson(oldPost)))

        val items = createSource().fetchMediaItems(
            query(BoardType.REPORT, cutoffMillis = cutoff)
        )

        assertEquals(1, items.size)
        assertEquals("새 글", items[0].postTitle)
        assertEquals(2, server.requestCount)
        server.takeRequest()
        assertTrue(server.takeRequest().path?.contains("/reports/") == true)
    }

    @Test
    fun fetchMediaItems_shouldMapRealAttachmentFieldsAndDateWritten() = runBlocking {
        val post = """{"id":100,"title":"첨부","attached_images":[{"id":1,"original":"https://example.com/original.jpg","large":"https://example.com/unused-large.jpg","original_file_name":"original-name.jpg","file_size":10,"mime_type":"image/jpeg"},{"id":2,"large":"https://example.com/large.jpg","original_file_name":"large-name.jpg","file_size":11,"mime_type":"image/jpeg"}],"attached_video":{"id":2,"high":"https://example.com/high.mp4","file_size":20,"mime_type":"video/mp4"},"attached_videos":[{"id":2,"low":"https://example.com/duplicate.mp4"},{"id":3,"low_url":"https://example.com/low.mp4","original_file_name":"low-name.mp4"}],"date_written":"2024-05-01"}"""
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson(post)))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT))

        val images = items.filter { it.mediaType == MediaType.IMAGE }
        val videos = items.filter { it.mediaType == MediaType.VIDEO }
        assertEquals(4, items.size)
        assertEquals(
            listOf("https://example.com/original.jpg", "https://example.com/large.jpg"),
            images.map { it.downloadUrl },
        )
        assertEquals(
            listOf("original-name.jpg", "large-name.jpg"),
            images.map { it.fileName },
        )
        assertEquals(2, videos.size)
        assertEquals(
            listOf("https://example.com/high.mp4", "https://example.com/low.mp4"),
            videos.map { it.downloadUrl },
        )
        assertEquals(listOf(1, 2), videos.map { it.attachmentIndex })
        val expectedDate = LocalDate.parse("2024-05-01")
            .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertTrue(items.all { it.takenAtMillis == expectedDate })
    }

    @Test
    fun fetchMediaItems_shouldParseFlexibleAttachmentSchema() = runBlocking {
        val post = """{"id":"100","subject":"변형 게시물","attached_video":[],"attached_images":[{"id":"img-uuid-1","image":"https://example.com/variant.jpg","file_size":"12.5","file_name":"variant.jpg","mime_type":"image/jpeg"}],"date":"2024-05-01"}"""
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson(post)))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT))

        assertEquals(1, items.size)
        val media = items.single()
        assertEquals(MediaType.IMAGE, media.mediaType)
        assertEquals("https://example.com/variant.jpg", media.downloadUrl)
        assertEquals("variant.jpg", media.fileName)
        assertEquals(12L, media.expectedFileSize)
        assertTrue(media.mediaId.contains("img-uuid-1"))
        val expectedDate = LocalDate.parse("2024-05-01")
            .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals(expectedDate, media.takenAtMillis)
    }

    @Test
    fun fetchMediaItems_shouldParsePrimitiveImagesAndSingleVideoObject() = runBlocking {
        val post = """{"id":101,"title":"프리미티브","images":["https://example.com/primitive.jpg"],"videos":{"id":"vid-1","video":"https://example.com/single.mp4"}}"""
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson(post)))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT))

        assertEquals(2, items.size)
        assertEquals(
            setOf("https://example.com/primitive.jpg", "https://example.com/single.mp4"),
            items.map { it.downloadUrl }.toSet(),
        )
    }

    @Test
    fun fetchMediaItems_shouldParseTopLevelArray() = runBlocking {
        val post = postJson(
            id = 100,
            title = "배열 응답",
            created = "2024-01-15T10:30:00Z",
            images = imageJson(1, "https://example.com/array.jpg"),
        )
        server.enqueue(json(childrenJson()))
        server.enqueue(json("[$post]"))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT))

        assertEquals(1, items.size)
        assertEquals("https://example.com/array.jpg", items.single().downloadUrl)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun fetchMediaItems_shouldIgnoreNumericNextValue() = runBlocking {
        val post = postJson(
            id = 100,
            title = "숫자 next",
            created = "2024-01-15T10:30:00Z",
            images = imageJson(1, "https://example.com/numeric-next.jpg"),
        )
        server.enqueue(json(childrenJson()))
        server.enqueue(json("""{"results":[$post],"next":2}"""))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT))

        assertEquals(1, items.size)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun fetchMediaItems_shouldReadSecondEnrollmentCenter() = runBlocking {
        val children = """{"results":[{"id":1,"name":"아기","enrollments":[{},{"center_id":77}]}]}"""
        server.enqueue(json(children))
        server.enqueue(json(pageJson("")))

        createSource().fetchMediaItems(query(BoardType.NOTICE))

        server.takeRequest()
        assertEquals("/api/v1/centers/77/notices/?child=1&page_size=50", server.takeRequest().path)
    }

    @Test
    fun fetchMediaItems_shouldWrapNonHttpErrorWithStageAndClass() = runBlocking {
        server.enqueue(json(childrenJson()))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{"),
        )

        try {
            createSource().fetchMediaItems(query(BoardType.REPORT))
            fail("Expected NetworkError")
        } catch (e: SourceException.NetworkError) {
            val message = e.message.orEmpty()
            assertTrue(message.startsWith("Error (reports:"))
            assertTrue(message.contains("Exception"))
            assertFalse(message.contains("{"))
            assertFalse(message.contains("https://"))
            assertFalse(message.contains("아기"))
        }
    }

    @Test
    fun parsedChildToString_shouldMaskName() {
        val rendered = ParsedChild(id = 1, name = "secret-child", centerId = null).toString()

        assertFalse(rendered.contains("secret-child"))
        assertTrue(rendered.contains("name=***"))
    }

    @Test
    fun downloadToFile_shouldDownloadSuccessfully() = runBlocking {
        val content = "fake image content".toByteArray()
        server.enqueue(MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Length", content.size)
            .setBody(Buffer().write(content)))
        val item = downloadItem(server.url("/download/test.jpg").toString(), content.size.toLong())
        val destination = File(tempDir, "downloaded.jpg")

        val result = KidsNoteSource.create(
            credentialStore,
            baseUrl = server.url("/").toString(),
        ).downloadToFile(item, destination)

        assertEquals(content.size.toLong(), result.bytesWritten)
        assertEquals(content.size.toLong(), destination.length())
        assertEquals("*/*", server.takeRequest().getHeader("Accept"))
    }

    @Test
    fun downloadToFile_shouldRejectExpectedSizeMismatch() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("short"))
        val item = downloadItem(server.url("/download/short.jpg").toString(), 1000L)
        val destination = File(tempDir, "short.jpg")
        try {
            createSource().downloadToFile(item, destination)
            fail("Expected IntegrityError")
        } catch (e: SourceException.IntegrityError) {
            // expected
        }
        assertFalse(destination.exists())
    }

    @Test
    fun downloadToFile_shouldRejectContentLengthMismatch() = runBlocking {
        server.enqueue(MockResponse()
            .setResponseCode(200)
            .setBody("short")
            .setHeader("Content-Length", 1000))
        val item = downloadItem(server.url("/download/length.jpg").toString(), null)
        val destination = File(tempDir, "length.jpg")
        try {
            createSource().downloadToFile(item, destination)
            fail("Expected IntegrityError")
        } catch (e: SourceException.IntegrityError) {
            // expected
        }
        assertFalse(destination.exists())
    }

    @Test
    fun downloadToFile_shouldCancelCallWhenCoroutineIsCancelled() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeadersDelay(10, TimeUnit.SECONDS)
                .setBody("content"),
        )
        val item = downloadItem(server.url("/download/cancel.jpg").toString(), null)
        val destination = File(tempDir, "cancel.jpg")
        val job = launch(Dispatchers.IO) {
            createSource().downloadToFile(item, destination)
        }

        val request = server.takeRequest(5, TimeUnit.SECONDS)
        job.cancelAndJoin()

        assertTrue(request != null)
        assertFalse(destination.exists())
    }

    @Test
    fun downloadToFile_shouldThrowSessionExpiredOn401() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val item = downloadItem(server.url("/download/401.jpg").toString(), null)
        try {
            createSource().downloadToFile(item, File(tempDir, "401.jpg"))
            fail("Expected SessionExpired")
        } catch (e: SourceException.SessionExpired) {
            // expected
        }
    }

    @Test
    fun persistentCookieJar_shouldPersistAndRespectPathBoundary() {
        val cookie = okhttp3.Cookie.Builder()
            .name("sessionid")
            .value("abc123")
            .domain("localhost")
            .path("/foo")
            .build()
        cookieJar.saveFromResponse(server.url("/"), listOf(cookie))

        assertTrue(credentialStore.getCookies()!!.contains("sessionid"))
        assertTrue(cookieJar.loadForRequest(server.url("/foobar")).isEmpty())
        assertEquals(1, cookieJar.loadForRequest(server.url("/foo/bar")).size)
    }

    @Test
    fun persistedCookieToString_shouldMaskValue() {
        val cookie = PersistedCookie(
            name = "sessionid",
            value = "super-secret-value",
            domain = "example.com",
            path = "/",
            expiresAtMillis = null,
            secure = true,
            hostOnly = true,
            permanent = false,
        )

        assertFalse(cookie.toString().contains("super-secret-value"))
        assertTrue(cookie.toString().contains("value=***"))
    }

    @Test
    fun parseDate_shouldSupportIso8601Variants() {
        val source = createSource()
        val method = KidsNoteSource::class.java.getDeclaredMethod("parseDate", String::class.java)
        method.isAccessible = true
        val offsetValue = "2024-01-15T10:30:00+09:00"
        assertEquals(
            OffsetDateTime.parse(offsetValue).toInstant().toEpochMilli(),
            method.invoke(source, offsetValue),
        )
        val utcValue = "2024-01-15T10:30:00.123Z"
        assertEquals(
            Instant.parse(utcValue).toEpochMilli(),
            method.invoke(source, utcValue),
        )
        val dateOnly = "2024-05-01"
        assertEquals(
            LocalDate.parse(dateOnly).atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli(),
            method.invoke(source, dateOnly),
        )
    }

    @Test
    fun fetchMediaItems_shouldDeduplicateImagesAcrossKeys() = runBlocking {
        // attached_images와 images에 같은 이미지가 함께 내려오는 경우 테스트
        val post = """{"id":200,"title":"중복 테스트","attached_images":[{"id":1,"url":"https://example.com/same.jpg","file_size":10}],"images":[{"id":1,"url":"https://example.com/same.jpg","file_size":10},{"id":2,"url":"https://example.com/other.jpg","file_size":20}],"created":"2024-01-15T10:30:00Z"}"""
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson(post)))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT))

        // 중복 제거 후 2개만 반환되어야 함 (same.jpg는 한 번만)
        assertEquals(2, items.size)
        val urls = items.map { it.downloadUrl }.toSet()
        assertEquals(
            setOf("https://example.com/same.jpg", "https://example.com/other.jpg"),
            urls,
        )
    }

    @Test
    fun fetchMediaItems_shouldDeduplicateImagesByUrl() = runBlocking {
        // id가 다른데 url이 같은 경우 테스트
        val post = """{"id":201,"title":"URL 중복 테스트","attached_images":[{"id":1,"url":"https://example.com/dup.jpg"}],"images":[{"id":2,"url":"https://example.com/dup.jpg"}],"created":"2024-01-15T10:30:00Z"}"""
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson(post)))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT))

        // URL이 같으므로 1개만 반환되어야 함
        assertEquals(1, items.size)
        assertEquals("https://example.com/dup.jpg", items[0].downloadUrl)
    }

    @Test
    fun fetchMediaItems_shouldHandleNaNFileSize() = runBlocking {
        // file_size가 "NaN"인 경우 안전하게 처리
        val post = """{"id":202,"title":"NaN 테스트","attached_images":[{"id":1,"url":"https://example.com/nan.jpg","file_size":"NaN"}],"created":"2024-01-15T10:30:00Z"}"""
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson(post)))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT))

        assertEquals(1, items.size)
        // NaN은 null로 처리되어야 함 (예외 발생하지 않음)
        assertEquals(null, items[0].expectedFileSize)
    }

    @Test
    fun fetchMediaItems_shouldHandleInfinityFileSize() = runBlocking {
        // file_size가 "Infinity"인 경우 안전하게 처리
        val post = """{"id":203,"title":"Infinity 테스트","attached_images":[{"id":1,"url":"https://example.com/inf.jpg","file_size":"Infinity"}],"created":"2024-01-15T10:30:00Z"}"""
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson(post)))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT))

        assertEquals(1, items.size)
        // Infinity는 null로 처리되어야 함
        assertEquals(null, items[0].expectedFileSize)
    }

    @Test
    fun fetchMediaItems_shouldHandleNumericStringFileSize() = runBlocking {
        // file_size가 숫자 문자열인 경우 correctly 파싱
        val post = """{"id":204,"title":"숫자 문자열 테스트","attached_images":[{"id":1,"url":"https://example.com/num.jpg","file_size":"12345"}],"created":"2024-01-15T10:30:00Z"}"""
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson(post)))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT))

        assertEquals(1, items.size)
        assertEquals(12345L, items[0].expectedFileSize)
    }

    @Test
    fun fetchMediaItems_shouldHandleDecimalStringFileSize() = runBlocking {
        // file_size가 소수 문자열인 경우 correctly 파싱 (12.5 → 12)
        val post = """{"id":205,"title":"소수 문자열 테스트","attached_images":[{"id":1,"url":"https://example.com/dec.jpg","file_size":"12.5"}],"created":"2024-01-15T10:30:00Z"}"""
        server.enqueue(json(childrenJson()))
        server.enqueue(json(pageJson(post)))

        val items = createSource().fetchMediaItems(query(BoardType.REPORT))

        assertEquals(1, items.size)
        assertEquals(12L, items[0].expectedFileSize)
    }

    private fun downloadItem(url: String, expectedSize: Long?): MediaItem = MediaItem(
        mediaId = "download_${url.hashCode()}",
        sourceType = "kidsnote",
        childName = "아기",
        fileName = "test.jpg",
        mediaType = MediaType.IMAGE,
        mimeType = "image/jpeg",
        downloadUrl = url,
        expectedFileSize = expectedSize,
        takenAtMillis = System.currentTimeMillis(),
    )
}
