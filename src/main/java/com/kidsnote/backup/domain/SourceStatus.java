package com.kidsnote.backup.domain;

/**
 * Lifecycle status of a kidsnote collection source
 * ({@code kidsnote_sources.status}, SPEC.md 4.3).
 * Values match the schema.sql CHECK constraint exactly:
 * {@code ACTIVE}, {@code EXPIRED}, {@code PAUSED}.
 */
public enum SourceStatus {

    ACTIVE,
    EXPIRED,
    PAUSED;

    /** Value stored in the SQLite TEXT column. */
    public String dbValue() {
        return name();
    }

    /** Parses a value read from SQLite. Unknown values fail fast with a static message. */
    public static SourceStatus fromDb(String value) {
        return switch (value) {
            case "ACTIVE" -> ACTIVE;
            case "EXPIRED" -> EXPIRED;
            case "PAUSED" -> PAUSED;
            case null, default -> throw new IllegalArgumentException("Unknown kidsnote_sources.status value in database");
        };
    }
}
