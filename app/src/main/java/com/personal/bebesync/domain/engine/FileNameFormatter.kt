package com.personal.bebesync.domain.engine

import com.personal.bebesync.data.destination.BackupPathConfig
import com.personal.bebesync.data.source.MediaType
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object FileNameFormatter {
    private const val DEFAULT_BASE_PATH = "DCIM/KidsBackup"
    private const val MAX_COMPONENT_LENGTH = 40
    private val dateFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")
    private val yearMonthFormatter = DateTimeFormatter.ofPattern("yyyy-MM")

    fun format(
        takenAtMillis: Long,
        childName: String,
        postTitle: String,
        attachmentIndex: Int,
        fallbackFileName: String,
        mimeType: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        val date = dateFormatter.withZone(zoneId).format(Instant.ofEpochMilli(takenAtMillis))
        val child = sanitizeComponent(childName, "자녀", MAX_COMPONENT_LENGTH)
        val title = sanitizeComponent(postTitle, "무제", MAX_COMPONENT_LENGTH)
        val index = attachmentIndex.coerceAtLeast(1).toString().padStart(2, '0')
        val extension = extensionFor(mimeType, fallbackFileName)
        return "${date}_${child}_${title}_${index}.$extension"
    }

    fun sanitizeRelativeBasePath(raw: String): String {
        val segments = raw.replace('\\', '/')
            .split('/')
            .map { segment ->
                segment.trim()
                    .trim('.')
                    .trim()
                    .replace(Regex("[\\p{Cntrl}:*?\"<>|]"), "_")
                    .replace("..", "_")
                    .trim()
                    .trim('.')
                    .trim()
            }
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .toMutableList()
        if (segments.isEmpty()) return DEFAULT_BASE_PATH

        val root = segments.first()
        when {
            root.equals("DCIM", ignoreCase = true) -> {
                segments[0] = "DCIM"
                if (segments.size == 1) segments += "KidsBackup"
            }
            root.equals("Pictures", ignoreCase = true) -> {
                segments[0] = "Pictures"
                if (segments.size == 1) segments += "KidsBackup"
            }
            else -> segments.add(0, "DCIM")
        }
        return segments.joinToString("/")
    }

    fun resolveRelativePathForMedia(
        config: BackupPathConfig,
        mediaType: MediaType,
        takenAtMillis: Long,
        sdkInt: Int,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        val relativePath = buildRelativePath(config, takenAtMillis, zoneId)
        if (sdkInt == 29 && mediaType == MediaType.VIDEO && relativePath.startsWith("Pictures/")) {
            return "DCIM/" + relativePath.removePrefix("Pictures/")
        }
        return relativePath
    }

    fun buildRelativePath(
        config: BackupPathConfig,
        takenAtMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        val base = sanitizeRelativeBasePath(config.baseRelativePath)
        if (!config.useYearMonthSubfolders) return base
        val yearMonth = yearMonthFormatter.withZone(zoneId).format(Instant.ofEpochMilli(takenAtMillis))
        return "$base/$yearMonth"
    }

    private fun sanitizeComponent(raw: String, fallback: String, maxLength: Int): String {
        if (raw.isBlank()) return fallback
        val sanitized = raw
            .replace(Regex("[/\\\\]"), "_")
            .replace(Regex("[\\p{Cntrl}:*?\"<>|]"), "_")
            .trim()
            .trim('.')
            .trim()
            .replace("..", "_")
            .trim()
            .trim('.')
            .trim()
        if (sanitized.isBlank() || sanitized == "." || sanitized == "..") return fallback
        return takeSafe(sanitized, maxLength).trim('.').ifBlank { fallback }
    }

    private fun takeSafe(value: String, maxLength: Int): String {
        if (value.length <= maxLength) return value
        var end = maxLength
        if (end > 0 && end < value.length &&
            value[end - 1].isHighSurrogate() && value[end].isLowSurrogate()
        ) {
            end--
        }
        return value.substring(0, end)
    }

    private fun extensionFor(mimeType: String, fallbackFileName: String): String {
        val fromName = fallbackFileName.substringAfterLast('.', "")
            .takeIf { it.length in 1..10 && it.all { char -> char.isLetterOrDigit() } }
            ?.lowercase(Locale.ROOT)
        if (fromName != null) return fromName

        val mime = mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return when (mime) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/heic" -> "heic"
            "video/mp4" -> "mp4"
            "video/quicktime" -> "mov"
            "video/3gpp" -> "3gp"
            else -> mime.substringAfter('/', "bin")
                .replace(Regex("[^a-z0-9]"), "")
                .ifBlank { "bin" }
        }
    }
}
