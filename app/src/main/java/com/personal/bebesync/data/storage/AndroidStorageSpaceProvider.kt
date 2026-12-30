package com.personal.bebesync.data.storage

import android.content.Context
import android.os.StatFs
import com.personal.bebesync.domain.engine.StorageSpaceProvider

class AndroidStorageSpaceProvider(
    private val context: Context,
) : StorageSpaceProvider {
    override fun getAvailableBytes(): Long {
        return try {
            val directory = context.filesDir ?: context.getExternalFilesDir(null)
            if (directory == null) return 0L
            val stat = StatFs(directory.absolutePath)
            stat.availableBlocksLong * stat.blockSizeLong
        } catch (e: RuntimeException) {
            0L
        }
    }
}
