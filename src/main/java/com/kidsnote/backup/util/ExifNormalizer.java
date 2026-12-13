package com.kidsnote.backup.util;

import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import org.apache.commons.imaging.Imaging;
import org.apache.commons.imaging.common.ImageMetadata;
import org.apache.commons.imaging.formats.jpeg.JpegImageMetadata;
import org.apache.commons.imaging.formats.jpeg.exif.ExifRewriter;
import org.apache.commons.imaging.formats.tiff.constants.ExifTagConstants;
import org.apache.commons.imaging.formats.tiff.constants.TiffDirectoryType;
import org.apache.commons.imaging.formats.tiff.taginfos.TagInfoAscii;
import org.apache.commons.imaging.formats.tiff.write.TiffOutputDirectory;
import org.apache.commons.imaging.formats.tiff.write.TiffOutputSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.kidsnote.backup.config.BackupProperties;

/**
 * EXIF {@code DateTimeOriginal} correction (SPEC.md 5.1): the photos arrive
 * from the kidsnote CDN without a trustworthy capture time, so the report
 * creation time (KST) is written into the JPEG EXIF.
 *
 * <p>Apache Commons Imaging {@code 1.0.0-alpha6} is used. The rewritten EXIF
 * is first written to a temporary sibling file and only then moved over the
 * original with {@code ATOMIC_MOVE + REPLACE_EXISTING}; on any failure the
 * original file is preserved and the temp file is removed.</p>
 *
 * <p>1GB-RAM friendly (review M-7): the file is never loaded into memory as a
 * whole — only the first 3 bytes are read for the JPEG magic check, metadata
 * is read from the {@code File}, and the rewrite streams
 * {@code file -> temp -> original}. Files larger than
 * {@code app.backup.max-download-bytes} are skipped.</p>
 *
 * <p>Besides {@code DateTimeOriginal} ("yyyy:MM:dd HH:mm:ss", KST) the
 * {@code OffsetTimeOriginal} tag ("+09:00") is written as well, so UTC-based
 * readers do not misinterpret the local time by 9 hours. (alpha6's
 * {@code ExifTagConstants} has no constant for tag 0x9011, so the TagInfo is
 * declared here.)</p>
 *
 * <p>Non-JPEG files (videos like {@code .mp4}/{@code .mov}, PNG/WebP/...) or
 * unparsable EXIF never fail the collection: the file is passed through
 * unchanged (bytes untouched, {@code false} returned) and its filesystem
 * modification time is pinned to {@code takenAt} on a best-effort basis, so
 * date-based fallbacks (file system ordering, Google Photos sync, ...) still
 * see the capture time. The skip is logged at DEBUG to avoid log spam during
 * bulk video collection.</p>
 */
@Component
public class ExifNormalizer {

    private static final Logger log = LoggerFactory.getLogger(ExifNormalizer.class);

    /** EXIF DateTimeOriginal is stored as "yyyy:MM:dd HH:mm:ss" in local (KST) time. */
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter EXIF_DATE_TIME =
            DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss").withZone(KST);

    /** OffsetTimeOriginal (tag 0x9011, ASCII, length 7 incl. NUL): "+09:00". */
    private static final TagInfoAscii OFFSET_TIME_ORIGINAL =
            new TagInfoAscii("OffsetTimeOriginal", 0x9011, 7, TiffDirectoryType.EXIF_DIRECTORY_EXIF_IFD);
    private static final String KST_OFFSET = "+09:00";

    private final long maxFileBytes;

    public ExifNormalizer(BackupProperties properties) {
        this.maxFileBytes = properties.getMaxDownloadBytes();
    }

    /**
     * Rewrites the EXIF DateTimeOriginal (+ OffsetTimeOriginal) of {@code file}
     * to {@code takenAt} formatted in Asia/Seoul.
     *
     * @return {@code true} when the file was rewritten; {@code false} when
     *         the file is not a JPEG, is too large, has unparsable EXIF, or
     *         the rewrite failed (in all {@code false} cases the original
     *         bytes are kept). Non-JPEG files additionally get their
     *         {@code lastModifiedTime} pinned to {@code takenAt} (best effort).
     */
    public boolean normalize(Path file, Instant takenAt) {
        if (file == null || takenAt == null || !Files.isRegularFile(file)) {
            return false;
        }
        Path tmp = null;
        try {
            if (Files.size(file) > maxFileBytes) {
                log.warn("EXIF normalize skipped (file exceeds the size limit): {}", file.getFileName());
                return false;
            }
            if (!isJpeg(file)) {
                // Videos / other non-JPEG files: keep the bytes untouched, but pin
                // the filesystem mtime to takenAt so date-based consumers (file
                // managers, Google Photos fallback, ...) still see the capture
                // time. DEBUG level: bulk video collection must not spam the logs.
                log.debug("EXIF normalize skipped (not a JPEG): {}", file.getFileName());
                try {
                    Files.setLastModifiedTime(file, FileTime.from(takenAt));
                } catch (Exception ignored) {
                    // best effort — never fail the collection over the mtime
                }
                return false;
            }
            String dateTimeOriginal = EXIF_DATE_TIME.format(takenAt);

            ImageMetadata metadata = Imaging.getMetadata(file.toFile());
            TiffOutputSet outputSet;
            if (metadata instanceof JpegImageMetadata jpegMetadata && jpegMetadata.getExif() != null) {
                outputSet = jpegMetadata.getExif().getOutputSet();
            } else {
                outputSet = new TiffOutputSet();
            }
            TiffOutputDirectory exifDirectory = outputSet.getOrCreateExifDirectory();
            exifDirectory.removeField(ExifTagConstants.EXIF_TAG_DATE_TIME_ORIGINAL);
            exifDirectory.add(ExifTagConstants.EXIF_TAG_DATE_TIME_ORIGINAL, dateTimeOriginal);
            exifDirectory.removeField(OFFSET_TIME_ORIGINAL);
            exifDirectory.add(OFFSET_TIME_ORIGINAL, KST_OFFSET);

            tmp = file.resolveSibling(file.getFileName() + ".exif.tmp");
            try (OutputStream os = new BufferedOutputStream(Files.newOutputStream(tmp))) {
                new ExifRewriter().updateExifMetadataLossless(file.toFile(), os, outputSet);
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (Exception e) {
            // Never fail the collection over EXIF: keep the original, drop the temp file.
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Exception ignored) {
                    // best effort
                }
            }
            log.warn("EXIF normalize failed for {} (original preserved): {}",
                    file.getFileName(), e.getClass().getSimpleName());
            return false;
        }
    }

    /** Reads only the first 3 bytes: JPEG magic is FF D8 FF. */
    private static boolean isJpeg(Path file) throws java.io.IOException {
        try (InputStream in = Files.newInputStream(file)) {
            int b0 = in.read();
            int b1 = in.read();
            int b2 = in.read();
            return b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF;
        }
    }
}
