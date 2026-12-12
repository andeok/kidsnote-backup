package com.kidsnote.backup.repository;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.kidsnote.backup.domain.InviteCode;

/**
 * JDBC repository for {@code invite_codes} (SPEC.md 4.2).
 *
 * <p>Pure {@link JdbcTemplate} over SQLite (AGENTS.md 1.3). The invite
 * {@code code} is a bearer credential: it is never logged and only ever bound
 * as a {@code ?} parameter. No {@code @Transactional(readOnly = true)} on
 * simple reads (lock-contention avoidance, see {@link UserRepository}).</p>
 *
 * <p>The table has no explicit INTEGER PRIMARY KEY column, so SQLite assigns
 * its built-in {@code rowid}; {@link InviteCodeRow} exposes it as an opaque
 * {@code id} for admin list/delete operations (schema.sql stays untouched).</p>
 */
@Repository
public class InviteCodeRepository {

    private static final String COLUMNS = "code, created_by, used_by, expires_at, created_at";

    private static final String COLUMNS_WITH_ID = "rowid AS id, " + COLUMNS;

    private static final RowMapper<InviteCode> ROW_MAPPER = (rs, rowNum) -> new InviteCode(
            rs.getString("code"),
            rs.getLong("created_by"),
            rs.getObject("used_by") == null ? null : rs.getLong("used_by"),
            TimestampCodec.parse(rs.getString("expires_at")),
            TimestampCodec.parse(rs.getString("created_at")));

    private static final RowMapper<InviteCodeRow> ROW_WITH_ID_MAPPER = (rs, rowNum) -> new InviteCodeRow(
            rs.getLong("id"),
            new InviteCode(
                    rs.getString("code"),
                    rs.getLong("created_by"),
                    rs.getObject("used_by") == null ? null : rs.getLong("used_by"),
                    TimestampCodec.parse(rs.getString("expires_at")),
                    TimestampCodec.parse(rs.getString("created_at"))));

    /**
     * A stored invite code together with its opaque SQLite {@code rowid}.
     * The {@code id} is only used in admin URLs ({@code DELETE /api/admin/invite-codes/{id}});
     * the plaintext {@code code} inside must still never be exposed outside the
     * one-time creation response.
     */
    public record InviteCodeRow(long id, InviteCode inviteCode) {

        @Override
        public String toString() {
            return "InviteCodeRow[id=" + id + ", inviteCode=" + inviteCode + "]";
        }
    }

    private final JdbcTemplate jdbcTemplate;

    public InviteCodeRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Inserts an invite code; the returned record carries the DB-side
     * {@code created_at} default. {@code expiresAt == null} means the code
     * never expires.
     */
    public InviteCode insert(InviteCode inviteCode) {
        jdbcTemplate.update(
                "INSERT INTO invite_codes (code, created_by, used_by, expires_at) VALUES (?, ?, ?, ?)",
                inviteCode.code(),
                inviteCode.createdBy(),
                inviteCode.usedBy(),
                inviteCode.expiresAt() == null ? null : TimestampCodec.format(inviteCode.expiresAt()));
        return findByCode(inviteCode.code())
                .orElseThrow(() -> new IllegalStateException("Inserted invite code not readable"));
    }

    public Optional<InviteCode> findByCode(String code) {
        List<InviteCode> result = jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM invite_codes WHERE code = ?", ROW_MAPPER, code);
        return result.stream().findFirst();
    }

    /**
     * Atomically consumes an invite code in a single conditional UPDATE.
     *
     * <p>The WHERE clause requires the code to be unused and not expired.
     * Because {@code expires_at} is nullable in schema.sql (NULL = never
     * expires), the expiry check is {@code (expires_at IS NULL OR expires_at > ?)};
     * a plain {@code expires_at > ?} would evaluate to NULL for never-expiring
     * codes and make them permanently unusable.</p>
     *
     * @return {@code true} iff exactly one row was updated (code was available and
     *         has now been marked used); {@code false} for already-used or expired codes
     */
    public boolean markUsedIfAvailable(String code, long usedByUserId, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        int updated = jdbcTemplate.update(
                "UPDATE invite_codes SET used_by = ?"
                        + " WHERE code = ? AND used_by IS NULL AND (expires_at IS NULL OR expires_at > ?)",
                usedByUserId, code, TimestampCodec.format(now));
        return updated == 1;
    }

    public List<InviteCode> findAllOrderByCreatedAtDesc() {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM invite_codes ORDER BY created_at DESC, code ASC", ROW_MAPPER);
    }

    /** All invite codes with their opaque {@code rowid}, newest first (rowid breaks created_at ties). */
    public List<InviteCodeRow> findAllWithIdOrderByCreatedAtDesc() {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS_WITH_ID + " FROM invite_codes ORDER BY created_at DESC, rowid DESC",
                ROW_WITH_ID_MAPPER);
    }

    /** Looks up a single invite code by its opaque {@code rowid}. */
    public Optional<InviteCodeRow> findById(long id) {
        List<InviteCodeRow> result = jdbcTemplate.query(
                "SELECT " + COLUMNS_WITH_ID + " FROM invite_codes WHERE rowid = ?", ROW_WITH_ID_MAPPER, id);
        return result.stream().findFirst();
    }

    /**
     * Atomically deletes an invite code in a single conditional DELETE —
     * only when it has never been used ({@code used_by IS NULL}).
     *
     * @return {@code true} iff exactly one row was deleted (the code existed and was unused);
     *         {@code false} for already-used or non-existent ids
     */
    public boolean deleteUnusedById(long id) {
        int updated = jdbcTemplate.update(
                "DELETE FROM invite_codes WHERE rowid = ? AND used_by IS NULL", id);
        return updated == 1;
    }
}
