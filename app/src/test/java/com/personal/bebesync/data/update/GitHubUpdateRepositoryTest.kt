package com.personal.bebesync.data.update

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

class GitHubUpdateRepositoryTest {

    private lateinit var server: MockWebServer
    private lateinit var repository: GitHubUpdateRepository
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tempDir = createTempDir()
        repository = GitHubUpdateRepository(
            okHttpClient = OkHttpClient(),
            apiUrl = server.url("/releases/latest").toString(),
            allowCleartextForTests = true,
            trustedHosts = setOf("localhost", "127.0.0.1"),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun createTempDir(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "bebesync-test-${System.nanoTime()}")
        dir.mkdirs()
        return dir
    }

    @Test
    fun `fetchLatestRelease parses valid release`() = runTest {
        val json = """
            {
                "tag_name": "v1.0.2",
                "html_url": "https://github.com/user/repo/releases/tag/v1.0.2",
                "body": "Bug fixes and improvements",
                "draft": false,
                "prerelease": false,
                "assets": [
                    {
                        "name": "app-v1.0.2.apk",
                        "browser_download_url": "https://github.com/user/repo/releases/download/v1.0.2/app-v1.0.2.apk",
                        "size": 12345678
                    }
                ]
            }
        """.trimIndent()
        server.enqueue(MockResponse().setBody(json).setResponseCode(200))

        val result = repository.fetchLatestRelease()

        assertEquals("1.0.2", result?.versionName)
        assertEquals("v1.0.2", result?.tagName)
        assertEquals("Bug fixes and improvements", result?.releaseNotes)
        assertEquals("app-v1.0.2.apk", result?.apkFileName)
        assertEquals(12345678L, result?.apkSizeBytes)
        assertTrue(result?.apkDownloadUrl?.startsWith("https://") == true)
    }

    @Test
    fun `fetchLatestRelease returns null for 404`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        val result = repository.fetchLatestRelease()
        assertNull(result)
    }

    @Test
    fun `fetchLatestRelease returns null for draft`() = runTest {
        val json = """
            {
                "tag_name": "v1.0.2",
                "html_url": "https://github.com/user/repo/releases/tag/v1.0.2",
                "body": "Draft release",
                "draft": true,
                "prerelease": false,
                "assets": []
            }
        """.trimIndent()
        server.enqueue(MockResponse().setBody(json).setResponseCode(200))
        val result = repository.fetchLatestRelease()
        assertNull(result)
    }

    @Test
    fun `fetchLatestRelease returns null for prerelease`() = runTest {
        val json = """
            {
                "tag_name": "v1.0.2-beta",
                "html_url": "https://github.com/user/repo/releases/tag/v1.0.2-beta",
                "body": "Pre-release",
                "draft": false,
                "prerelease": true,
                "assets": []
            }
        """.trimIndent()
        server.enqueue(MockResponse().setBody(json).setResponseCode(200))
        val result = repository.fetchLatestRelease()
        assertNull(result)
    }

    @Test
    fun `fetchLatestRelease returns null when no apk asset`() = runTest {
        val json = """
            {
                "tag_name": "v1.0.2",
                "html_url": "https://github.com/user/repo/releases/tag/v1.0.2",
                "body": "No APK",
                "draft": false,
                "prerelease": false,
                "assets": [
                    {
                        "name": "readme.txt",
                        "browser_download_url": "https://github.com/user/repo/releases/download/v1.0.2/readme.txt",
                        "size": 100
                    }
                ]
            }
        """.trimIndent()
        server.enqueue(MockResponse().setBody(json).setResponseCode(200))
        val result = repository.fetchLatestRelease()
        assertNull(result)
    }

    @Test
    fun `fetchLatestRelease throws IOException on server error`() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        try {
            repository.fetchLatestRelease()
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message?.contains("HTTP 500") == true)
        }
    }

    @Test
    fun `fetchLatestRelease sends no Cookie header`() = runTest {
        server.enqueue(MockResponse().setBody("{}").setResponseCode(200))
        repository.fetchLatestRelease()
        val request: RecordedRequest = server.takeRequest()
        assertNull(request.getHeader("Cookie"))
    }

    @Test
    fun `downloadApk streams file with progress`() = runTest {
        val content = ByteArray(10000) { it.toByte() }
        server.enqueue(MockResponse()
            .setBody(String(content, Charsets.ISO_8859_1))
            .setHeader("Content-Length", content.size)
            .setResponseCode(200))

        val destFile = File(tempDir, "test.apk")
        val progressCalls = mutableListOf<Pair<Long, Long>>()
        val result = repository.downloadApk(
            server.url("/app.apk").toString(),
            destFile,
        ) { downloaded, total ->
            progressCalls.add(downloaded to total)
        }

        assertTrue(result.exists())
        assertEquals(content.size.toLong(), result.length())
        assertTrue(progressCalls.isNotEmpty())
        assertEquals(content.size.toLong(), progressCalls.last().first)
    }

    @Test
    fun `downloadApk deletes file on content length mismatch`() = runTest {
        // Content-Length를 실제보다 크게 설정
        server.enqueue(MockResponse()
            .setBody("short content")
            .setHeader("Content-Length", 1000)
            .setResponseCode(200))

        val destFile = File(tempDir, "test_mismatch.apk")
        try {
            repository.downloadApk(server.url("/app.apk").toString(), destFile)
            fail("Expected IOException")
        } catch (e: IOException) {
            //expected
        }
        assertFalse(destFile.exists())
    }

    @Test
    fun `downloadApk sends no Cookie header`() = runTest {
        server.enqueue(MockResponse()
            .setBody("apk content")
            .setResponseCode(200))

        val destFile = File(tempDir, "test_nocookie.apk")
        repository.downloadApk(server.url("/app.apk").toString(), destFile)

        val request: RecordedRequest = server.takeRequest()
        assertNull(request.getHeader("Cookie"))
    }

    @Test
    fun `downloadApk blocks redirect to untrusted host and does not create file`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "https://evil.example/fake.apk")
        )

        val destFile = File(tempDir, "test_untrusted_redirect.apk")
        try {
            repository.downloadApk(server.url("/redirect").toString(), destFile)
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message?.contains("Untrusted redirect host") == true)
        }
        assertFalse(destFile.exists())
    }

    @Test
    fun `downloadApk follows redirect to trusted host`() = runTest {
        val finalUrl = server.url("/final.apk").toString()
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", finalUrl)
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("redirected apk payload")
        )

        val destFile = File(tempDir, "test_trusted_redirect.apk")
        val result = repository.downloadApk(server.url("/start.apk").toString(), destFile)

        assertTrue(result.exists())
        assertEquals("redirected apk payload", result.readText())
    }

    @Test
    fun `downloadApk blocks cleartext http when allowCleartextForTests is false`() = runTest {
        val strictRepository = GitHubUpdateRepository(
            okHttpClient = OkHttpClient(),
            apiUrl = server.url("/releases/latest").toString(),
            allowCleartextForTests = false,
            trustedHosts = setOf("localhost", "127.0.0.1"),
        )
        val destFile = File(tempDir, "test_cleartext.apk")
        try {
            strictRepository.downloadApk(server.url("/app.apk").toString(), destFile)
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message?.contains("Cleartext download not allowed") == true)
        }
        assertFalse(destFile.exists())
    }

    @Test
    fun `downloadApk blocks invalid destination file name`() = runTest {
        val invalidFile = File(tempDir, "bad..name.apk")
        try {
            repository.downloadApk(server.url("/app.apk").toString(), invalidFile)
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message?.contains("Invalid destination file name") == true)
        }
        assertFalse(invalidFile.exists())
    }
}
