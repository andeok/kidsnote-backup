package com.personal.bebesync.data.security

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

@Serializable
data class PersistedCookie(
    @SerialName("name") val name: String,
    @SerialName("value") val value: String,
    @SerialName("domain") val domain: String,
    @SerialName("path") val path: String,
    @SerialName("expiresAtMillis") val expiresAtMillis: Long?,
    @SerialName("secure") val secure: Boolean,
    @SerialName("hostOnly") val hostOnly: Boolean,
    @SerialName("permanent") val permanent: Boolean,
) {
    override fun toString(): String =
        "PersistedCookie(name=$name, value=***, domain=$domain, path=$path, expiresAtMillis=$expiresAtMillis, secure=$secure, hostOnly=$hostOnly, permanent=$permanent)"
}

class PersistentCookieJar(
    private val credentialStore: CredentialStore,
) : CookieJar {

    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return

        val existingCookies = loadCookies().toMutableList()
        val now = System.currentTimeMillis()

        for (cookie in cookies) {
            // 만료된 쿠키는 제거
            if (cookie.expiresAt <= now) {
                existingCookies.removeAll { it.name == cookie.name && it.domain == cookie.domain }
                continue
            }

            // 기존 쿠키 제거 후 새 쿠키 추가 (같은 name+domain+path)
            existingCookies.removeAll {
                it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path
            }

            existingCookies.add(
                PersistedCookie(
                    name = cookie.name,
                    value = cookie.value,
                    domain = cookie.domain,
                    path = cookie.path,
                    expiresAtMillis = if (cookie.persistent) cookie.expiresAt else null,
                    secure = cookie.secure,
                    hostOnly = cookie.hostOnly,
                    permanent = cookie.persistent,
                )
            )
        }

        // 만료된 쿠키 필터링
        val validCookies = existingCookies.filter { it.expiresAtMillis == null || it.expiresAtMillis > now }
        val jsonString = json.encodeToString(validCookies)
        credentialStore.saveCookies(jsonString)
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val cookies = loadCookies()
        val now = System.currentTimeMillis()
        val host = url.host
        val requestPath = url.encodedPath
        val isSecure = url.isHttps

        return cookies.filter { cookie ->
            // 만료 확인
            if (cookie.expiresAtMillis != null && cookie.expiresAtMillis <= now) return@filter false

            // 도메인 매칭
            val domainMatch = if (cookie.hostOnly) {
                host == cookie.domain
            } else {
                host == cookie.domain || host.endsWith(".${cookie.domain}")
            }
            if (!domainMatch) return@filter false

            // 경로 매칭: /foo는 /foo 및 /foo/...만 일치해야 한다.
            val cookiePath = cookie.path
            val pathMatch = requestPath == cookiePath ||
                    (requestPath.startsWith(cookiePath) &&
                            (cookiePath.endsWith("/") || requestPath.getOrNull(cookiePath.length) == '/'))
            if (!pathMatch) return@filter false

            // Secure 플래그 확인
            if (cookie.secure && !isSecure) return@filter false

            true
        }.map { cookie ->
            val builder = Cookie.Builder()
                .name(cookie.name)
                .value(cookie.value)
                .path(cookie.path)
            if (cookie.hostOnly) {
                builder.hostOnlyDomain(cookie.domain)
            } else {
                builder.domain(cookie.domain)
            }
            if (cookie.expiresAtMillis != null) {
                builder.expiresAt(cookie.expiresAtMillis)
            }
            if (cookie.secure) {
                builder.secure()
            }
            builder.build()
        }
    }

    @Synchronized
    fun clear() {
        credentialStore.clearCookies()
    }

    private fun loadCookies(): List<PersistedCookie> {
        val jsonString = credentialStore.getCookies() ?: return emptyList()
        return try {
            json.decodeFromString(jsonString)
        } catch (e: Exception) {
            emptyList()
        }
    }
}
