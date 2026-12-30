package com.personal.bebesync.data.destination

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.personal.bebesync.data.local.AppDatabase
import com.personal.bebesync.data.local.RoomSyncItemStore
import com.personal.bebesync.domain.engine.StorageCleanupGuard
import com.personal.bebesync.domain.engine.SyncItemStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Deletes only local media that has passed the v1 retention guard. */
class LocalFileCleaner(
    private val context: Context,
    private val itemStore: SyncItemStore,
) {
    constructor(context: Context, database: AppDatabase) : this(context, RoomSyncItemStore(database))

    suspend fun cleanupExpiredFiles(
        autoCleanupEnabled: Boolean,
        retentionDays: Int,
        nowMillis: Long = System.currentTimeMillis(),
    ): Int {
        if (!autoCleanupEnabled || retentionDays <= 0) return 0
        val retentionMillis = retentionDays.toLong() * MILLIS_PER_DAY
        return withContext(Dispatchers.IO) {
            val candidates = itemStore.findLocalCleanupCandidates(nowMillis - retentionMillis)
            var cleanedCount = 0
            for (item in candidates) {
                if (!StorageCleanupGuard.canCleanupLocalV1(
                        item = item,
                        autoCleanupEnabled = true,
                        retentionDays = retentionDays,
                        nowMillis = nowMillis,
                    )
                ) {
                    continue
                }
                val uri = item.localUri ?: continue
                if (!deleteLocalUri(uri)) continue
                itemStore.markLocalDeleted(item.mediaId, nowMillis, nowMillis)
                cleanedCount++
            }
            cleanedCount
        }
    }

    private fun deleteLocalUri(uri: String): Boolean {
        if (uri.startsWith("content://", ignoreCase = true)) return deleteContentUri(uri)
        return deleteFileUri(uri)
    }

    private fun deleteContentUri(uri: String): Boolean {
        return try {
            // A zero result is also safe: the user may already have removed the media.
            context.contentResolver.delete(Uri.parse(uri), null, null)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun deleteFileUri(uri: String): Boolean {
        return try {
            val filePath = if (uri.startsWith("file://", ignoreCase = true)) {
                Uri.parse(uri).path ?: return false
            } else {
                uri
            }
            val file = File(filePath).canonicalFile
            val allowedRoots = listOfNotNull(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            ).map { it.canonicalFile }
            val isInPublicGallery = allowedRoots.any { root ->
                file.path.startsWith(root.path + File.separator)
            }
            if (!isInPublicGallery) return false
            if (!file.exists()) return true
            val deleted = file.delete()
            deleted || !file.exists()
        } catch (_: Exception) {
            false
        }
    }

    private companion object {
        const val MILLIS_PER_DAY = 86_400_000L
    }
}
