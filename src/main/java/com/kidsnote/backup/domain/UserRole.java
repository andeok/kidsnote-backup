package com.kidsnote.backup.domain;

/**
 * Role of a service account ({@code users.role}, SPEC.md 4.1).
 * Values match the schema.sql CHECK constraint exactly: {@code ADMIN}, {@code USER}.
 */
public enum UserRole {

    ADMIN,
    USER;

    /** Value stored in the SQLite TEXT column. */
    public String dbValue() {
        return name();
    }

    /** Parses a value read from SQLite. Unknown values fail fast with a static message. */
    public static UserRole fromDb(String value) {
        return switch (value) {
            case "ADMIN" -> ADMIN;
            case "USER" -> USER;
            case null, default -> throw new IllegalArgumentException("Unknown users.role value in database");
        };
    }
}
