package com.kidsnote.backup.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import org.apache.commons.imaging.Imaging;
import org.apache.commons.imaging.common.ImageMetadata;
import org.apache.commons.imaging.formats.jpeg.JpegImageMetadata;
import org.apache.commons.imaging.formats.tiff.TiffField;
import org.apache.commons.imaging.formats.tiff.constants.ExifTagConstants;
import org.apache.commons.imaging.formats.tiff.constants.TiffDirectoryType;
import org.apache.commons.imaging.formats.tiff.taginfos.TagInfoAscii;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.kidsnote.backup.config.BackupProperties;

/**
 * Unit tests for {@link ExifNormalizer}: writing EXIF DateTimeOriginal (KST,
 * "yyyy:MM:dd HH:mm:ss") plus OffsetTimeOriginal ("+09:00") via Apache Commons
 * Imaging, and safe pass-through of non-JPEG / corrupt files (collection must
 * never fail over EXIF).
 */
class ExifNormalizerTest {

    private static final TagInfoAscii OFFSET_TIME_ORIGINAL =
            new TagInfoAscii("OffsetTimeOriginal", 0x9011, 7, TiffDirectoryType.EXIF_DIRECTORY_EXIF_IFD);

    @TempDir
    Path tempDir;

    private final ExifNormalizer normalizer = new ExifNormalizer(new BackupProperties());

    @BeforeAll
    static void headless() {
        System.setProperty("java.awt.headless", "true");
    }

    @Test
    void writesDateTimeOriginalAndOffsetTimeInKst() throws Exception {
        Path jpg = tempDir.resolve("photo.jpg");
        writeMinimalJpeg(jpg);
        assertNull(readDateTimeOriginal(jpg), "fresh JPEG has no DateTimeOriginal yet");

        // 2026-05-20T06:30:00Z == 2026-05-20 15:30:00 KST
        boolean applied = normalizer.normalize(jpg, Instant.parse("2026-05-20T06:30:00Z"));
        assertTrue(applied);
        assertEquals("2026:05:20 15:30:00", readDateTimeOriginal(jpg));
        assertEquals("+09:00", readOffsetTimeOriginal(jpg), "OffsetTimeOriginal must pin the KST offset");

        // re-normalizing overwrites the previous value (KST boundary: 15:04:05Z == next day 00:04:05 KST)
        assertTrue(normalizer.normalize(jpg, Instant.parse("2026-01-02T15:04:05Z")));
        assertEquals("2026:01:03 00:04:05", readDateTimeOriginal(jpg));

        assertFalse(Files.exists(tempDir.resolve("photo.jpg.exif.tmp")), "temp file must be moved away");
    }

    @Test
    void nonJpegFilePassesThroughUnchanged() throws Exception {
        Path png = tempDir.resolve("image.png");
        byte[] pngBytes = new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 1, 2, 3, 4};
        Files.write(png, pngBytes);

        boolean applied = normalizer.normalize(png, Instant.parse("2026-05-20T06:30:00Z"));
        assertFalse(applied, "non-JPEG must not be rewritten");
        org.junit.jupiter.api.Assertions.assertArrayEquals(pngBytes, Files.readAllBytes(png),
                "original bytes must be preserved");
    }

    @Test
    void nonJpegVideoKeepsBytesReturnsFalseAndPinsMtimeToTakenAt() throws Exception {
        Path mp4 = tempDir.resolve("clip.mp4");
        // mock mp4 bytes (ftyp box header) — not a JPEG (FF D8 FF)
        byte[] videoBytes = new byte[] {0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'm', 'p', '4', '2', 0x00, 0x01, 0x02};
        Files.write(mp4, videoBytes);
        Files.setLastModifiedTime(mp4, FileTime.from(Instant.parse("2020-01-01T00:00:00Z")));

        Instant takenAt = Instant.parse("2026-05-20T06:30:00Z");
        boolean applied = normalizer.normalize(mp4, takenAt);

        assertFalse(applied, "non-JPEG (video) must not be rewritten — the return contract is unchanged");
        org.junit.jupiter.api.Assertions.assertArrayEquals(videoBytes, Files.readAllBytes(mp4),
                "video bytes must be preserved untouched");
        assertEquals(takenAt, Files.getLastModifiedTime(mp4).toInstant(),
                "lastModifiedTime must be pinned to takenAt so filesystem / Google-Photos date fallbacks survive");
        assertFalse(Files.exists(tempDir.resolve("clip.mp4.exif.tmp")), "no temp file may be left behind");
    }

    @Test
    void corruptJpegKeepsOriginalBytesAndDoesNotThrow() throws Exception {
        Path broken = tempDir.resolve("broken.jpg");
        byte[] garbage = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00, 0x11, 0x22, 0x33};
        Files.write(broken, garbage);

        boolean applied = normalizer.normalize(broken, Instant.parse("2026-05-20T06:30:00Z"));
        assertFalse(applied, "unparsable EXIF must not fail the collection");
        org.junit.jupiter.api.Assertions.assertArrayEquals(garbage, Files.readAllBytes(broken),
                "original file must be preserved on failure");
        assertFalse(Files.exists(tempDir.resolve("broken.jpg.exif.tmp")), "temp file must be cleaned up");
    }

    private static void writeMinimalJpeg(Path file) throws Exception {
        // commons-imaging 1.0.0-alpha6 cannot ENCODE jpeg (Jpeg-Custom is read-only),
        // so the fixture JPEG is produced with the JDK's ImageIO and only READ/rewritten
        // through commons-imaging.
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, 16, 16, new int[16 * 16], 0, 16);
        javax.imageio.ImageIO.write(image, "jpg", file.toFile());
    }

    private static String readDateTimeOriginal(Path file) throws Exception {
        JpegImageMetadata jpeg = asJpeg(file);
        if (jpeg == null || jpeg.getExif() == null) {
            return null;
        }
        TiffField field = jpeg.findExifValueWithExactMatch(ExifTagConstants.EXIF_TAG_DATE_TIME_ORIGINAL);
        return field == null ? null : field.getStringValue().trim();
    }

    private static String readOffsetTimeOriginal(Path file) throws Exception {
        JpegImageMetadata jpeg = asJpeg(file);
        if (jpeg == null || jpeg.getExif() == null) {
            return null;
        }
        TiffField field = jpeg.findExifValueWithExactMatch(OFFSET_TIME_ORIGINAL);
        return field == null ? null : field.getStringValue().trim();
    }

    private static JpegImageMetadata asJpeg(Path file) throws Exception {
        ImageMetadata metadata = Imaging.getMetadata(file.toFile());
        // commons-imaging alpha6 returns null when the JPEG has no metadata at all
        if (metadata == null) {
            return null;
        }
        assertTrue(metadata instanceof JpegImageMetadata, "expected JPEG metadata");
        return (JpegImageMetadata) metadata;
    }
}
