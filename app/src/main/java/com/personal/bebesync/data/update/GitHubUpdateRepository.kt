package com.personal.bebesync.data.update

import com.personal.bebesync.domain.engine.UpdateChecker
import com.personal.bebesync.domain.engine.UpdateRepository
import com.personal.bebesync.domain.model.AppUpdateInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * GitHub Releases API를 사용하는 업데이트 저장소.
 * 키즈노트 쿠키 유출을 원천 차단하기 위해 CookieJar가 없는 별도 OkHttpClient를 사용합니다.
 */
class GitHubUpdateRepository(
    private val okHttpClient: OkHttpClient = OkHttpClient(),
    private val apiUrl: String = DEFAULT_API_URL,
    private val allowCleartextForTests: Boolean = false,
    private val trustedHosts: Set<String> = UpdateChecker.DEFAULT_TRUSTED_HOSTS,
) : UpdateRepository {

    private val normalizedTrustedHosts: Set<String> =
        trustedHosts.map { it.lowercase() }.toSet()

    companion object {
        const val DEFAULT_API_URL =
            "https://api.github.com/repos/andeok/kidsnote-backup/releases/latest"
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }

    override suspend fun fetchLatestRelease(): AppUpdateInfo? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "BebeSync-Android")
            .get()
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            if (response.code == 404) return@withContext null
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            val bodyString = response.body?.string() ?: return@withContext null
            parseReleaseJson(bodyString)
        }
    }

    private fun parseReleaseJson(json: String): AppUpdateInfo? {
        val root = Json.parseToJsonElement(json) as? JsonObject ?: return null

        // draft 또는 prerelease면 무시
        val draft = (root["draft"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() == true
        val prerelease = (root["prerelease"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() == true
        if (draft || prerelease) return null

        val tagName = (root["tag_name"] as? JsonPrimitive)?.content ?: return null
        val htmlUrl = (root["html_url"] as? JsonPrimitive)?.content ?: return null
        val body = (root["body"] as? JsonPrimitive)?.content ?: ""

        // assets 배열에서 .apk 파일 찾기
        val assets = root["assets"] as? JsonArray ?: return null
        var apkAsset: JsonObject? = null
        for (asset in assets) {
            val obj = asset as? JsonObject ?: continue
            val name = (obj["name"] as? JsonPrimitive)?.content ?: continue
            val downloadUrl = (obj["browser_download_url"] as? JsonPrimitive)?.content ?: continue
            if (name.lowercase().endsWith(".apk") && downloadUrl.startsWith("https://")) {
                apkAsset = obj
                break
            }
        }
        val selectedAsset = apkAsset ?: return null

        val apkFileName = (selectedAsset["name"] as? JsonPrimitive)?.content ?: return null
        val apkDownloadUrl = (selectedAsset["browser_download_url"] as? JsonPrimitive)?.content ?: return null
        val apkSizeBytes = (selectedAsset["size"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L

        return AppUpdateInfo(
            versionName = tagName.removePrefix("v").removePrefix("V"),
            tagName = tagName,
            releaseNotes = body,
            apkDownloadUrl = apkDownloadUrl,
            apkFileName = apkFileName,
            apkSizeBytes = apkSizeBytes,
            releasePageUrl = htmlUrl,
        )
    }

    override suspend fun downloadApk(
        url: String,
        destinationFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val fileName = destinationFile.name
        if (fileName.isBlank() ||
            fileName.contains('/') ||
            fileName.contains('\\') ||
            fileName.contains("..")
        ) {
            throw IOException("Invalid destination file name")
        }

        val noRedirectClient = okHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        var currentUrl = url
        var redirectCount = 0

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val parsedUrl = currentUrl.toHttpUrlOrNull()
                    ?: throw IOException("Invalid download URL")
                if (parsedUrl.username.isNotEmpty() || parsedUrl.password.isNotEmpty()) {
                    throw IOException("Untrusted download URL")
                }
                if (!allowCleartextForTests && !parsedUrl.isHttps) {
                    throw IOException("Cleartext download not allowed")
                }
                if (parsedUrl.host.lowercase() !in normalizedTrustedHosts) {
                    throw IOException("Untrusted redirect host")
                }

                val request = Request.Builder()
                    .url(parsedUrl)
                    .header("User-Agent", "BebeSync-Android")
                    .get()
                    .build()

                val call = noRedirectClient.newCall(request)
                val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
                try {
                    var nextRedirectUrl: String? = null
                    call.execute().use { response ->
                        currentCoroutineContext().ensureActive()
                        if (response.code in REDIRECT_CODES) {
                            val location = response.header("Location")
                                ?: throw IOException("Invalid redirect location")
                            val resolved = parsedUrl.resolve(location)
                                ?: throw IOException("Invalid redirect location")
                            if (redirectCount >= MAX_REDIRECTS) {
                                throw IOException("Too many redirects")
                            }
                            redirectCount++
                            nextRedirectUrl = resolved.toString()
                        } else {
                            if (!response.isSuccessful) {
                                throw IOException("HTTP ${response.code}")
                            }
                            val body = response.body ?: throw IOException("Empty response body")
                            val contentLength = body.contentLength()

                            destinationFile.parentFile?.mkdirs()
                            var bytesWritten = 0L
                            body.byteStream().use { input ->
                                destinationFile.outputStream().use { output ->
                                    val buffer = ByteArray(8192)
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val read = input.read(buffer)
                                        if (read == -1) break
                                        output.write(buffer, 0, read)
                                        bytesWritten += read
                                        onProgress(bytesWritten, contentLength)
                                    }
                                }
                            }

                            if (bytesWritten <= 0L ||
                                (contentLength > 0 && bytesWritten != contentLength)
                            ) {
                                destinationFile.delete()
                                throw IOException("Incomplete download: $bytesWritten / $contentLength")
                            }
                            return@withContext destinationFile
                        }
                    }
                    currentUrl = nextRedirectUrl ?: throw IOException("Invalid redirect location")
                } finally {
                    handle?.dispose()
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw IOException("Unexpected download termination")
        } catch (e: Exception) {
            destinationFile.delete()
            throw e
        }
    }
}
