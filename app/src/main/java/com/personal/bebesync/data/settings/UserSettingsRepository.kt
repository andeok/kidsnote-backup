package com.personal.bebesync.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.personal.bebesync.data.source.ChildProfile
import com.personal.bebesync.domain.engine.FileNameFormatter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.userSettingsDataStore by preferencesDataStore(name = "bebesync_user_settings")

@Serializable
private data class CachedChildrenPayload(
    val children: List<ChildProfile>,
)

class UserSettingsRepository(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.userSettingsDataStore)

    private val json = Json { ignoreUnknownKeys = true }

    val settings: Flow<UserSettings> = dataStore.data.map { preferences ->
        preferences.toUserSettings()
    }

    suspend fun currentSettings(): UserSettings = settings.first()

    suspend fun updateSaveBasePath(path: String): String {
        val normalized = FileNameFormatter.sanitizeRelativeBasePath(path)
        updateSettings { it.copy(saveBasePath = normalized) }
        return normalized
    }

    suspend fun updateLastAutoSyncSuccessAt(completedAtMillis: Long) {
        updateSettings { it.copy(lastAutoSyncSuccessAtMillis = completedAtMillis) }
    }

    suspend fun updateSettings(transform: (UserSettings) -> UserSettings) {
        dataStore.edit { preferences ->
            val updated = transform(preferences.toUserSettings())
            preferences[Keys.START_DATE] = updated.startDateMillis
            preferences[Keys.SELECTED_CHILD_IDS] = updated.selectedChildIds
                .map { it.toString() }
                .toSet()
            preferences[Keys.CACHED_CHILDREN] = json.encodeToString(
                CachedChildrenPayload(updated.cachedChildren)
            )
            preferences[Keys.SAVE_BASE_PATH] = FileNameFormatter.sanitizeRelativeBasePath(updated.saveBasePath)
            preferences[Keys.USE_YEAR_MONTH] = updated.useYearMonthSubfolders
            preferences[Keys.INCLUDE_REPORTS] = updated.includeReports
            preferences[Keys.INCLUDE_ALBUMS] = updated.includeAlbums
            preferences[Keys.INCLUDE_NOTICES] = updated.includeNotices
            preferences[Keys.INCLUDE_VIDEOS] = updated.includeVideos
            preferences[Keys.MIN_FREE_SPACE_MB] = updated.minFreeSpaceMb
            preferences[Keys.AUTO_CLEANUP_ENABLED] = updated.autoCleanupEnabled
            preferences[Keys.AUTO_CLEANUP_DAYS] = updated.autoCleanupDays
            preferences[Keys.AUTO_BACKUP_ENABLED] = updated.autoBackupEnabled
            preferences[Keys.AUTO_BACKUP_DAYS] = updated.autoBackupDays
                .map { it.toString() }
                .toSet()
            preferences[Keys.AUTO_BACKUP_HOUR] = updated.autoBackupHour
            preferences[Keys.AUTO_BACKUP_MINUTE] = updated.autoBackupMinute
            preferences[Keys.REQUIRE_WIFI] = updated.requireWifi
            preferences[Keys.REQUIRE_CHARGING] = updated.requireCharging
            val lastAutoSync = updated.lastAutoSyncSuccessAtMillis
            if (lastAutoSync != null) {
                preferences[Keys.LAST_AUTO_SYNC_SUCCESS] = lastAutoSync
            } else {
                preferences.remove(Keys.LAST_AUTO_SYNC_SUCCESS)
            }
        }
    }

    private fun Preferences.toUserSettings(): UserSettings {
        val defaults = UserSettings()
        val cachedChildren = get(Keys.CACHED_CHILDREN)?.let { raw ->
            runCatching { json.decodeFromString<CachedChildrenPayload>(raw).children }
                .getOrDefault(defaults.cachedChildren)
        } ?: defaults.cachedChildren

        return UserSettings(
            startDateMillis = get(Keys.START_DATE) ?: defaults.startDateMillis,
            selectedChildIds = get(Keys.SELECTED_CHILD_IDS)
                ?.mapNotNull { it.toLongOrNull() }
                ?.toSet()
                ?: defaults.selectedChildIds,
            cachedChildren = cachedChildren,
            saveBasePath = get(Keys.SAVE_BASE_PATH) ?: defaults.saveBasePath,
            useYearMonthSubfolders = get(Keys.USE_YEAR_MONTH) ?: defaults.useYearMonthSubfolders,
            includeReports = get(Keys.INCLUDE_REPORTS) ?: defaults.includeReports,
            includeAlbums = get(Keys.INCLUDE_ALBUMS) ?: defaults.includeAlbums,
            includeNotices = get(Keys.INCLUDE_NOTICES) ?: defaults.includeNotices,
            includeVideos = get(Keys.INCLUDE_VIDEOS) ?: defaults.includeVideos,
            minFreeSpaceMb = get(Keys.MIN_FREE_SPACE_MB) ?: defaults.minFreeSpaceMb,
            autoCleanupEnabled = get(Keys.AUTO_CLEANUP_ENABLED) ?: defaults.autoCleanupEnabled,
            autoCleanupDays = get(Keys.AUTO_CLEANUP_DAYS) ?: defaults.autoCleanupDays,
            autoBackupEnabled = get(Keys.AUTO_BACKUP_ENABLED) ?: defaults.autoBackupEnabled,
            autoBackupDays = get(Keys.AUTO_BACKUP_DAYS)
                ?.mapNotNull { it.toIntOrNull() }
                ?.toSet()
                ?: defaults.autoBackupDays,
            autoBackupHour = get(Keys.AUTO_BACKUP_HOUR) ?: defaults.autoBackupHour,
            autoBackupMinute = get(Keys.AUTO_BACKUP_MINUTE) ?: defaults.autoBackupMinute,
            requireWifi = get(Keys.REQUIRE_WIFI) ?: defaults.requireWifi,
            requireCharging = get(Keys.REQUIRE_CHARGING) ?: defaults.requireCharging,
            lastAutoSyncSuccessAtMillis = get(Keys.LAST_AUTO_SYNC_SUCCESS),
        )
    }

    private object Keys {
        val START_DATE = longPreferencesKey("start_date_millis")
        val SELECTED_CHILD_IDS = stringSetPreferencesKey("selected_child_ids")
        val CACHED_CHILDREN = stringPreferencesKey("cached_children_json")
        val SAVE_BASE_PATH = stringPreferencesKey("save_base_path")
        val USE_YEAR_MONTH = booleanPreferencesKey("use_year_month_subfolders")
        val INCLUDE_REPORTS = booleanPreferencesKey("include_reports")
        val INCLUDE_ALBUMS = booleanPreferencesKey("include_albums")
        val INCLUDE_NOTICES = booleanPreferencesKey("include_notices")
        val INCLUDE_VIDEOS = booleanPreferencesKey("include_videos")
        val MIN_FREE_SPACE_MB = intPreferencesKey("min_free_space_mb")
        val AUTO_CLEANUP_ENABLED = booleanPreferencesKey("auto_cleanup_enabled")
        val AUTO_CLEANUP_DAYS = intPreferencesKey("auto_cleanup_days")
        val AUTO_BACKUP_ENABLED = booleanPreferencesKey("auto_backup_enabled")
        val AUTO_BACKUP_DAYS = stringSetPreferencesKey("auto_backup_days")
        val AUTO_BACKUP_HOUR = intPreferencesKey("auto_backup_hour")
        val AUTO_BACKUP_MINUTE = intPreferencesKey("auto_backup_minute")
        val REQUIRE_WIFI = booleanPreferencesKey("require_wifi")
        val REQUIRE_CHARGING = booleanPreferencesKey("require_charging")
        val LAST_AUTO_SYNC_SUCCESS = longPreferencesKey("last_auto_sync_success_at_millis")
    }

    companion object {
        fun create(context: Context): UserSettingsRepository = UserSettingsRepository(context)
    }
}
