package com.personal.bebesync.domain.engine

import com.personal.bebesync.domain.model.AppUpdateInfo
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class UpdateCheckerTest {

    private fun createUpdateInfo(
        versionName: String = "1.0.2",
        apkDownloadUrl: String = "https://github.com/user/repo/releases/download/v1.0.2/app.apk",
    ) = AppUpdateInfo(
        versionName = versionName,
        tagName = "v$versionName",
        releaseNotes = "Test release",
        apkDownloadUrl = apkDownloadUrl,
        apkFileName = "app.apk",
        apkSizeBytes = 1000L,
        releasePageUrl = "https://github.com/user/repo/releases/tag/v$versionName",
    )

    private class FakeUpdateRepository(
        private val release: AppUpdateInfo?,
    ) : UpdateRepository {
        override suspend fun fetchLatestRelease(): AppUpdateInfo? = release

        override suspend fun downloadApk(
            url: String,
            destinationFile: File,
            onProgress: (Long, Long) -> Unit,
        ): File = destinationFile
    }

    @Test
    fun `checkForUpdate returns update when newer version available`() = runTest {
        val repo = FakeUpdateRepository(createUpdateInfo("1.0.2"))
        val checker = UpdateChecker("1.0.1", repo)
        val result = checker.checkForUpdate()
        assertEquals("1.0.2", result?.versionName)
    }

    @Test
    fun `checkForUpdate returns null when same version`() = runTest {
        val repo = FakeUpdateRepository(createUpdateInfo("1.0.1"))
        val checker = UpdateChecker("1.0.1", repo)
        val result = checker.checkForUpdate()
        assertNull(result)
    }

    @Test
    fun `checkForUpdate returns null when older version`() = runTest {
        val repo = FakeUpdateRepository(createUpdateInfo("1.0.0"))
        val checker = UpdateChecker("1.0.1", repo)
        val result = checker.checkForUpdate()
        assertNull(result)
    }

    @Test
    fun `checkForUpdate returns null when no release`() = runTest {
        val repo = FakeUpdateRepository(null)
        val checker = UpdateChecker("1.0.1", repo)
        val result = checker.checkForUpdate()
        assertNull(result)
    }

    @Test
    fun `checkForUpdate blocks non-https URL`() = runTest {
        val repo = FakeUpdateRepository(
            createUpdateInfo("1.0.2", "http://github.com/user/repo/app.apk")
        )
        val checker = UpdateChecker("1.0.1", repo)
        val result = checker.checkForUpdate()
        assertNull(result)
    }

    @Test
    fun `checkForUpdate blocks untrusted host`() = runTest {
        val repo = FakeUpdateRepository(
            createUpdateInfo("1.0.2", "https://evil.com/app.apk")
        )
        val checker = UpdateChecker("1.0.1", repo)
        val result = checker.checkForUpdate()
        assertNull(result)
    }

    @Test
    fun `isTrustedDownloadUrl accepts github hosts`() {
        val checker = UpdateChecker("1.0.1", FakeUpdateRepository(null))
        assertTrue(checker.isTrustedDownloadUrl("https://github.com/user/repo/app.apk"))
        assertTrue(checker.isTrustedDownloadUrl("https://objects.githubusercontent.com/app.apk"))
        assertTrue(checker.isTrustedDownloadUrl("https://release-assets.githubusercontent.com/app.apk"))
        assertTrue(checker.isTrustedDownloadUrl("https://github-releases.githubusercontent.com/app.apk"))
    }

    @Test
    fun `isTrustedDownloadUrl rejects non-https and untrusted hosts`() {
        val checker = UpdateChecker("1.0.1", FakeUpdateRepository(null))
        assertEquals(false, checker.isTrustedDownloadUrl("http://github.com/app.apk"))
        assertEquals(false, checker.isTrustedDownloadUrl("https://evil.com/app.apk"))
        assertEquals(false, checker.isTrustedDownloadUrl("ftp://github.com/app.apk"))
    }

    @Test
    fun `isTrustedDownloadUrl supports custom trusted hosts`() {
        val checker = UpdateChecker(
            "1.0.1",
            FakeUpdateRepository(null),
            trustedHosts = setOf("my-custom-host.com"),
        )
        assertTrue(checker.isTrustedDownloadUrl("https://my-custom-host.com/app.apk"))
        assertEquals(false, checker.isTrustedDownloadUrl("https://github.com/app.apk"))
    }

    @Test
    fun `isTrustedDownloadUrl blocks host spoofing URLs and allows valid query URL`() {
        val checker = UpdateChecker("1.0.1", FakeUpdateRepository(null))
        assertFalse(checker.isTrustedDownloadUrl("https://github.com:443@evil.com/app.apk"))
        assertFalse(checker.isTrustedDownloadUrl("https://github.com@evil.com/app.apk"))
        assertFalse(checker.isTrustedDownloadUrl("https://github.com.evil.com/app.apk"))
        assertFalse(checker.isTrustedDownloadUrl("https://github.com\\@evil.com/app.apk"))
        assertFalse(checker.isTrustedDownloadUrl("   "))
        assertFalse(checker.isTrustedDownloadUrl("https://github.com/app.apk\n"))
        assertTrue(checker.isTrustedDownloadUrl("https://github.com/app.apk?x=1"))
    }

    @Test
    fun `isTrustedDownloadUrl accepts uppercase scheme and host`() {
        val checker = UpdateChecker("1.0.1", FakeUpdateRepository(null))
        assertTrue(checker.isTrustedDownloadUrl("HTTPS://GITHUB.COM/user/repo/app.apk"))
    }

    @Test
    fun `downloadApk rejects untrusted URL without exposing URL in exception message`() = runTest {
        val checker = UpdateChecker("1.0.1", FakeUpdateRepository(null))
        val maliciousUrl = "https://github.com:443@evil.com/secret-token/app.apk"
        val destFile = File(System.getProperty("java.io.tmpdir"), "unused.apk")
        try {
            checker.downloadApk(maliciousUrl, destFile)
            fail("Expected SecurityException")
        } catch (e: SecurityException) {
            assertEquals("Untrusted download URL", e.message)
            assertFalse(e.message.orEmpty().contains("evil.com"))
            assertFalse(e.message.orEmpty().contains("secret-token"))
        }
    }
}
