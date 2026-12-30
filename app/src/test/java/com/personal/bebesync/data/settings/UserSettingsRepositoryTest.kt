package com.personal.bebesync.data.settings

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.personal.bebesync.data.source.ChildProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class UserSettingsRepositoryTest {
    @Test
    fun settings_shouldKeepDefaultsAndRoundTrip() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val file = File(context.filesDir, "settings-test-${System.nanoTime()}.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO)
        ) { file }
        val repository = UserSettingsRepository(dataStore)

        val initial = repository.currentSettings()
        assertEquals("DCIM/KidsBackup", initial.saveBasePath)
        assertFalse(initial.useYearMonthSubfolders)
        assertTrue(initial.includeReports)
        assertTrue(initial.includeAlbums)
        assertTrue(initial.includeNotices)
        assertTrue(initial.includeVideos)

        repository.updateSettings { settings ->
            settings.copy(
                saveBasePath = "Documents/Backup",
                useYearMonthSubfolders = true,
                cachedChildren = listOf(ChildProfile(1L, "아기")),
                selectedChildIds = setOf(1L),
                lastAutoSyncSuccessAtMillis = 123L,
            )
        }

        val saved = repository.currentSettings()
        assertEquals("DCIM/Documents/Backup", saved.saveBasePath)
        assertTrue(saved.useYearMonthSubfolders)
        assertEquals(setOf(1L), saved.selectedChildIds)
        assertEquals(1L, saved.cachedChildren.single().id)
        assertEquals(123L, saved.lastAutoSyncSuccessAtMillis)
        assertEquals("DCIM/Documents/Backup", saved.toBackupPathConfig().baseRelativePath)
        assertTrue(saved.toBackupPathConfig().useYearMonthSubfolders)

        val normalized = repository.updateSaveBasePath("KidsBackup")
        assertEquals("DCIM/KidsBackup", normalized)
        assertEquals("DCIM/KidsBackup", repository.currentSettings().saveBasePath)
    }
}
