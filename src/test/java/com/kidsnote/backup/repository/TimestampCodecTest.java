package com.kidsnote.backup.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;

import org.junit.jupiter.api.Test;

/**
 * The fixed-width UTC format is what makes lexicographic string comparison in
 * SQL chronologically correct (schema.sql uses
 * {@code strftime('%Y-%m-%dT%H:%M:%fZ','now')} = exactly 3 fractional digits).
 */
class TimestampCodecTest {

    @Test
    void formatIsAlwaysFixedWidthThreeDigitMillisUtc() {
        // A whole-second instant must still get ".000" — Instant.toString() would
        // emit "...00Z", which sorts AFTER "...00.500Z" as a string and breaks ordering.
        assertEquals("2026-06-01T10:00:00.000Z", TimestampCodec.format(Instant.parse("2026-06-01T10:00:00Z")));
        assertEquals("2026-06-01T10:00:00.007Z", TimestampCodec.format(Instant.parse("2026-06-01T10:00:00.007Z")));
        assertEquals("2026-06-01T10:00:00.123Z", TimestampCodec.format(Instant.parse("2026-06-01T10:00:00.123Z")));
        // nanos beyond millis are truncated to the fixed 3-digit format
        assertEquals("2026-06-01T10:00:00.123Z", TimestampCodec.format(Instant.parse("2026-06-01T10:00:00.123456789Z")));
        assertTrue(TimestampCodec.format(Instant.now()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"));
    }

    @Test
    void parseRoundTripsAndAcceptsSchemaDefaultFormat() {
        Instant instant = Instant.parse("2026-06-01T10:00:00.123Z");
        assertEquals(instant, TimestampCodec.parse(TimestampCodec.format(instant)));
        // exactly what strftime('%Y-%m-%dT%H:%M:%fZ','now') produces in schema.sql
        assertEquals(instant, TimestampCodec.parse("2026-06-01T10:00:00.123Z"));
        assertNull(TimestampCodec.parse(null));
    }

    @Test
    void lexicographicOrderOfFormattedStringsMatchesChronologicalOrder() {
        Instant wholeSecond = Instant.parse("2026-06-01T10:00:00Z");
        Instant halfSecond = Instant.parse("2026-06-01T10:00:00.500Z");
        assertTrue(wholeSecond.isBefore(halfSecond));
        assertTrue(TimestampCodec.format(wholeSecond).compareTo(TimestampCodec.format(halfSecond)) < 0,
                "fixed-width format must keep string ordering chronological");

        Instant a = Instant.parse("2026-12-31T23:59:59.999Z");
        Instant b = Instant.parse("2027-01-01T00:00:00.000Z");
        assertTrue(TimestampCodec.format(a).compareTo(TimestampCodec.format(b)) < 0);
    }
}
