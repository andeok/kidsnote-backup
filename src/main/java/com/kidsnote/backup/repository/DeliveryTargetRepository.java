package com.kidsnote.backup.repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.TargetStatus;

/**
 * JDBC repository for {@code delivery_targets} (SPEC.md 4.4).
 *
 * <p>SECURITY (AGENTS.md 1.1): {@code encrypted_config_json} (PATs, folder
 * ids, outbox paths, ...) is only ever bound as a {@code ?} parameter and is
 * never logged. Pure {@link JdbcTemplate}, no JPA/cache, no
 * {@code @Transactional(readOnly = true)} on simple reads.</p>
 */
@Repository
public class DeliveryTargetRepository {

    private static final String COLUMNS =
            "target_id, owner_user_id, label, channel_type, encrypted_config_json, status, created_at";

    private static final RowMapper<DeliveryTarget> ROW_MAPPER = (rs, rowNum) -> new DeliveryTarget(
            rs.getLong("target_id"),
            rs.getLong("owner_user_id"),
            rs.getString("label"),
            ChannelType.fromDb(rs.getString("channel_type")),
            rs.getString("encrypted_config_json"),
            TargetStatus.fromDb(rs.getString("status")),
            TimestampCodec.parse(rs.getString("created_at")));

    private final JdbcTemplate jdbcTemplate;

    public DeliveryTargetRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Inserts a target. The {@code targetId} component of the given record is
     * ignored; the returned record carries the generated {@code target_id}
     * and the DB-side {@code created_at} default.
     */
    public DeliveryTarget insert(DeliveryTarget target) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO delivery_targets"
                            + " (owner_user_id, label, channel_type, encrypted_config_json, status)"
                            + " VALUES (?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, target.ownerUserId());
            ps.setString(2, target.label());
            ps.setString(3, target.channelType().dbValue());
            ps.setString(4, target.encryptedConfigJson());
            ps.setString(5, target.status().dbValue());
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Insert into delivery_targets did not return a generated key");
        }
        long generatedId = key.longValue();
        return findById(generatedId)
                .orElseThrow(() -> new IllegalStateException("Inserted target not readable, target_id=" + generatedId));
    }

    public Optional<DeliveryTarget> findById(long targetId) {
        List<DeliveryTarget> result = jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM delivery_targets WHERE target_id = ?", ROW_MAPPER, targetId);
        return result.stream().findFirst();
    }

    public List<DeliveryTarget> findByOwnerUserId(long ownerUserId) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM delivery_targets WHERE owner_user_id = ? ORDER BY target_id",
                ROW_MAPPER, ownerUserId);
    }

    /**
     * Returns all targets of one channel type in one lifecycle status
     * (e.g. every ACTIVE {@code SFTP_OUTBOX} target for the outbox drain
     * monitor), ordered by {@code target_id}.
     */
    public List<DeliveryTarget> findByChannelTypeAndStatus(ChannelType channelType, TargetStatus status) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM delivery_targets WHERE channel_type = ? AND status = ? ORDER BY target_id",
                ROW_MAPPER, channelType.dbValue(), status.dbValue());
    }

    /**
     * Returns the targets subscribed to the given source whose subscription
     * is enabled ({@code subscriptions.enabled = 1}).
     */
    public List<DeliveryTarget> findEnabledBySourceId(long sourceId) {
        return jdbcTemplate.query(
                "SELECT t.target_id, t.owner_user_id, t.label, t.channel_type, t.encrypted_config_json,"
                        + " t.status, t.created_at"
                        + " FROM delivery_targets t"
                        + " JOIN subscriptions s ON s.target_id = t.target_id"
                        + " WHERE s.source_id = ? AND s.enabled = 1"
                        + " ORDER BY t.target_id",
                ROW_MAPPER, sourceId);
    }

    /**
     * Replaces ONLY the encrypted config (status untouched) — used by channel
     * handlers to persist a rotated refresh token best-effort.
     *
     * @return number of affected rows (1 on success, 0 when the target does not exist)
     */
    public int updateEncryptedConfig(long targetId, String encryptedConfigJson) {
        return jdbcTemplate.update(
                "UPDATE delivery_targets SET encrypted_config_json = ? WHERE target_id = ?",
                encryptedConfigJson, targetId);
    }

    /**
     * Stores a fresh encrypted config and activates the target in one
     * statement (used after a successful channel re-authentication).
     *
     * @return number of affected rows (1 on success, 0 when the target does not exist)
     */
    public int updateEncryptedConfigAndActivate(long targetId, String encryptedConfigJson) {
        return jdbcTemplate.update(
                "UPDATE delivery_targets SET encrypted_config_json = ?, status = 'ACTIVE' WHERE target_id = ?",
                encryptedConfigJson, targetId);
    }

    /** @return number of affected rows */
    public int updateStatus(long targetId, TargetStatus status) {
        return jdbcTemplate.update(
                "UPDATE delivery_targets SET status = ? WHERE target_id = ?", status.dbValue(), targetId);
    }

    /** @return number of affected rows (1 on success, 0 when the target does not exist) */
    public int deleteById(long targetId) {
        return jdbcTemplate.update("DELETE FROM delivery_targets WHERE target_id = ?", targetId);
    }

    /** @return number of affected rows */
    public int updateLabel(long targetId, String label) {
        return jdbcTemplate.update(
                "UPDATE delivery_targets SET label = ? WHERE target_id = ?", label, targetId);
    }

    /**
     * Atomic config + label update with reactivation in ONE statement (L-1):
     * a refreshed token/path immediately brings an {@code AUTH_FAILED} /
     * {@code QUOTA_FULL} target back to {@code ACTIVE}.
     *
     * @return number of affected rows (1 on success, 0 when the target does not exist)
     */
    public int updateConfigLabelAndActivate(long targetId, String encryptedConfigJson, String label) {
        return jdbcTemplate.update(
                "UPDATE delivery_targets SET encrypted_config_json = ?, status = 'ACTIVE', label = ?"
                        + " WHERE target_id = ?",
                encryptedConfigJson, label, targetId);
    }

    /** Owner-scoped count (dashboard). */
    public long countByOwnerUserId(long ownerUserId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM delivery_targets WHERE owner_user_id = ?", Long.class, ownerUserId);
        return count == null ? 0 : count;
    }

    /** Owner-scoped status count (dashboard warning banners, SPEC.md 6.2). */
    public long countByOwnerUserIdAndStatus(long ownerUserId, TargetStatus status) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM delivery_targets WHERE owner_user_id = ? AND status = ?",
                Long.class, ownerUserId, status.dbValue());
        return count == null ? 0 : count;
    }
}
