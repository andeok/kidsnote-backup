package com.kidsnote.backup.repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.SourceStatus;

/**
 * JDBC repository for {@code kidsnote_sources} (SPEC.md 4.3).
 *
 * <p>Zero-credential storage (AGENTS.md 1.1): only the AES-256-GCM encrypted
 * {@code encrypted_child_id} / {@code encrypted_session_id} are ever bound as
 * parameters; kidsnote username/email/password never touch this layer, and the
 * encrypted values are never logged.</p>
 */
@Repository
public class KidsnoteSourceRepository {

    private static final String COLUMNS =
            "source_id, owner_user_id, label, encrypted_child_id, encrypted_session_id, status,"
                    + " last_checked_at, created_at";

    private static final RowMapper<KidsnoteSource> ROW_MAPPER = (rs, rowNum) -> new KidsnoteSource(
            rs.getLong("source_id"),
            rs.getLong("owner_user_id"),
            rs.getString("label"),
            rs.getString("encrypted_child_id"),
            rs.getString("encrypted_session_id"),
            SourceStatus.fromDb(rs.getString("status")),
            TimestampCodec.parse(rs.getString("last_checked_at")),
            TimestampCodec.parse(rs.getString("created_at")));

    private final JdbcTemplate jdbcTemplate;

    public KidsnoteSourceRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Inserts a source. The {@code sourceId} component of the given record is
     * ignored; the returned record carries the generated {@code source_id}
     * and the DB-side {@code created_at} default.
     */
    public KidsnoteSource insert(KidsnoteSource source) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO kidsnote_sources"
                            + " (owner_user_id, label, encrypted_child_id, encrypted_session_id, status,"
                            + "  last_checked_at) VALUES (?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, source.ownerUserId());
            ps.setString(2, source.label());
            ps.setString(3, source.encryptedChildId());
            ps.setString(4, source.encryptedSessionId());
            ps.setString(5, source.status().dbValue());
            ps.setString(6, source.lastCheckedAt() == null ? null : TimestampCodec.format(source.lastCheckedAt()));
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Insert into kidsnote_sources did not return a generated key");
        }
        long generatedId = key.longValue();
        return findById(generatedId)
                .orElseThrow(() -> new IllegalStateException("Inserted source not readable, source_id=" + generatedId));
    }

    public Optional<KidsnoteSource> findById(long sourceId) {
        List<KidsnoteSource> result = jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM kidsnote_sources WHERE source_id = ?", ROW_MAPPER, sourceId);
        return result.stream().findFirst();
    }

    public List<KidsnoteSource> findByOwnerUserId(long ownerUserId) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM kidsnote_sources WHERE owner_user_id = ? ORDER BY source_id",
                ROW_MAPPER, ownerUserId);
    }

    public List<KidsnoteSource> findByStatus(SourceStatus status) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM kidsnote_sources WHERE status = ? ORDER BY source_id",
                ROW_MAPPER, status.dbValue());
    }

    /**
     * Stores a fresh encrypted session/child id pair and activates the source
     * in one statement (used after a successful re-authentication).
     *
     * @return number of affected rows (1 on success, 0 when the source does not exist)
     */
    public int updateEncryptedSessionAndActivate(
            long sourceId, String encryptedChildId, String encryptedSessionId, Instant checkedAt) {
        Objects.requireNonNull(checkedAt, "checkedAt must not be null");
        return jdbcTemplate.update(
                "UPDATE kidsnote_sources SET encrypted_child_id = ?, encrypted_session_id = ?,"
                        + " status = 'ACTIVE', last_checked_at = ? WHERE source_id = ?",
                encryptedChildId, encryptedSessionId, TimestampCodec.format(checkedAt), sourceId);
    }

    /** @return number of affected rows */
    public int updateStatus(long sourceId, SourceStatus status) {
        return jdbcTemplate.update(
                "UPDATE kidsnote_sources SET status = ? WHERE source_id = ?", status.dbValue(), sourceId);
    }

    /**
     * Conditional status update that can NEVER transition a source OUT of
     * {@code EXPIRED} (H-1): the WHERE clause requires the current status to
     * be different from {@code EXPIRED}, so a source in {@code EXPIRED} can
     * only leave that state through {@code updateEncryptedSessionAndActivate}
     * (i.e. /reauth). Because the check and the update are one atomic
     * statement, this also closes the TOCTOU race against the batch threads
     * that mark sources {@code EXPIRED}.
     *
     * @return 1 when the row was updated; 0 when the source does not exist OR
     *         is currently {@code EXPIRED}
     */
    public int updateStatusIfNotExpired(long sourceId, SourceStatus status) {
        return jdbcTemplate.update(
                "UPDATE kidsnote_sources SET status = ? WHERE source_id = ? AND status <> 'EXPIRED'",
                status.dbValue(), sourceId);
    }

    /** @return number of affected rows */
    public int updateLastCheckedAt(long sourceId, Instant checkedAt) {
        Objects.requireNonNull(checkedAt, "checkedAt must not be null");
        return jdbcTemplate.update(
                "UPDATE kidsnote_sources SET last_checked_at = ? WHERE source_id = ?",
                TimestampCodec.format(checkedAt), sourceId);
    }

    /** @return number of affected rows (1 on success, 0 when the source does not exist) */
    public int deleteById(long sourceId) {
        return jdbcTemplate.update("DELETE FROM kidsnote_sources WHERE source_id = ?", sourceId);
    }

    /** Owner-scoped count (dashboard, IDOR-safe parameter binding). */
    public long countByOwnerUserId(long ownerUserId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kidsnote_sources WHERE owner_user_id = ?", Long.class, ownerUserId);
        return count == null ? 0 : count;
    }

    /** Owner-scoped status count (dashboard warning banners, SPEC.md 6.2). */
    public long countByOwnerUserIdAndStatus(long ownerUserId, SourceStatus status) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kidsnote_sources WHERE owner_user_id = ? AND status = ?",
                Long.class, ownerUserId, status.dbValue());
        return count == null ? 0 : count;
    }

    /** Latest {@code last_checked_at} across the owner's sources (dashboard), null when never checked. */
    public Optional<Instant> findMaxLastCheckedAtByOwnerUserId(long ownerUserId) {
        String value = jdbcTemplate.queryForObject(
                "SELECT MAX(last_checked_at) FROM kidsnote_sources WHERE owner_user_id = ? AND last_checked_at IS NOT NULL",
                String.class, ownerUserId);
        return Optional.ofNullable(TimestampCodec.parse(value));
    }
}
