package com.kidsnote.backup.util;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import org.apache.commons.imaging.Imaging;
import org.apache.commons.imaging.common.ImageMetadata;
import org.apache.commons.imaging.formats.jpeg.JpegImageMetadata;
import org.apache.commons.imaging.formats.jpeg.exif.ExifRewriter;
import org.apache.commons.imaging.formats.tiff.constants.ExifTagConstants;
import org.apache.commons.imaging.formats.tiff.write.TiffOutputDirectory;
import org.apache.commons.imaging.formats.tiff.write.TiffOutputSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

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
 * <p>Non-JPEG files (PNG/WebP/...) or unparsable EXIF never fail the
 * collection: a warning is logged and the file is passed through unchanged.</p>
 */
@Component
public class ExifNormalizer {

    private static final Logger log = LoggerFactory.getLogger(ExifNormalizer.class);

    /** EXIF DateTimeOriginal is stored as "yyyy:MM:dd HH:mm:ss" in local (KST) time. */
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter EXIF_DATE_TIME =
            DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss").withZone(KST);

    /**
     * Rewrites the EXIF DateTimeOriginal of {@code file} to {@code takenAt}
     * formatted in Asia/Seoul.
     *
     * @return {@code true} when the file was rewritten; {@code false} when
     *         the file is not a JPEG, has unparsable EXIF, or the rewrite
     *         failed (in all {@code false} cases the original bytes are kept)
     */
    public boolean normalize(Path file, Instant takenAt) {
        if (file == null || takenAt == null || !Files.isRegularFile(file)) {
            return false;
        }
        Path tmp = null;
        try {
            byte[] bytes = Files.readAllBytes(file);
            if (!isJpeg(bytes)) {
                log.warn("EXIF normalize skipped (not a JPEG): {}", file.getFileName());
                return false;
            }
            String dateTimeOriginal = EXIF_DATE_TIME.format(takenAt);

            TiffOutputSet outputSet;
            ImageMetadata metadata = Imaging.getMetadata(bytes);
            if (metadata instanceof JpegImageMetadata jpegMetadata && jpegMetadata.getExif() != null) {
                outputSet = jpegMetadata.getExif().getOutputSet();
            } else {
                outputSet = new TiffOutputSet();
            }
            TiffOutputDirectory exifDirectory = outputSet.getOrCreateExifDirectory();
            exifDirectory.removeField(ExifTagConstants.EXIF_TAG_DATE_TIME_ORIGINAL);
            exifDirectory.add(ExifTagConstants.EXIF_TAG_DATE_TIME_ORIGINAL, dateTimeOriginal);

            tmp = file.resolveSibling(file.getFileName() + ".exif.tmp");
            try (OutputStream os = Files.newOutputStream(tmp)) {
                new ExifRewriter().updateExifMetadataLossless(bytes, os, outputSet);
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

    private static boolean isJpeg(byte[] bytes) {
        return bytes.length > 3
                && (bytes[0] & 0xFF) == 0xFF
                && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF;
    }
}
