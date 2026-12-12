package com.kidsnote.backup.client;

import java.net.URI;
import java.time.Instant;

/**
 * One image entry of a kidsnote report (알림장).
 *
 * <p>{@code imageUrl} is typically a signed CDN URL whose query string is a
 * secret token, so it is masked as {@code ***} in {@link #toString()} and is
 * never written to logs or exception messages.</p>
 *
 * @param reportId         parent report (알림장) id
 * @param imageId          kidsnote image id; with the source id it forms the
 *                         dedup key UNIQUE(source_id, image_id)
 * @param imageUrl         CDN download URL (signed)
 * @param takenAt          report creation time; used as the EXIF
 *                         DateTimeOriginal correction basis (SPEC.md 5.1)
 * @param originalFileName original file name reported by kidsnote (nullable)
 */
public record KidsnoteReportImage(
        String reportId,
        String imageId,
        URI imageUrl,
        Instant takenAt,
        String originalFileName) {

    @Override
    public String toString() {
        return "KidsnoteReportImage[reportId=" + reportId + ", imageId=" + imageId
                + ", imageUrl=***, takenAt=" + takenAt + ", originalFileName=" + originalFileName + "]";
    }
}
