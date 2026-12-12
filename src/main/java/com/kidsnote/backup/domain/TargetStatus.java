package com.kidsnote.backup.domain;

/**
 * Lifecycle status of a delivery target ({@code delivery_targets.status}, SPEC.md 4.4).
 * Values match the schema.sql CHECK constraint exactly:
 * {@code ACTIVE}, {@code AUTH_FAILED}, {@code QUOTA_FULL}, {@code PAUSED}.
 */
public enum TargetStatus {

    ACTIVE,
    AUTH_FAILED,
    QUOTA_FULL,
    PAUSED;

    /** Value stored in the SQLite TEXT column. */
    public String dbValue() {
        return name();
    }

    /** Parses a value read from SQLite. Unknown values fail fast with a static message. */
    public static TargetStatus fromDb(String value) {
        return switch (value) {
            case "ACTIVE" -> ACTIVE;
            case "AUTH_FAILED" -> AUTH_FAILED;
            case "QUOTA_FULL" -> QUOTA_FULL;
            case "PAUSED" -> PAUSED;
            case null, default -> throw new IllegalArgumentException("Unknown delivery_targets.status value in database");
        };
    }
}
