package com.kidsnote.backup.domain;

/**
 * Status of a per-target delivery job ({@code delivery_jobs.status}, SPEC.md 4.7).
 * Values match the schema.sql CHECK constraint exactly:
 * {@code PENDING}, {@code SUCCESS}, {@code FAILED}, {@code EXPIRED}.
 */
public enum DeliveryJobStatus {

    PENDING,
    SUCCESS,
    FAILED,
    EXPIRED;

    /** Value stored in the SQLite TEXT column. */
    public String dbValue() {
        return name();
    }

    /** Parses a value read from SQLite. Unknown values fail fast with a static message. */
    public static DeliveryJobStatus fromDb(String value) {
        return switch (value) {
            case "PENDING" -> PENDING;
            case "SUCCESS" -> SUCCESS;
            case "FAILED" -> FAILED;
            case "EXPIRED" -> EXPIRED;
            case null, default -> throw new IllegalArgumentException("Unknown delivery_jobs.status value in database");
        };
    }
}
