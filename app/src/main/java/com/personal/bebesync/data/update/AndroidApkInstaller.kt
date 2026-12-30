package com.personal.bebesync.data.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * Android APK 설치를 담당하는 클래스.
 * FileProvider를 사용해 file:// URI 노출을 방지합니다.
 */
class AndroidApkInstaller(private val context: Context) {

    companion object {
        private val UNSAFE_TAG_CHARS = Regex("[^A-Za-z0-9._-]")
        private val CONSECUTIVE_DOTS = Regex("\\.{2,}")
    }

    fun updatesDir(): File {
        return File(context.cacheDir, "updates").apply { mkdirs() }
    }

    fun resolveApkFile(tagName: String): File {
        val safeTag = tagName
            .replace(UNSAFE_TAG_CHARS, "_")
            .replace(CONSECUTIVE_DOTS, "_")
            .trim('.', '_')
            .ifEmpty { "latest" }
        val dir = updatesDir().canonicalFile
        val file = File(dir, "BebeSync-$safeTag.apk")
        require(file.canonicalFile.parentFile == dir) { "Invalid APK path" }
        return file
    }

    fun cleanupOldApks() {
        updatesDir().listFiles()?.forEach { it.delete() }
    }

    fun canInstallPackages(): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun createUnknownSourcesSettingsIntent(): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun createInstallIntent(apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun launchInstall(apkFile: File): Boolean {
        if (!canInstallPackages()) {
            try {
                context.startActivity(createUnknownSourcesSettingsIntent())
            } catch (_: ActivityNotFoundException) {
                // 설정 화면을 열 수 없으면 무시
            } catch (_: SecurityException) {
                // 보안 예외도 무시
            }
            return false
        }
        return try {
            context.startActivity(createInstallIntent(apkFile))
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
