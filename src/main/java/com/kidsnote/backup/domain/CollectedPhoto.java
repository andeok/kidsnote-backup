package com.kidsnote.backup.domain;

import java.time.Instant;

/**
 * Immutable collected original photo ({@code collected_photos}, SPEC.md 4.6).
 *
 * <p>{@code stagingPath} is nullable: it is cleared (set to {@code null}) by
 * the staging cleanup once every subscribed delivery job succeeded (or after
 * the 14-day forced cleanup), which schema.sql allows because the column is
 * declared as plain {@code TEXT} without {@code NOT NULL}.</p>
 */
public record CollectedPhoto(
        long photoId,
        long sourceId,
        String reportId,
        String imageId,
        Instant takenAt,
        String fileName,
        String stagingPath,
        Instant createdAt) {
}
