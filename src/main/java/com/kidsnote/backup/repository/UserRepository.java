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

import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;

/**
 * JDBC repository for {@code users} (SPEC.md 4.1).
 *
 * <p>Pure {@link JdbcTemplate} over SQLite (AGENTS.md 1.3): no JPA/Hibernate,
 * no external cache, every statement uses {@code ?} parameter binding, and
 * timestamps are written in the fixed-width UTC format of schema.sql. Simple
 * reads are intentionally NOT annotated with {@code @Transactional(readOnly =
 * true)} to avoid lock contention with the IMMEDIATE write transactions of
 * the batch jobs. Sensitive values ({@code password_hash},
 * {@code alert_webhook_url}) are never logged.</p>
 */
@Repository
public class UserRepository {

    private static final String COLUMNS =
            "user_id, username, password_hash, role, alert_webhook_url, created_at";

    private static final RowMapper<User> ROW_MAPPER = (rs, rowNum) -> new User(
            rs.getLong("user_id"),
            rs.getString("username"),
            rs.getString("password_hash"),
            UserRole.fromDb(rs.getString("role")),
            rs.getString("alert_webhook_url"),
            TimestampCodec.parse(rs.getString("created_at")));

    private final JdbcTemplate jdbcTemplate;

    public UserRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Inserts a user. The {@code userId} component of the given record is
     * ignored; the returned record carries the generated {@code user_id} and
     * the DB-side {@code created_at} default.
     */
    public User insert(User user) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO users (username, password_hash, role, alert_webhook_url) VALUES (?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, user.username());
            ps.setString(2, user.passwordHash());
            ps.setString(3, user.role().dbValue());
            ps.setString(4, user.alertWebhookUrl());
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Insert into users did not return a generated key");
        }
        long generatedId = key.longValue();
        return findById(generatedId)
                .orElseThrow(() -> new IllegalStateException("Inserted user not readable, user_id=" + generatedId));
    }

    public Optional<User> findById(long userId) {
        return queryOne("SELECT " + COLUMNS + " FROM users WHERE user_id = ?", ROW_MAPPER, userId);
    }

    public Optional<User> findByUsername(String username) {
        return queryOne("SELECT " + COLUMNS + " FROM users WHERE username = ?", ROW_MAPPER, username);
    }

    public List<User> findAll() {
        return jdbcTemplate.query("SELECT " + COLUMNS + " FROM users ORDER BY user_id", ROW_MAPPER);
    }

    public long count() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM users", Long.class);
        return count == null ? 0 : count;
    }

    /** @return number of affected rows (1 on success, 0 when the user does not exist) */
    public int updateAlertWebhookUrl(long userId, String alertWebhookUrl) {
        return jdbcTemplate.update(
                "UPDATE users SET alert_webhook_url = ? WHERE user_id = ?", alertWebhookUrl, userId);
    }

    /**
     * Replaces the stored BCrypt hash. Only a hash may ever be passed here —
     * never a raw password (AGENTS.md 1.1).
     *
     * @return number of affected rows (1 on success, 0 when the user does not exist)
     */
    public int updatePasswordHash(long userId, String passwordHash) {
        return jdbcTemplate.update(
                "UPDATE users SET password_hash = ? WHERE user_id = ?", passwordHash, userId);
    }

    private <T> Optional<T> queryOne(String sql, RowMapper<T> rowMapper, Object... args) {
        List<T> result = jdbcTemplate.query(sql, rowMapper, args);
        return result.stream().findFirst();
    }
}
