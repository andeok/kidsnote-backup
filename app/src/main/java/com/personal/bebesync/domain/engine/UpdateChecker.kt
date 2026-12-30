package com.personal.bebesync.domain.engine

import com.personal.bebesync.domain.model.AppUpdateInfo
import java.io.File
import java.net.URI

/**
 * 업데이트 저장소 인터페이스. 순수 Kotlin으로 Android 의존성 없음.
 */
interface UpdateRepository {
    suspend fun fetchLatestRelease(): AppUpdateInfo?

    suspend fun downloadApk(
        url: String,
        destinationFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File
}

/**
 * 버전 비교 및 신뢰할 수 있는 다운로드 URL 검증을 수행하는 업데이트 체커.
 * 순수 Kotlin으로 Android 의존성 없음.
 */
class UpdateChecker(
    private val currentVersionName: String,
    private val repository: UpdateRepository,
    trustedHosts: Set<String> = DEFAULT_TRUSTED_HOSTS,
) {
    private val normalizedTrustedHosts: Set<String> =
        trustedHosts.map { it.lowercase() }.toSet()

    val currentVersion: String get() = currentVersionName

    companion object {
        val DEFAULT_TRUSTED_HOSTS: Set<String> = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com",
        )
    }

    /**
     * 최신 릴리스를 조회하고, 현재 버전보다 새 버전이며 신뢰할 수 있는 URL일 때만 반환합니다.
     */
    suspend fun checkForUpdate(): AppUpdateInfo? {
        val latest = repository.fetchLatestRelease() ?: return null
        if (!VersionComparator.isNewer(latest.versionName, currentVersionName)) return null
        if (!isTrustedDownloadUrl(latest.apkDownloadUrl)) return null
        return latest
    }

    /**
     * 다운로드 URL이 https 스킴이며 신뢰할 수 있는 호스트인지 검증합니다.
     */
    fun isTrustedDownloadUrl(url: String): Boolean {
        if (url.isBlank()) return false
        if (url.any { it.isISOControl() || it.isWhitespace() || it == '\\' }) return false
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return false
        }
        if (uri.scheme?.lowercase() != "https") return false
        if (uri.userInfo != null ||
            uri.rawUserInfo != null ||
            uri.rawAuthority?.contains('@') == true
        ) {
            return false
        }
        val host = uri.host?.lowercase() ?: return false
        return host in normalizedTrustedHosts
    }

    /**
     * APK 파일을 다운로드합니다. 신뢰할 수 있는 URL인지 먼저 검증합니다.
     */
    suspend fun downloadApk(
        url: String,
        destinationFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File {
        if (!isTrustedDownloadUrl(url)) {
            throw SecurityException("Untrusted download URL")
        }
        return repository.downloadApk(url, destinationFile, onProgress)
    }
}
