package com.personal.bebesync

import android.app.Application
import android.content.Context
import com.personal.bebesync.data.destination.BackupDestination
import com.personal.bebesync.data.destination.LocalFileCleaner
import com.personal.bebesync.data.destination.LocalGalleryDestination
import com.personal.bebesync.data.local.AppDatabase
import com.personal.bebesync.data.local.RoomSyncItemStore
import com.personal.bebesync.data.local.RoomSyncRunStore
import com.personal.bebesync.data.security.CredentialStore
import com.personal.bebesync.data.security.EncryptedCredentialStore
import com.personal.bebesync.data.settings.UserSettingsRepository
import com.personal.bebesync.data.source.KidsNoteSource
import com.personal.bebesync.data.scheduler.AutoBackupScheduler
import com.personal.bebesync.data.scheduler.SyncNotificationManager
import com.personal.bebesync.data.source.MediaSource
import com.personal.bebesync.data.storage.AndroidStorageSpaceProvider
import com.personal.bebesync.data.update.AndroidApkInstaller
import com.personal.bebesync.data.update.GitHubUpdateRepository
import com.personal.bebesync.domain.engine.SyncOrchestrator
import com.personal.bebesync.domain.engine.SyncItemStore
import com.personal.bebesync.domain.engine.StorageSpaceProvider
import com.personal.bebesync.domain.engine.UpdateChecker
import java.io.File

class BebeSyncApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

class AppContainer(context: Context) {
    val database: AppDatabase = AppDatabase.build(context)
    val credentialStore: CredentialStore by lazy { EncryptedCredentialStore(context) }
    val settingsRepository: UserSettingsRepository by lazy {
        UserSettingsRepository.create(context)
    }
    val itemStore: SyncItemStore by lazy { RoomSyncItemStore(database) }
    val runStore: RoomSyncRunStore by lazy { RoomSyncRunStore(database) }
    val storageSpaceProvider: StorageSpaceProvider by lazy {
        AndroidStorageSpaceProvider(context)
    }
    val syncNotificationManager: SyncNotificationManager by lazy {
        SyncNotificationManager(context)
    }
    val autoBackupScheduler: AutoBackupScheduler by lazy {
        AutoBackupScheduler(context)
    }
    val localFileCleaner: LocalFileCleaner by lazy {
        LocalFileCleaner(context, itemStore)
    }

    val updateRepository: GitHubUpdateRepository by lazy {
        GitHubUpdateRepository()
    }
    val updateChecker: UpdateChecker by lazy {
        UpdateChecker(BuildConfig.VERSION_NAME, updateRepository)
    }
    val apkInstaller: AndroidApkInstaller by lazy {
        AndroidApkInstaller(context)
    }

    val mediaSource: MediaSource by lazy {
        KidsNoteSource.create(credentialStore)
    }

    val destinations: List<BackupDestination> by lazy {
        listOf(
            LocalGalleryDestination(context) {
                settingsRepository.currentSettings().toBackupPathConfig()
            },
        )
    }

    val syncOrchestrator: SyncOrchestrator by lazy {
        SyncOrchestrator(
            tempDir = File(context.cacheDir, "sync_tmp"),
            itemStore = itemStore,
            mediaSource = mediaSource,
            destinations = destinations,
            credentialStore = credentialStore,
            storageSpaceProvider = storageSpaceProvider,
            runStore = runStore,
        )
    }
}
