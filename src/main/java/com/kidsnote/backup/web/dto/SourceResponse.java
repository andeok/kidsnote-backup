package com.kidsnote.backup.web.dto;

import java.time.Instant;

import com.kidsnote.backup.domain.KidsnoteSource;

/**
 * {@code GET /api/sources} element. SECURITY (AGENTS.md 1.1): the encrypted
 * {@code child_id}/{@code session_id} are NEVER part of this DTO.
 */
public record SourceResponse(
        long sourceId,
        String label,
        String status,
        String lastCheckedAt,
        String createdAt) {

    public static SourceResponse of(KidsnoteSource source) {
        return new SourceResponse(
                source.sourceId(),
                source.label(),
                source.status().name(),
                toIso(source.lastCheckedAt()),
                toIso(source.createdAt()));
    }

    static String toIso(Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
