package com.kidsnote.backup.repository;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.kidsnote.backup.domain.Subscription;

/**
 * JDBC repository for {@code subscriptions} (SPEC.md 4.5), the N:M mapping
 * between kidsnote sources and delivery targets. Pure {@link JdbcTemplate}.
 */
@Repository
public class SubscriptionRepository {

    private static final RowMapper<Subscription> ROW_MAPPER = (rs, rowNum) -> new Subscription(
            rs.getLong("source_id"),
            rs.getLong("target_id"),
            rs.getInt("enabled") == 1);

    private final JdbcTemplate jdbcTemplate;

    public SubscriptionRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Idempotent upsert on the composite PK {@code (source_id, target_id)}:
     * inserts when absent, otherwise flips {@code enabled}.
     */
    public void upsert(long sourceId, long targetId, boolean enabled) {
        jdbcTemplate.update(
                "INSERT INTO subscriptions (source_id, target_id, enabled) VALUES (?, ?, ?)"
                        + " ON CONFLICT(source_id, target_id) DO UPDATE SET enabled = excluded.enabled",
                sourceId, targetId, enabled ? 1 : 0);
    }

    public List<Subscription> findBySourceId(long sourceId) {
        return jdbcTemplate.query(
                "SELECT source_id, target_id, enabled FROM subscriptions WHERE source_id = ? ORDER BY target_id",
                ROW_MAPPER, sourceId);
    }

    /** Enabled target ids for a source, ordered. */
    public List<Long> findEnabledTargetIdsBySourceId(long sourceId) {
        return jdbcTemplate.queryForList(
                "SELECT target_id FROM subscriptions WHERE source_id = ? AND enabled = 1 ORDER BY target_id",
                Long.class, sourceId);
    }

    /** @return number of affected rows (1 on success, 0 when the pair does not exist) */
    public int delete(long sourceId, long targetId) {
        return jdbcTemplate.update(
                "DELETE FROM subscriptions WHERE source_id = ? AND target_id = ?", sourceId, targetId);
    }

    /**
     * Subscriptions where BOTH the source and the target belong to the given
     * owner (dashboard / list API, IDOR-safe: parameter binding only).
     */
    public List<Subscription> findByOwnerUserId(long ownerUserId) {
        return jdbcTemplate.query(
                "SELECT s.source_id, s.target_id, s.enabled FROM subscriptions s"
                        + " JOIN kidsnote_sources src ON src.source_id = s.source_id"
                        + " JOIN delivery_targets t ON t.target_id = s.target_id"
                        + " WHERE src.owner_user_id = ? AND t.owner_user_id = ?"
                        + " ORDER BY s.source_id, s.target_id",
                ROW_MAPPER, ownerUserId, ownerUserId);
    }

    /** @return number of affected rows (FK-safe cascade for source deletion) */
    public int deleteBySourceId(long sourceId) {
        return jdbcTemplate.update("DELETE FROM subscriptions WHERE source_id = ?", sourceId);
    }

    /** @return number of affected rows (FK-safe cascade for target deletion) */
    public int deleteByTargetId(long targetId) {
        return jdbcTemplate.update("DELETE FROM subscriptions WHERE target_id = ?", targetId);
    }
}
