package com.personal.bebesync.data.security

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.personal.bebesync.data.source.SourceCredentials

interface CredentialStore {
    fun saveCredentials(credentials: SourceCredentials)
    fun getCredentials(): SourceCredentials?
    fun clearCredentials()

    fun saveCookies(cookiesJson: String)
    fun getCookies(): String?
    fun clearCookies()
}

class EncryptedCredentialStore(context: Context) : CredentialStore {
    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val sharedPreferences = EncryptedSharedPreferences.create(
        context,
        "bebesync_secure_prefs",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    override fun saveCredentials(credentials: SourceCredentials) {
        sharedPreferences.edit()
            .putString(KEY_USERNAME, credentials.username)
            .putString(KEY_PASSWORD, credentials.password)
            .apply()
    }

    override fun getCredentials(): SourceCredentials? {
        val username = sharedPreferences.getString(KEY_USERNAME, null) ?: return null
        val password = sharedPreferences.getString(KEY_PASSWORD, null) ?: return null
        return SourceCredentials(username, password)
    }

    override fun clearCredentials() {
        sharedPreferences.edit()
            .remove(KEY_USERNAME)
            .remove(KEY_PASSWORD)
            .apply()
    }

    override fun saveCookies(cookiesJson: String) {
        sharedPreferences.edit()
            .putString(KEY_COOKIES, cookiesJson)
            .apply()
    }

    override fun getCookies(): String? {
        return sharedPreferences.getString(KEY_COOKIES, null)
    }

    override fun clearCookies() {
        sharedPreferences.edit()
            .remove(KEY_COOKIES)
            .apply()
    }

    companion object {
        private const val KEY_USERNAME = "key_username"
        private const val KEY_PASSWORD = "key_password"
        private const val KEY_COOKIES = "key_cookies"
    }
}

class InMemoryCredentialStore : CredentialStore {
    private var credentials: SourceCredentials? = null
    private var cookies: String? = null

    override fun saveCredentials(credentials: SourceCredentials) {
        this.credentials = credentials
    }

    override fun getCredentials(): SourceCredentials? = credentials

    override fun clearCredentials() {
        credentials = null
    }

    override fun saveCookies(cookiesJson: String) {
        cookies = cookiesJson
    }

    override fun getCookies(): String? = cookies

    override fun clearCookies() {
        cookies = null
    }
}
