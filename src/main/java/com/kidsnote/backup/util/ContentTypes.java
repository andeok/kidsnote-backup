package com.kidsnote.backup.util;

import java.util.Locale;

/**
 * Content-Type mapping for delivery-channel uploads, derived from the file
 * name extension. Videos (kidsnote {@code attached_video} downloads, typically
 * {@code .mp4}/{@code .mov}/{@code .m4v}) get a proper {@code video/*} type so
 * cloud targets (Naver MYBOX, OneDrive, ...) store them as playable videos;
 * everything else falls back to {@code application/octet-stream}, which every
 * upload API accepts. Extension-based (not {@code Files.probeContentType}) so
 * the mapping is deterministic on every OS.
 */
public final class ContentTypes {

    /** Fallback for unknown / extensionless files. */
    public static final String DEFAULT = "application/octet-stream";

    private ContentTypes() {
    }

    /**
     * Returns the upload Content-Type for {@code fileName}: {@code video/mp4}
     * for {@code .mp4}/{@code .m4v}, {@code video/quicktime} for {@code .mov},
     * other known video containers mapped likewise, and
     * {@link #DEFAULT} for images and everything else.
     */
    public static String forFileName(String fileName) {
        if (fileName == null) {
            return DEFAULT;
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return DEFAULT;
        }
        String ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        return switch (ext) {
            case "mp4", "m4v" -> "video/mp4";
            case "mov" -> "video/quicktime";
            case "webm" -> "video/webm";
            case "3gp" -> "video/3gpp";
            case "mkv" -> "video/x-matroska";
            case "avi" -> "video/x-msvideo";
            default -> DEFAULT;
        };
    }
}
