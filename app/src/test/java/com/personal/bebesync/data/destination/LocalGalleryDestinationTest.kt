package com.personal.bebesync.data.destination

import android.content.Context
import android.os.Environment
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.personal.bebesync.data.source.MediaItem
import com.personal.bebesync.data.source.MediaType
import com.personal.bebesync.domain.engine.FileNameFormatter
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LocalGalleryDestinationTest {
    private lateinit var context: Context
    private lateinit var tempDir: File
    private lateinit var storageRoot: File

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = File(context.cacheDir, "test_temp").apply {
            deleteRecursively()
            mkdirs()
        }
        storageRoot = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM).parentFile
            ?: error("External storage is unavailable")
        File(storageRoot, "DCIM/KidsBackup").deleteRecursively()
        File(storageRoot, "DCIM/Documents/Backup").deleteRecursively()
        File(storageRoot, "Documents/Backup").deleteRecursively()
    }

    @After
    fun tearDown() {
        File(storageRoot, "DCIM/KidsBackup").deleteRecursively()
        File(storageRoot, "DCIM/Documents/Backup").deleteRecursively()
        File(storageRoot, "Documents/Backup").deleteRecursively()
        tempDir.deleteRecursively()
    }

    @Test
    fun destinationType_shouldBeLocalGallery() {
        assertEquals(DestinationType.LOCAL_GALLERY, destination().destinationType)
    }

    @Test
    fun isCloudDestination_shouldBeFalse() {
        assertEquals(false, destination().isCloudDestination)
    }

    @Test
    fun isEnabled_shouldBeTrue() = runBlocking {
        assertTrue(destination().isEnabled())
    }

    @Test
    fun backup_shouldCreateMediaStoreEntry() = runBlocking {
        val tempFile = createJpeg("media_store.jpg")
        val result = destination().backup(payload(createItem(tempFile)))

        assertEquals(DestinationType.LOCAL_GALLERY, result.destinationType)
        assertTrue(result.remoteOrLocalUri.isNotEmpty())
        assertTrue(result.verifiedBytes > 0L)
        assertEquals(result.expectedBytes, result.verifiedBytes)
    }

    @Config(sdk = [28])
    @Test
    fun backup_api28_shouldUseFlatPathAndFormattedFileName() = runBlocking {
        val tempFile = createJpeg("flat.jpg")
        val item = createItem(
            tempFile,
            childName = "아기",
            postTitle = "첫 날",
            fileName = "original.jpg",
            attachmentIndex = 1,
        )
        val result = destination().backup(payload(item))
        val saved = File(result.remoteOrLocalUri)
        val expectedName = FileNameFormatter.format(
            item.takenAtMillis,
            item.childName,
            item.postTitle,
            item.attachmentIndex,
            item.fileName,
            item.mimeType,
        )

        assertTrue(saved.parentFile!!.path.endsWith("DCIM/KidsBackup"))
        assertEquals(expectedName, saved.name)
        assertTrue(saved.name.matches(Regex("\\d{8}_.+_01\\.jpg")))
    }

    @Config(sdk = [28])
    @Test
    fun backup_api28_shouldUseCustomPathAndOptionalYearMonth() = runBlocking {
        val tempFile = File(tempDir, "raw.bin").apply { writeBytes("content".toByteArray()) }
        val item = createItem(
            tempFile,
            childName = "아기",
            postTitle = ".custom",
            fileName = "raw.bin",
            mimeType = "application/octet-stream",
        )
        val config = BackupPathConfig(
            baseRelativePath = "Documents/Backup",
            useYearMonthSubfolders = true,
        )
        val result = destination(config).backup(payload(item))
        val saved = File(result.remoteOrLocalUri)
        val expectedDirectory = FileNameFormatter.buildRelativePath(config, item.takenAtMillis)

        assertTrue(saved.parentFile!!.path.endsWith(expectedDirectory))
        assertTrue(saved.parentFile!!.path.contains("Documents/Backup/"))
    }

    @Config(sdk = [28])
    @Test
    fun backup_api28_shouldWriteExifToCopyAndPreserveOriginal() = runBlocking {
        val tempFile = createJpeg("exif.jpg")
        val originalBytes = tempFile.readBytes()
        val item = createItem(tempFile, childName = "api28", fileName = "exif.jpg")
        val result = destination().backup(payload(item))
        val savedFile = File(result.remoteOrLocalUri)

        assertTrue(savedFile.exists())
        assertArrayEquals(originalBytes, tempFile.readBytes())
        assertNull(ExifInterface(tempFile.absolutePath).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        val savedExif = ExifInterface(savedFile.absolutePath)
        val expectedDate = formatExifDate(item.takenAtMillis)
        assertEquals(expectedDate, savedExif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertEquals(expectedDate, savedExif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED))
        assertEquals(expectedDate, savedExif.getAttribute(ExifInterface.TAG_DATETIME))
        assertEquals(savedFile.length(), result.verifiedBytes)
        assertEquals(result.expectedBytes, result.verifiedBytes)
    }

    @Config(sdk = [28])
    @Test
    fun backup_api28_shouldNotOverwriteSameFileName() = runBlocking {
        val tempFile = File(tempDir, "same.bin").apply { writeBytes("content".toByteArray()) }
        val item = createItem(
            tempFile,
            childName = "unique",
            fileName = "same.bin",
            mimeType = "application/octet-stream",
        )
        val first = destination().backup(payload(item))
        val second = destination().backup(payload(item))

        assertNotEquals(first.remoteOrLocalUri, second.remoteOrLocalUri)
        assertTrue(File(first.remoteOrLocalUri).exists())
        assertTrue(File(second.remoteOrLocalUri).name.contains("(1)"))
    }

    @Test
    fun mediaStorePath_shouldKeepPicturesForImageAndUseDcimForApi29Video() {
        val config = BackupPathConfig(baseRelativePath = "Pictures/MyKids")
        val item = createItem(File(tempDir, "path.bin"), mimeType = "application/octet-stream")

        assertEquals(
            "Pictures/MyKids",
            FileNameFormatter.resolveRelativePathForMedia(
                config = config,
                mediaType = MediaType.IMAGE,
                takenAtMillis = item.takenAtMillis,
                sdkInt = 29,
            ),
        )
        assertEquals(
            "DCIM/MyKids",
            FileNameFormatter.resolveRelativePathForMedia(
                config = config,
                mediaType = MediaType.VIDEO,
                takenAtMillis = item.takenAtMillis,
                sdkInt = 29,
            ),
        )
    }

    @Test
    fun mediaStorePath_shouldNormalizeNonGalleryRootsUnderDcim() {
        assertEquals(
            "DCIM/Documents/Backup",
            FileNameFormatter.resolveRelativePathForMedia(
                config = BackupPathConfig(baseRelativePath = "Documents/Backup"),
                mediaType = MediaType.IMAGE,
                takenAtMillis = TEST_TAKEN_AT,
                sdkInt = 29,
            ),
        )
        assertEquals(
            "DCIM/KidsBackup",
            FileNameFormatter.resolveRelativePathForMedia(
                config = BackupPathConfig(baseRelativePath = "KidsBackup"),
                mediaType = MediaType.IMAGE,
                takenAtMillis = TEST_TAKEN_AT,
                sdkInt = 29,
            ),
        )
    }

    private fun destination(config: BackupPathConfig = BackupPathConfig()) =
        LocalGalleryDestination(context) { config }

    private fun payload(
        item: MediaItem,
        file: File = File(tempDir, item.mediaId.removePrefix("test_")),
    ) = BackupPayload(
        item = item,
        tempFile = file,
        sha256 = "abc123",
        fileSize = file.length(),
    )

    private fun createJpeg(name: String): File = File(tempDir, name).apply {
        writeBytes(Base64.getDecoder().decode(MINIMAL_JPEG_BASE64))
    }

    private fun createItem(
        file: File,
        childName: String = "아기",
        postTitle: String = "제목",
        fileName: String = file.name,
        mimeType: String = "image/jpeg",
        attachmentIndex: Int = 1,
    ) = MediaItem(
        mediaId = "test_${file.name}",
        sourceType = "kidsnote",
        childName = childName,
        fileName = fileName,
        mediaType = MediaType.IMAGE,
        mimeType = mimeType,
        downloadUrl = "https://example.com/${file.name}",
        expectedFileSize = file.length(),
        takenAtMillis = TEST_TAKEN_AT,
        postTitle = postTitle,
        attachmentIndex = attachmentIndex,
    )

    private fun formatExifDate(millis: Long): String {
        return SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(millis))
    }

    companion object {
        private const val TEST_TAKEN_AT = 1705312200000L
        private const val MINIMAL_JPEG_BASE64 =
            "/9j/4AAQSkZJRgABAgAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAABAAEDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD5/ooooA//2Q=="
    }
}
