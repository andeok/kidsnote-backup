package com.personal.bebesync.domain.engine

import com.personal.bebesync.data.destination.BackupPathConfig
import com.personal.bebesync.data.source.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class FileNameFormatterTest {
    private val zone = ZoneId.of("UTC")
    private val takenAt = Instant.parse("2024-01-15T10:30:00Z").toEpochMilli()

    @Test
    fun format_shouldCreateDateChildTitleAndIndex() {
        val result = FileNameFormatter.format(
            takenAtMillis = takenAt,
            childName = "아기",
            postTitle = "첫 날",
            attachmentIndex = 1,
            fallbackFileName = "photo",
            mimeType = "image/jpeg",
            zoneId = zone,
        )
        assertEquals("20240115_아기_첫 날_01.jpg", result)
    }

    @Test
    fun format_shouldUseVideoExtensionAndAttachmentIndex() {
        val result = FileNameFormatter.format(
            takenAtMillis = takenAt,
            childName = "아기",
            postTitle = "영상",
            attachmentIndex = 2,
            fallbackFileName = "movie",
            mimeType = "video/mp4",
            zoneId = zone,
        )
        assertEquals("20240115_아기_영상_02.mp4", result)
    }

    @Test
    fun format_shouldSanitizeAndFallbackTitle() {
        val result = FileNameFormatter.format(
            takenAtMillis = takenAt,
            childName = "../아기/1",
            postTitle = "..제목:/?*\"<>|",
            attachmentIndex = 1,
            fallbackFileName = "photo.jpg",
            mimeType = "image/jpeg",
            zoneId = zone,
        )
        assertFalse(result.contains("/"))
        assertFalse(result.contains("\\"))
        assertFalse(result.contains(".."))
        assertFalse(result.contains(":"))
        assertFalse(result.contains("?"))

        val blankTitle = FileNameFormatter.format(
            takenAtMillis = takenAt,
            childName = "아기",
            postTitle = "",
            attachmentIndex = 1,
            fallbackFileName = "photo.jpg",
            mimeType = "image/jpeg",
            zoneId = zone,
        )
        assertTrue(blankTitle.contains("_무제_01.jpg"))
    }

    @Test
    fun format_shouldTrimLongTitle() {
        val result = FileNameFormatter.format(
            takenAtMillis = takenAt,
            childName = "아기",
            postTitle = "가".repeat(60),
            attachmentIndex = 1,
            fallbackFileName = "photo.jpg",
            mimeType = "image/jpeg",
            zoneId = zone,
        )
        assertTrue(result.contains("가".repeat(40)))
        assertFalse(result.contains("가".repeat(41)))
    }

    @Test
    fun sanitizeRelativeBasePath_shouldReturnSafeRelativePath() {
        assertEquals("DCIM/KidsBackup", FileNameFormatter.sanitizeRelativeBasePath(""))
        assertEquals("DCIM/KidsBackup", FileNameFormatter.sanitizeRelativeBasePath(".."))
        assertEquals("DCIM/KidsBackup", FileNameFormatter.sanitizeRelativeBasePath("/"))
        assertEquals(
            "DCIM/Documents/KidsBackup",
            FileNameFormatter.sanitizeRelativeBasePath("/Documents/../KidsBackup/"),
        )
        assertEquals("DCIM/Documents/Backup", FileNameFormatter.sanitizeRelativeBasePath("Documents/Backup"))
        assertEquals("DCIM/KidsBackup", FileNameFormatter.sanitizeRelativeBasePath("KidsBackup"))
        assertEquals("DCIM/KidsBackup", FileNameFormatter.sanitizeRelativeBasePath("dcim"))
        assertEquals("Pictures/KidsBackup", FileNameFormatter.sanitizeRelativeBasePath("pictures"))
    }

    @Test
    fun resolveRelativePathForMedia_shouldBranchPicturesForApi29VideoOnly() {
        val config = BackupPathConfig(baseRelativePath = "Pictures/MyKids")

        assertEquals(
            "Pictures/MyKids",
            FileNameFormatter.resolveRelativePathForMedia(
                config, MediaType.IMAGE, takenAt, sdkInt = 29, zoneId = zone,
            ),
        )
        assertEquals(
            "DCIM/MyKids",
            FileNameFormatter.resolveRelativePathForMedia(
                config, MediaType.VIDEO, takenAt, sdkInt = 29, zoneId = zone,
            ),
        )
        assertEquals(
            "Pictures/MyKids/2024-01",
            FileNameFormatter.resolveRelativePathForMedia(
                config.copy(useYearMonthSubfolders = true),
                MediaType.IMAGE,
                takenAt,
                sdkInt = 29,
                zoneId = zone,
            ),
        )
    }

    @Test
    fun buildRelativePath_shouldDefaultToFlatAndSupportYearMonth() {
        val flat = FileNameFormatter.buildRelativePath(
            BackupPathConfig(),
            takenAt,
            zone,
        )
        assertEquals("DCIM/KidsBackup", flat)

        val customFlat = FileNameFormatter.buildRelativePath(
            BackupPathConfig(baseRelativePath = "Documents/Backup"),
            takenAt,
            zone,
        )
        assertEquals("DCIM/Documents/Backup", customFlat)

        val yearMonth = FileNameFormatter.buildRelativePath(
            BackupPathConfig(
                baseRelativePath = "Documents/Backup",
                useYearMonthSubfolders = true,
            ),
            takenAt,
            zone,
        )
        assertEquals("DCIM/Documents/Backup/2024-01", yearMonth)
    }
}
