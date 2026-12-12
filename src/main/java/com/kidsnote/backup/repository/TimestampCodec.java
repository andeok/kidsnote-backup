package com.kidsnote.backup.repository;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Canonical ISO-8601 UTC timestamp codec for SQLite TEXT timestamp columns.
 *
 * <p>schema.sql defaults use {@code strftime('%Y-%m-%dT%H:%M:%fZ', 'now')},
 * which always produces a <em>fixed-width</em> {@code yyyy-MM-dd'T'HH:mm:ss.SSS'Z'}
 * string (exactly 3 fractional digits, UTC, trailing {@code Z}). Every
 * timestamp written by the repositories uses the exact same fixed-width format,
 * so plain lexicographic string comparison in SQL ({@code created_at < ?},
 * {@code next_retry_at <= ?}, {@code ORDER BY created_at}) matches
 * chronological order. {@link Instant#toString()} must NOT be used for
 * storage because it emits variable-width fractions (e.g. {@code ...:00Z}),
 * which would break string-sort ordering.</p>
 */
final class TimestampCodec {

    private static final DateTimeFormatter FORMATTER =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private TimestampCodec() {
    }

    /** Formats an {@link Instant} as fixed-width UTC {@code yyyy-MM-dd'T'HH:mm:ss.SSS'Z'}. */
    static String format(Instant instant) {
        return FORMATTER.format(instant);
    }

    /** Parses an ISO-8601 UTC timestamp read from SQLite (null-safe). */
    static Instant parse(String text) {
        return text == null ? null : Instant.parse(text);
    }
}
