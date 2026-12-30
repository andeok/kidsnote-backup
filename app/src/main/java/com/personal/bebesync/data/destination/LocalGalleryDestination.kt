package com.personal.bebesync.data.destination

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
import com.personal.bebesync.data.source.MediaItem
import com.personal.bebesync.data.source.MediaType
import com.personal.bebesync.domain.engine.FileNameFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class LocalGalleryDestination(
    private val context: Context,
    private val pathConfigProvider: suspend () -> BackupPathConfig = { BackupPathConfig() },
) : BackupDestination {

    override val destinationType: DestinationType = DestinationType.LOCAL_GALLERY
    override val isCloudDestination: Boolean = false

    override suspend fun isEnabled(): Boolean = true

    override suspend fun backup(payload: BackupPayload): BackupResult = withContext(Dispatchers.IO) {
        val item = payload.item
        val tempFile = payload.tempFile
        val config = pathConfigProvider()
        val displayName = FileNameFormatter.format(
            takenAtMillis = item.takenAtMillis,
            childName = item.childName,
            postTitle = item.postTitle,
            attachmentIndex = item.attachmentIndex,
            fallbackFileName = item.fileName,
            mimeType = item.mimeType,
        )
        val fileToUpload = prepareFileForUpload(item, tempFile)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                backupViaMediaStore(item, fileToUpload, config, displayName)
            } else {
                val relativePath = FileNameFormatter.buildRelativePath(config, item.takenAtMillis)
                backupViaFileSystem(item, fileToUpload, relativePath, displayName)
            }
        } finally {
            if (fileToUpload !== tempFile) {
                fileToUpload.delete()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun backupViaMediaStore(
        item: MediaItem,
        fileToUpload: File,
        config: BackupPathConfig,
        displayName: String,
    ): BackupResult {
        val relativePath = FileNameFormatter.resolveRelativePathForMedia(
            config = config,
            mediaType = item.mediaType,
            takenAtMillis = item.takenAtMillis,
            sdkInt = Build.VERSION.SDK_INT,
        )
        val contentResolver = context.contentResolver
        val collection = if (item.mediaType == MediaType.IMAGE) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val expectedBytes = fileToUpload.length()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, item.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.DATE_TAKEN, item.takenAtMillis)
            put(MediaStore.MediaColumns.DATE_MODIFIED, item.takenAtMillis / 1000)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        var uri: Uri? = null
        try {
            val insertedUri = contentResolver.insert(collection, values)
                ?: throw IOException("Failed to create MediaStore entry")
            uri = insertedUri
            val bytesWritten = contentResolver.openOutputStream(insertedUri)?.use { output ->
                FileInputStream(fileToUpload).use { input -> input.copyTo(output) }
            } ?: 0L
            if (bytesWritten <= 0L || bytesWritten != expectedBytes) {
                throw IOException("MediaStore copy size mismatch: expected $expectedBytes, got $bytesWritten")
            }

            contentResolver.update(
                insertedUri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
            return BackupResult(
                destinationType = destinationType,
                remoteOrLocalUri = insertedUri.toString(),
                verifiedBytes = bytesWritten,
                expectedBytes = expectedBytes,
            )
        } catch (e: Exception) {
            uri?.let { pendingUri ->
                try {
                    contentResolver.delete(pendingUri, null, null)
                } catch (cleanupError: Exception) {
                    // 원본 예외를 유지하기 위해 정리 실패는 무시한다.
                }
            }
            throw e
        }
    }

    private fun backupViaFileSystem(
        item: MediaItem,
        fileToUpload: File,
        relativePath: String,
        displayName: String,
    ): BackupResult {
        val storageRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM).parentFile
            ?: throw IOException("External storage is unavailable")
        val targetDir = File(storageRoot, relativePath)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Failed to create gallery directory")
        }

        val targetFile = createUniqueTargetFile(targetDir, displayName)
        val expectedBytes = fileToUpload.length()
        try {
            val bytesWritten = FileInputStream(fileToUpload).use { input ->
                FileOutputStream(targetFile).use { output -> input.copyTo(output) }
            }
            if (bytesWritten <= 0L || bytesWritten != expectedBytes) {
                throw IOException("File copy size mismatch: expected $expectedBytes, got $bytesWritten")
            }
            targetFile.setLastModified(item.takenAtMillis)
            MediaScannerConnection.scanFile(
                context,
                arrayOf(targetFile.absolutePath),
                arrayOf(item.mimeType),
                null,
            )
            return BackupResult(
                destinationType = destinationType,
                remoteOrLocalUri = targetFile.absolutePath,
                verifiedBytes = bytesWritten,
                expectedBytes = expectedBytes,
            )
        } catch (e: Exception) {
            targetFile.delete()
            throw e
        }
    }

    private fun prepareFileForUpload(item: MediaItem, tempFile: File): File {
        if (!isJpeg(item.mimeType, item.fileName)) return tempFile
        val copy = File(context.cacheDir, "gallery_exif_${UUID.randomUUID()}.jpg")
        try {
            FileInputStream(tempFile).use { input ->
                FileOutputStream(copy).use { output -> input.copyTo(output) }
            }
            applyExifDateIfNeeded(copy, item.takenAtMillis)
            return copy
        } catch (e: Exception) {
            copy.delete()
            throw IOException("Failed to prepare JPEG copy", e)
        }
    }

    private fun applyExifDateIfNeeded(file: File, takenAtMillis: Long) {
        try {
            val exif = ExifInterface(file.absolutePath)
            val needsUpdate = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL).isNullOrBlank() &&
                    exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED).isNullOrBlank() &&
                    exif.getAttribute(ExifInterface.TAG_DATETIME).isNullOrBlank()
            if (needsUpdate) {
                val dateString = formatExifDate(takenAtMillis)
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dateString)
                exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, dateString)
                exif.setAttribute(ExifInterface.TAG_DATETIME, dateString)
                exif.saveAttributes()
            }
        } catch (e: Exception) {
            // 유효하지 않은 JPEG는 복사본을 그대로 업로드한다.
        }
    }

    private fun createUniqueTargetFile(directory: File, fileName: String): File {
        val extensionIndex = fileName.lastIndexOf('.')
        val baseName = if (extensionIndex > 0) fileName.substring(0, extensionIndex) else fileName
        val extension = if (extensionIndex > 0) fileName.substring(extensionIndex) else ""
        var candidate = File(directory, fileName)
        var suffix = 1
        while (candidate.exists()) {
            candidate = File(directory, "$baseName ($suffix)$extension")
            suffix++
        }
        return candidate
    }

    private fun formatExifDate(millis: Long): String {
        return SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(millis))
    }

    private fun isJpeg(mimeType: String, fileName: String): Boolean {
        return mimeType.equals("image/jpeg", ignoreCase = true) ||
                fileName.endsWith(".jpg", ignoreCase = true) ||
                fileName.endsWith(".jpeg", ignoreCase = true)
    }
}
