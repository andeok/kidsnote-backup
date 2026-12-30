package com.personal.bebesync.data.update

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AndroidApkInstallerTest {

    private lateinit var context: Context
    private lateinit var installer: AndroidApkInstaller

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        installer = AndroidApkInstaller(context)
        installer.cleanupOldApks()
    }

    @After
    fun tearDown() {
        installer.cleanupOldApks()
    }

    @Test
    fun `resolveApkFile sanitizes path traversal tagName inside updatesDir`() {
        val resolved = installer.resolveApkFile("v9.9.9-/../../../evil")
        val updatesCanonical = installer.updatesDir().canonicalFile

        assertEquals(updatesCanonical, resolved.canonicalFile.parentFile)
        assertFalse(resolved.name.contains(".."))
        assertFalse(resolved.name.contains("/"))
        assertFalse(resolved.name.contains("\\"))
        assertTrue(resolved.name.startsWith("BebeSync-"))
        assertTrue(resolved.name.endsWith(".apk"))
    }

    @Test
    fun `resolveApkFile falls back to latest when tagName has only unsafe chars`() {
        val resolved = installer.resolveApkFile(".../..")
        assertEquals(installer.updatesDir().canonicalFile, resolved.canonicalFile.parentFile)
        assertEquals("BebeSync-latest.apk", resolved.name)
    }

    @Test
    fun `createInstallIntent uses FileProvider content URI with read grant`() {
        val apkFile = installer.resolveApkFile("v1.0.2")
        apkFile.writeBytes(byteArrayOf(1, 2, 3, 4))

        val intent = installer.createInstallIntent(apkFile)

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("content", intent.data?.scheme)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertTrue((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
    }
}
