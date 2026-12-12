package com.kidsnote.backup.domain;

/**
 * Delivery channel kind ({@code delivery_targets.channel_type}, SPEC.md 4.4).
 * Values match the schema.sql CHECK constraint exactly:
 * {@code SFTP_OUTBOX}, {@code NAVER_MYBOX}, {@code ONEDRIVE},
 * {@code GOOGLE_DRIVE}, {@code TELEGRAM}.
 */
public enum ChannelType {

    SFTP_OUTBOX,
    NAVER_MYBOX,
    ONEDRIVE,
    GOOGLE_DRIVE,
    TELEGRAM;

    /** Value stored in the SQLite TEXT column. */
    public String dbValue() {
        return name();
    }

    /** Parses a value read from SQLite. Unknown values fail fast with a static message. */
    public static ChannelType fromDb(String value) {
        return switch (value) {
            case "SFTP_OUTBOX" -> SFTP_OUTBOX;
            case "NAVER_MYBOX" -> NAVER_MYBOX;
            case "ONEDRIVE" -> ONEDRIVE;
            case "GOOGLE_DRIVE" -> GOOGLE_DRIVE;
            case "TELEGRAM" -> TELEGRAM;
            case null, default -> throw new IllegalArgumentException("Unknown delivery_targets.channel_type value in database");
        };
    }
}
