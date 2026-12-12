package com.kidsnote.backup.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.DefaultResourceLoader;

class SqliteInitializationTest {

    private static final Set<String> EXPECTED_TABLES = Set.of(
            "users", "invite_codes", "kidsnote_sources", "delivery_targets",
            "subscriptions", "collected_photos", "delivery_jobs");

    private static final Set<String> EXPECTED_INDEXES = Set.of(
            "idx_invite_codes_used_by",
            "idx_kidsnote_sources_owner", "idx_kidsnote_sources_status",
            "idx_delivery_targets_owner", "idx_delivery_targets_status",
            "idx_subscriptions_target",
            "idx_delivery_jobs_status", "idx_delivery_jobs_target", "idx_delivery_jobs_next_retry");

    @TempDir
    Path tempDir;

    private DataSource newDataSource(String fileName) {
        return SQLiteConfig.createDataSource(tempDir.resolve(fileName).toString());
    }

    /** 테스트가 직접 만든 DataSource(특히 in-memory SingleConnectionDataSource)의 물리 커넥션을 정리한다. */
    private static void destroyQuietly(DataSource dataSource) {
        if (dataSource instanceof DisposableBean disposable) {
            try {
                disposable.destroy();
            } catch (Exception ignored) {
                // best-effort cleanup in tests
            }
        }
    }

    private static String pragma(Connection c, String name) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA " + name)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static long queryLong(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }

    private static String queryString(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }

    private static Set<String> tableNames(Connection c) throws SQLException {
        Set<String> names = new HashSet<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'")) {
            while (rs.next()) {
                names.add(rs.getString(1));
            }
        }
        return names;
    }

    private static Set<String> indexNames(Connection c) throws SQLException {
        Set<String> names = new HashSet<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index'")) {
            while (rs.next()) {
                names.add(rs.getString(1));
            }
        }
        return names;
    }

    private static List<String> columnNames(Connection c, String table) throws SQLException {
        List<String> columns = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                columns.add(rs.getString("name"));
            }
        }
        return columns;
    }

    private long insertUser(Connection c, String username) throws SQLException {
        exec(c, "INSERT INTO users (username, password_hash, role) VALUES ('" + username + "', 'h', 'USER')");
        return queryLong(c, "SELECT user_id FROM users WHERE username = '" + username + "'");
    }

    private long insertSource(Connection c, long ownerUserId) throws SQLException {
        exec(c, "INSERT INTO kidsnote_sources (owner_user_id, encrypted_child_id, encrypted_session_id, status)"
                + " VALUES (" + ownerUserId + ", 'enc-child', 'enc-session', 'ACTIVE')");
        return queryLong(c, "SELECT source_id FROM kidsnote_sources LIMIT 1");
    }

    private long insertTarget(Connection c, long ownerUserId, String channelType) throws SQLException {
        exec(c, "INSERT INTO delivery_targets (owner_user_id, label, channel_type, encrypted_config_json, status)"
                + " VALUES (" + ownerUserId + ", 't', '" + channelType + "', 'enc-cfg', 'ACTIVE')");
        return queryLong(c, "SELECT target_id FROM delivery_targets WHERE channel_type = '" + channelType + "'");
    }

    @Test
    void pragmasAreAppliedToEveryConnection() throws Exception {
        DataSource ds = newDataSource("pragmas.db");
        // 직렬로 여러 번 연결해도 모든 커넥션에 동일 PRAGMA가 적용되어야 한다
        for (int i = 0; i < 2; i++) {
            try (Connection c = ds.getConnection()) {
                assertEquals("wal", pragma(c, "journal_mode"), "journal_mode = WAL 이어야 한다");
                assertEquals("1", pragma(c, "foreign_keys"), "foreign_keys = ON (1) 이어야 한다");
                assertEquals("5000", pragma(c, "busy_timeout"), "busy_timeout = 5000 이어야 한다");
                assertEquals("1", pragma(c, "synchronous"), "synchronous = NORMAL(1) 이어야 한다");
            }
        }
    }

    @Test
    void parentDirectoriesAreCreatedAutomaticallyForFileDatabase() throws Exception {
        Path nested = tempDir.resolve("deep/nested/dir/app.db");
        assertFalse(Files.exists(nested));

        DataSource ds = SQLiteConfig.createDataSource(nested.toString());
        try (Connection c = ds.getConnection()) {
            exec(c, "CREATE TABLE IF NOT EXISTS _probe (x INTEGER)");
        }
        assertTrue(Files.exists(nested), "파일 DB의 부모 디렉터리가 자동 생성되어야 한다");
    }

    @Test
    void inMemoryDatabaseIsSupported() throws Exception {
        DataSource ds = SQLiteConfig.createDataSource(":memory:");
        try {
            try (Connection c = ds.getConnection()) {
                assertEquals("1", pragma(c, "foreign_keys"));
                exec(c, "CREATE TABLE IF NOT EXISTS _probe (x INTEGER)");
            }
        } finally {
            destroyQuietly(ds);
        }
    }

    /** P0-1 ([H-1] 회귀): :memory: DB는 스키마 초기화 후에도 새 getConnection()에서 테이블/데이터가 유지되어야 한다. */
    @Test
    void inMemorySchemaAndDataSurviveAcrossNewConnections() throws Exception {
        DataSource ds = SQLiteConfig.createDataSource(":memory:");
        try {
            new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();

            // initializer가 사용한 커넥션이 닫힌 뒤의 "새로운" getConnection()에서도
            try (Connection c = ds.getConnection()) {
                assertTrue(tableNames(c).containsAll(EXPECTED_TABLES), ":memory:에도 7개 테이블이 존재해야 한다");
                exec(c, "INSERT INTO users (username, password_hash, role) VALUES ('mem', 'h', 'USER')");
                assertEquals(1, queryLong(c, "SELECT COUNT(*) FROM users WHERE username = 'mem'"));
            }
            // 단일 물리 커넥션이 유지되므로 두 번째 getConnection()에서도 데이터가 보여야 한다
            try (Connection c = ds.getConnection()) {
                assertTrue(tableNames(c).containsAll(EXPECTED_TABLES));
                assertEquals(1, queryLong(c, "SELECT COUNT(*) FROM users WHERE username = 'mem'"),
                        "단일 물리 커넥션 유지(suppressClose)로 :memory: 데이터가 보존되어야 한다");
            }
        } finally {
            destroyQuietly(ds);
        }
    }

    @Test
    void schemaCreatesAllSevenTablesWithoutKidsnoteCredentialColumns() throws Exception {
        DataSource ds = newDataSource("schema.db");
        new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();

        try (Connection c = ds.getConnection()) {
            Set<String> tables = tableNames(c);
            assertTrue(tables.containsAll(EXPECTED_TABLES), "7개 테이블이 모두 생성되어야 한다. 현재: " + tables);

            List<String> sourceColumns = columnNames(c, "kidsnote_sources");
            assertFalse(sourceColumns.isEmpty());
            for (String column : sourceColumns) {
                String lower = column.toLowerCase(Locale.ROOT);
                assertFalse(lower.contains("username") || lower.contains("email") || lower.contains("password"),
                        "kidsnote_sources에 키즈노트 계정(username/email/password) 컬럼이 존재하면 안 된다: " + column);
            }

            Set<String> indexes = indexNames(c);
            assertTrue(indexes.containsAll(EXPECTED_INDEXES), "선언된 인덱스가 생성되어야 한다. 현재: " + indexes);
            assertFalse(indexes.contains("idx_collected_photos_source"),
                    "UNIQUE(source_id, image_id)와 중복되는 인덱스는 제거되어야 한다");
        }
    }

    @Test
    void initializationIsIdempotentAndPreservesExistingData() throws Exception {
        DataSource ds = newDataSource("idempotent.db");
        SqliteSchemaInitializer initializer = new SqliteSchemaInitializer(ds, new DefaultResourceLoader());
        initializer.initialize();

        try (Connection c = ds.getConnection()) {
            exec(c, "INSERT INTO users (username, password_hash, role) VALUES ('alice', 'bcrypt-hash', 'ADMIN')");
        }

        initializer.initialize(); // 재실행해도 기존 데이터가 보존되어야 한다

        try (Connection c = ds.getConnection()) {
            assertEquals(1, queryLong(c, "SELECT COUNT(*) FROM users WHERE username = 'alice'"),
                    "스키마 재초기화 후에도 기존 데이터가 보존되어야 한다");
            assertTrue(tableNames(c).containsAll(EXPECTED_TABLES));
        }
    }

    @Test
    void foreignKeyUniqueAndCheckConstraintsAreEnforced() throws Exception {
        DataSource ds = newDataSource("constraints.db");
        new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();

        try (Connection c = ds.getConnection()) {
            exec(c, "INSERT INTO users (username, password_hash, role) VALUES ('alice', 'h', 'ADMIN')");
            long userId = queryLong(c, "SELECT user_id FROM users WHERE username = 'alice'");

            // CHECK: users.role
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO users (username, password_hash, role) VALUES ('bob', 'h', 'SUPERUSER')"));
            // UNIQUE: users.username
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO users (username, password_hash, role) VALUES ('alice', 'h', 'USER')"));

            // FK: kidsnote_sources.owner_user_id
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO kidsnote_sources (owner_user_id, encrypted_child_id, encrypted_session_id, status)"
                            + " VALUES (999999, 'x', 'y', 'ACTIVE')"));
            // CHECK: kidsnote_sources.status
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO kidsnote_sources (owner_user_id, encrypted_child_id, encrypted_session_id, status)"
                            + " VALUES (" + userId + ", 'x', 'y', 'BROKEN')"));
            long sourceId = insertSource(c, userId);

            // CHECK: delivery_targets.channel_type
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO delivery_targets (owner_user_id, channel_type, encrypted_config_json, status)"
                            + " VALUES (" + userId + ", 'SMS', 'cfg', 'ACTIVE')"));
            long targetId = insertTarget(c, userId, "SFTP_OUTBOX");

            // subscriptions: PK(source_id, target_id)
            exec(c, "INSERT INTO subscriptions (source_id, target_id, enabled) VALUES (" + sourceId + ", " + targetId + ", 1)");
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO subscriptions (source_id, target_id, enabled) VALUES (" + sourceId + ", " + targetId + ", 0)"));
            // FK: subscriptions.source_id
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO subscriptions (source_id, target_id, enabled) VALUES (999999, " + targetId + ", 1)"));

            exec(c, "INSERT INTO collected_photos (source_id, image_id) VALUES (" + sourceId + ", 'img-1')");
            // UNIQUE: collected_photos(source_id, image_id)
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO collected_photos (source_id, image_id) VALUES (" + sourceId + ", 'img-1')"));
            long photoId = queryLong(c, "SELECT photo_id FROM collected_photos WHERE image_id = 'img-1'");
            exec(c, "INSERT INTO collected_photos (source_id, image_id) VALUES (" + sourceId + ", 'img-2')");
            long photoId2 = queryLong(c, "SELECT photo_id FROM collected_photos WHERE image_id = 'img-2'");

            exec(c, "INSERT INTO delivery_jobs (photo_id, target_id, status) VALUES (" + photoId + ", " + targetId + ", 'PENDING')");
            // UNIQUE: delivery_jobs(photo_id, target_id)
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO delivery_jobs (photo_id, target_id, status) VALUES (" + photoId + ", " + targetId + ", 'FAILED')"));
            // CHECK: delivery_jobs.status
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO delivery_jobs (photo_id, target_id, status) VALUES (" + photoId2 + ", " + targetId + ", 'BOGUS')"));
            // FK: delivery_jobs.photo_id
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO delivery_jobs (photo_id, target_id, status) VALUES (999999, " + targetId + ", 'PENDING')"));
        }
    }

    /** P0-2 ([M-1] 수정): subscriptions.enabled CHECK는 기존 PK와 겹치지 않는 새 (sourceId, targetId2) 쌍으로 검증한다. */
    @Test
    void subscriptionsEnabledCheckUsesDistinctPair() throws Exception {
        DataSource ds = newDataSource("subscriptions-check.db");
        new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();

        try (Connection c = ds.getConnection()) {
            long userId = insertUser(c, "alice");
            long sourceId = insertSource(c, userId);
            long targetId1 = insertTarget(c, userId, "SFTP_OUTBOX");
            long targetId2 = insertTarget(c, userId, "NAVER_MYBOX");

            exec(c, "INSERT INTO subscriptions (source_id, target_id, enabled) VALUES ("
                    + sourceId + ", " + targetId1 + ", 1)");

            // 새 쌍(sourceId, targetId2)로 CHECK 검증: enabled = 2 실패
            SQLException ex2 = assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO subscriptions (source_id, target_id, enabled) VALUES ("
                            + sourceId + ", " + targetId2 + ", 2)"));
            assertTrue(ex2.getMessage() != null && ex2.getMessage().contains("CHECK"),
                    "CHECK 제약 위반 메시지여야 한다: " + ex2.getMessage());
            // enabled = -1 실패
            SQLException exNeg = assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO subscriptions (source_id, target_id, enabled) VALUES ("
                            + sourceId + ", " + targetId2 + ", -1)"));
            assertTrue(exNeg.getMessage() != null && exNeg.getMessage().contains("CHECK"),
                    "CHECK 제약 위반 메시지여야 한다: " + exNeg.getMessage());
            // enabled = 0 은 성공
            exec(c, "INSERT INTO subscriptions (source_id, target_id, enabled) VALUES ("
                    + sourceId + ", " + targetId2 + ", 0)");
            assertEquals(0, queryLong(c, "SELECT enabled FROM subscriptions WHERE source_id = " + sourceId
                    + " AND target_id = " + targetId2));
        }
    }

    /** P1-4: invite_codes / delivery_targets 의 PK·FK·CHECK 제약을 검증한다. */
    @Test
    void inviteCodesAndDeliveryTargetsConstraints() throws Exception {
        DataSource ds = newDataSource("invite-targets.db");
        new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();

        try (Connection c = ds.getConnection()) {
            long alice = insertUser(c, "alice");
            long bob = insertUser(c, "bob");

            exec(c, "INSERT INTO invite_codes (code, created_by) VALUES ('CODE1', " + alice + ")");
            // PK: code 중복
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO invite_codes (code, created_by) VALUES ('CODE1', " + alice + ")"));
            // FK: 없는 created_by
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO invite_codes (code, created_by) VALUES ('CODE2', 999999)"));
            // used_by = NULL 허용
            assertEquals(1, queryLong(c, "SELECT COUNT(*) FROM invite_codes WHERE code = 'CODE1' AND used_by IS NULL"));
            // FK: 없는 used_by
            assertThrows(SQLException.class, () -> exec(c,
                    "UPDATE invite_codes SET used_by = 999999 WHERE code = 'CODE1'"));
            // 정상 used_by
            exec(c, "UPDATE invite_codes SET used_by = " + bob + " WHERE code = 'CODE1'");
            assertEquals(bob, queryLong(c, "SELECT used_by FROM invite_codes WHERE code = 'CODE1'"));

            // FK: delivery_targets.owner_user_id
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO delivery_targets (owner_user_id, channel_type, encrypted_config_json, status)"
                            + " VALUES (999999, 'SFTP_OUTBOX', 'x', 'ACTIVE')"));
            // CHECK: delivery_targets.status
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO delivery_targets (owner_user_id, channel_type, encrypted_config_json, status)"
                            + " VALUES (" + alice + ", 'NAVER_MYBOX', 'x', 'BROKEN')"));
        }
    }

    /** P1-4: 나머지 FK(구독 target, 사진 source, 잡 target) 및 retry_count CHECK를 검증한다. */
    @Test
    void remainingForeignKeysAndRetryCountCheck() throws Exception {
        DataSource ds = newDataSource("remaining-fk.db");
        new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();

        try (Connection c = ds.getConnection()) {
            long userId = insertUser(c, "alice");
            long sourceId = insertSource(c, userId);
            long targetId = insertTarget(c, userId, "SFTP_OUTBOX");

            // FK: subscriptions.target_id
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO subscriptions (source_id, target_id, enabled) VALUES (" + sourceId + ", 999999, 1)"));
            // FK: collected_photos.source_id
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO collected_photos (source_id, image_id) VALUES (999999, 'img-x')"));

            exec(c, "INSERT INTO collected_photos (source_id, image_id) VALUES (" + sourceId + ", 'img-1')");
            long photoId = queryLong(c, "SELECT photo_id FROM collected_photos WHERE image_id = 'img-1'");

            // FK: delivery_jobs.target_id
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO delivery_jobs (photo_id, target_id, status) VALUES (" + photoId + ", 999999, 'PENDING')"));
            // CHECK: delivery_jobs.retry_count >= 0
            SQLException ex = assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO delivery_jobs (photo_id, target_id, status, retry_count) VALUES ("
                            + photoId + ", " + targetId + ", 'PENDING', -1)"));
            assertTrue(ex.getMessage() != null && ex.getMessage().contains("CHECK"),
                    "CHECK 제약 위반 메시지여야 한다: " + ex.getMessage());
            exec(c, "INSERT INTO delivery_jobs (photo_id, target_id, status, retry_count) VALUES ("
                    + photoId + ", " + targetId + ", 'PENDING', 0)");
        }
    }

    /** P1-4: NOT NULL 제약과 created_at/updated_at/retry_count 기본값을 검증한다. */
    @Test
    void notNullConstraintsAndColumnDefaults() throws Exception {
        DataSource ds = newDataSource("notnull-defaults.db");
        new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();

        try (Connection c = ds.getConnection()) {
            long userId = insertUser(c, "alice");
            long sourceId = insertSource(c, userId);
            long targetId = insertTarget(c, userId, "SFTP_OUTBOX");

            // NOT NULL: users.username / password_hash
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO users (username, password_hash, role) VALUES (NULL, 'h', 'USER')"));
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO users (username, role) VALUES ('nopw', 'USER')"));
            // NOT NULL: kidsnote_sources.encrypted_child_id
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO kidsnote_sources (owner_user_id, encrypted_session_id, status) VALUES ("
                            + userId + ", 's', 'ACTIVE')"));
            // NOT NULL: kidsnote_sources.encrypted_session_id
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO kidsnote_sources (owner_user_id, encrypted_child_id, status) VALUES ("
                            + userId + ", 'c', 'ACTIVE')"));
            // NOT NULL: delivery_targets.encrypted_config_json
            assertThrows(SQLException.class, () -> exec(c,
                    "INSERT INTO delivery_targets (owner_user_id, channel_type, status) VALUES ("
                            + userId + ", 'SFTP_OUTBOX', 'ACTIVE')"));

            // 기본값: users.created_at
            String createdAt = queryString(c, "SELECT created_at FROM users WHERE user_id = " + userId);
            assertTrue(createdAt != null && createdAt.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"),
                    "created_at 기본값이 ISO-8601 형식이어야 한다: " + createdAt);

            // 기본값: delivery_jobs.retry_count = 0, updated_at 자동 설정
            exec(c, "INSERT INTO collected_photos (source_id, image_id) VALUES (" + sourceId + ", 'img-1')");
            long photoId = queryLong(c, "SELECT photo_id FROM collected_photos WHERE image_id = 'img-1'");
            exec(c, "INSERT INTO delivery_jobs (photo_id, target_id, status) VALUES (" + photoId + ", " + targetId + ", 'PENDING')");
            assertEquals(0, queryLong(c, "SELECT retry_count FROM delivery_jobs WHERE photo_id = " + photoId));
            String updatedAt = queryString(c, "SELECT updated_at FROM delivery_jobs WHERE photo_id = " + photoId);
            assertTrue(updatedAt != null && updatedAt.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"),
                    "updated_at 기본값이 ISO-8601 형식이어야 한다: " + updatedAt);
        }
    }

    /** P2-7: blank path는 IllegalArgumentException. */
    @Test
    void blankPathsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> SQLiteConfig.createDataSource(null));
        assertThrows(IllegalArgumentException.class, () -> SQLiteConfig.createDataSource(""));
        assertThrows(IllegalArgumentException.class, () -> SQLiteConfig.createDataSource("   "));
    }

    /** P2-7: 부모 경로가 일반 파일이면 IllegalStateException. */
    @Test
    void parentPathBeingRegularFileIsRejected() throws Exception {
        Path blocker = tempDir.resolve("blocker");
        Files.writeString(blocker, "not a directory");
        Path child = blocker.resolve("child.db");
        assertThrows(IllegalStateException.class, () -> SQLiteConfig.createDataSource(child.toString()));
    }

    /** P2-7: file: URI + mode=memory는 in-memory로 취급해 파일/디렉터리를 만들지 않는다. */
    @Test
    void fileUriWithModeMemoryIsTreatedAsInMemory() throws Exception {
        Path base = tempDir.resolve("memuri");
        String uri = "file:" + base + "?mode=memory&cache=shared";
        DataSource ds = SQLiteConfig.createDataSource(uri);
        try {
            new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();

            try (Connection c = ds.getConnection()) {
                assertEquals("memory", pragma(c, "journal_mode"), "mode=memory DB는 journal_mode가 memory 여야 한다");
                assertEquals("1", pragma(c, "foreign_keys"));
                assertTrue(tableNames(c).containsAll(EXPECTED_TABLES));
            }
            // 새 커넥션에서도 스키마 유지 (단일 물리 커넥션)
            try (Connection c = ds.getConnection()) {
                assertTrue(tableNames(c).containsAll(EXPECTED_TABLES));
            }
            assertFalse(Files.exists(base), "mode=memory URI에 대해 파일/디렉터리가 생성되면 안 된다");
        } finally {
            destroyQuietly(ds);
        }
    }

    /** P2-7: WAL 모드에서는 커넥션 A의 쓰기 트랜잭션 중에도 커넥션 B의 SELECT가 성공해야 한다. */
    @Test
    void walAllowsConcurrentReadDuringWriteTransaction() throws Exception {
        DataSource ds = newDataSource("wal-concurrent.db");
        new SqliteSchemaInitializer(ds, new DefaultResourceLoader()).initialize();

        try (Connection writer = ds.getConnection()) {
            writer.setAutoCommit(false);
            exec(writer, "INSERT INTO users (username, password_hash, role) VALUES ('walwriter', 'h', 'USER')");
            // 아직 커밋 전: 다른 커넥션에서 SELECT가 차단되지 않고 성공해야 한다 (WAL)
            try (Connection reader = ds.getConnection()) {
                assertEquals(0, queryLong(reader, "SELECT COUNT(*) FROM users WHERE username = 'walwriter'"),
                        "커밋 전 데이터는 보이면 안 되지만 SELECT 자체는 성공해야 한다");
            }
            writer.commit();
        }
        try (Connection reader = ds.getConnection()) {
            assertEquals(1, queryLong(reader, "SELECT COUNT(*) FROM users WHERE username = 'walwriter'"),
                    "커밋 후에는 다른 커넥션에서 데이터가 보여야 한다");
        }
    }

    /** SqliteSchemaInitializer는 단일 트랜잭션으로 실행되므로, 중간 실패 시 선행 DDL까지 롤백되어야 한다. */
    @Test
    void schemaInitializationRollsBackAtomicallyOnFailure() throws Exception {
        DataSource ds = newDataSource("atomic-rollback.db");
        String script = "CREATE TABLE IF NOT EXISTS should_rollback (id INTEGER PRIMARY KEY);\n"
                + "THIS IS NOT VALID SQL;\n";
        SqliteSchemaInitializer initializer =
                new SqliteSchemaInitializer(ds, new ByteArrayResource(script.getBytes(StandardCharsets.UTF_8)));

        assertThrows(RuntimeException.class, initializer::initialize);
        try (Connection c = ds.getConnection()) {
            assertFalse(tableNames(c).contains("should_rollback"),
                    "중간 실패 시 선행 CREATE TABLE까지 롤백되어 존재하지 않아야 한다");
        }
    }
}
