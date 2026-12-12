package com.kidsnote.backup.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.core.io.DefaultResourceLoader;

/**
 * Tests the idempotent in-place upgrade of the {@code delivery_targets}
 * {@code channel_type} CHECK constraint to include {@code ONEDRIVE}
 * ({@link SqliteSchemaInitializer#migrateDeliveryTargetsChannelCheckIfNeeded()}):
 * a LEGACY database (old CHECK without ONEDRIVE, existing rows, and a child
 * FK row in {@code subscriptions}) is rebuilt inside one transaction with
 * {@code PRAGMA foreign_keys} toggled around it, preserving all data, then
 * accepts {@code ONEDRIVE} rows and has FK enforcement back ON afterwards.
 * Re-running the initializer is a no-op. No external network.
 */
class OnedriveChannelCheckMigrationTest {

    /** The pre-ONEDRIVE delivery_targets DDL (CHECK without 'ONEDRIVE'). */
    private static final String LEGACY_DELIVERY_TARGETS_DDL = """
            CREATE TABLE delivery_targets (
                target_id              INTEGER PRIMARY KEY AUTOINCREMENT,
                owner_user_id          INTEGER NOT NULL REFERENCES users (user_id),
                label                  TEXT,
                channel_type           TEXT    NOT NULL CHECK (channel_type IN ('SFTP_OUTBOX', 'NAVER_MYBOX', 'GOOGLE_DRIVE', 'TELEGRAM')),
                encrypted_config_json  TEXT    NOT NULL,
                status                 TEXT    NOT NULL CHECK (status IN ('ACTIVE', 'AUTH_FAILED', 'QUOTA_FULL', 'PAUSED')),
                created_at             TEXT    NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
            )""";

    private static final String USERS_DDL = """
            CREATE TABLE users (
                user_id         INTEGER PRIMARY KEY AUTOINCREMENT,
                username        TEXT    NOT NULL UNIQUE,
                password_hash   TEXT    NOT NULL,
                role            TEXT    NOT NULL CHECK (role IN ('ADMIN', 'USER')),
                alert_webhook_url TEXT,
                created_at      TEXT    NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
            )""";

    @TempDir
    Path tempDir;

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static String queryString(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }

    private static long queryLong(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }

    private static String pragma(Connection c, String name) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA " + name)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static void destroyQuietly(DataSource dataSource) {
        if (dataSource instanceof DisposableBean disposable) {
            try {
                disposable.destroy();
            } catch (Exception ignored) {
                // best-effort cleanup in tests
            }
        }
    }

    /** Builds a legacy database: users + old delivery_targets + one row + a subscriptions child row. */
    private DataSource legacyDataSource(String fileName) throws SQLException {
        DataSource ds = SQLiteConfig.createDataSource(tempDir.resolve(fileName).toString());
        try (Connection c = ds.getConnection()) {
            exec(c, USERS_DDL);
            exec(c, LEGACY_DELIVERY_TARGETS_DDL);
            exec(c, "CREATE INDEX idx_delivery_targets_owner ON delivery_targets (owner_user_id)");
            exec(c, "CREATE INDEX idx_delivery_targets_status ON delivery_targets (status)");
            exec(c, "CREATE TABLE subscriptions ("
                    + "source_id INTEGER NOT NULL, target_id INTEGER NOT NULL REFERENCES delivery_targets (target_id),"
                    + "enabled INTEGER NOT NULL CHECK (enabled IN (0, 1)), PRIMARY KEY (source_id, target_id))");
            exec(c, "INSERT INTO users (username, password_hash, role) VALUES ('legacy', 'h', 'USER')");
            exec(c, "INSERT INTO delivery_targets (owner_user_id, label, channel_type, encrypted_config_json, status)"
                    + " VALUES (1, 'old-mybox', 'NAVER_MYBOX', 'v1:legacy-ciphertext', 'ACTIVE')");
            // child FK row: a naive DROP TABLE with foreign_keys=ON would fail on this
            exec(c, "INSERT INTO subscriptions (source_id, target_id, enabled) VALUES (7, 1, 1)");
        }
        return ds;
    }

    @Test
    void legacyDatabaseIsUpgradedInPlacePreservingRowsAndForeignKeys() throws Exception {
        DataSource ds = legacyDataSource("legacy.db");
        try {
            // ONEDRIVE is rejected by the legacy CHECK constraint.
            try (Connection c = ds.getConnection()) {
                assertThrows(SQLException.class, () -> exec(c,
                        "INSERT INTO delivery_targets (owner_user_id, label, channel_type, encrypted_config_json, status)"
                                + " VALUES (1, 'x', 'ONEDRIVE', 'v1:x', 'ACTIVE')"));
            }

            // schema.sql (idempotent IF NOT EXISTS) + the CHECK upgrade migration
            new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();

            try (Connection c = ds.getConnection()) {
                String ddl = queryString(c,
                        "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'delivery_targets'");
                assertTrue(ddl.contains("'ONEDRIVE'"),
                        "CHECK constraint must contain ONEDRIVE after migration: " + ddl);
                // existing data preserved
                assertEquals(1, queryLong(c, "SELECT COUNT(*) FROM delivery_targets"));
                assertEquals("old-mybox",
                        queryString(c, "SELECT label FROM delivery_targets WHERE target_id = 1"));
                assertEquals("v1:legacy-ciphertext",
                        queryString(c, "SELECT encrypted_config_json FROM delivery_targets WHERE target_id = 1"));
                // child FK row preserved
                assertEquals(1, queryLong(c, "SELECT COUNT(*) FROM subscriptions WHERE target_id = 1"));
                // ONEDRIVE now accepted
                exec(c, "INSERT INTO delivery_targets (owner_user_id, label, channel_type, encrypted_config_json, status)"
                        + " VALUES (1, 'od', 'ONEDRIVE', 'v1:od-ciphertext', 'ACTIVE')");
                assertEquals(2, queryLong(c, "SELECT COUNT(*) FROM delivery_targets"));
                // indexes recreated on the rebuilt table
                assertEquals(1, queryLong(c,
                        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = 'idx_delivery_targets_owner'"));
                assertEquals(1, queryLong(c,
                        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = 'idx_delivery_targets_status'"));
                // FK enforcement is back ON and actually enforced again
                assertEquals("1", pragma(c, "foreign_keys"));
                assertThrows(SQLException.class, () -> exec(c,
                        "INSERT INTO subscriptions (source_id, target_id, enabled) VALUES (7, 999, 1)"));
            }
            // a fresh connection from the pool also has FK on (SQLiteConfig sets it per connection)
            try (Connection c = ds.getConnection()) {
                assertEquals("1", pragma(c, "foreign_keys"));
            }

            // idempotent: running the initializer again changes nothing
            new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();
            try (Connection c = ds.getConnection()) {
                assertEquals(2, queryLong(c, "SELECT COUNT(*) FROM delivery_targets"));
                assertEquals("old-mybox",
                        queryString(c, "SELECT label FROM delivery_targets WHERE target_id = 1"));
                String ddl = queryString(c,
                        "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'delivery_targets'");
                assertTrue(ddl.contains("'ONEDRIVE'"));
                assertEquals("1", pragma(c, "foreign_keys"));
            }
        } finally {
            destroyQuietly(ds);
        }
    }

    @Test
    void freshDatabaseAlreadyHasOnedriveAndMigrationIsANoOp() throws Exception {
        DataSource ds = SQLiteConfig.createDataSource(tempDir.resolve("fresh.db").toString());
        try {
            new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();
            try (Connection c = ds.getConnection()) {
                String ddl = queryString(c,
                        "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'delivery_targets'");
                assertTrue(ddl.contains("'ONEDRIVE'"), ddl);
                exec(c, "INSERT INTO users (username, password_hash, role) VALUES ('u', 'h', 'USER')");
                exec(c, "INSERT INTO delivery_targets (owner_user_id, label, channel_type, encrypted_config_json, status)"
                        + " VALUES (1, 'od', 'ONEDRIVE', 'v1:x', 'ACTIVE')");
                assertEquals(1, queryLong(c, "SELECT COUNT(*) FROM delivery_targets WHERE channel_type = 'ONEDRIVE'"));
                assertEquals("1", pragma(c, "foreign_keys"));
            }
            // second run: still fine (idempotent)
            new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();
            try (Connection c = ds.getConnection()) {
                assertEquals(1, queryLong(c, "SELECT COUNT(*) FROM delivery_targets"));
            }
        } finally {
            destroyQuietly(ds);
        }
    }
}
