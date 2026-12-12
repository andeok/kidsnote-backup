package com.kidsnote.backup.config;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Applies {@code classpath:schema.sql} using Spring's built-in
 * {@link ResourceDatabasePopulator} (safe statement splitting / comment
 * handling) inside a single transaction, so initialization is atomic.
 *
 * <p>Every statement in the schema is written with {@code IF NOT EXISTS}, so
 * initialization is idempotent and preserves existing data on restart.</p>
 *
 * <p>This initializer is invoked by {@link SQLiteConfig#dataSource} while the
 * {@link DataSource} bean is being created, which guarantees that any other
 * bean consuming the {@code DataSource} (JdbcTemplate, repositories, ...) is
 * only created after the schema exists. Only the script location is logged,
 * never any row data.</p>
 *
 * <p>In addition to schema.sql, {@link #initialize()} runs an idempotent
 * in-place upgrade of the {@code delivery_targets} table when an older database
 * was created before {@code ONEDRIVE} was added to its {@code channel_type}
 * CHECK constraint (see {@link #migrateDeliveryTargetsChannelCheckIfNeeded()}).</p>
 */
public class SqliteSchemaInitializer {

    private static final Logger log = LoggerFactory.getLogger(SqliteSchemaInitializer.class);

    private static final String DELIVERY_TARGETS = "delivery_targets";
    /** Marker looked up in the stored DDL to decide whether the CHECK upgrade already ran. */
    private static final String ONEDRIVE_CHECK_MARKER = "'ONEDRIVE'";

    /**
     * DDL of {@code delivery_targets} with the current channel_type CHECK —
     * must stay in sync with schema.sql section 4.4.
     */
    private static final String DELIVERY_TARGETS_DDL = """
            CREATE TABLE delivery_targets_migrated (
                target_id              INTEGER PRIMARY KEY AUTOINCREMENT,
                owner_user_id          INTEGER NOT NULL REFERENCES users (user_id),
                label                  TEXT,
                channel_type           TEXT    NOT NULL CHECK (channel_type IN ('SFTP_OUTBOX', 'NAVER_MYBOX', 'ONEDRIVE', 'GOOGLE_DRIVE', 'TELEGRAM')),
                encrypted_config_json  TEXT    NOT NULL,
                status                 TEXT    NOT NULL CHECK (status IN ('ACTIVE', 'AUTH_FAILED', 'QUOTA_FULL', 'PAUSED')),
                created_at             TEXT    NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
            )""";

    private final DataSource dataSource;
    private final Resource schema;

    public SqliteSchemaInitializer(DataSource dataSource, ResourceLoader resourceLoader) {
        this(dataSource, resourceLoader.getResource("classpath:schema.sql"));
    }

    public SqliteSchemaInitializer(DataSource dataSource, Resource schema) {
        this.dataSource = dataSource;
        this.schema = schema;
    }

    /**
     * Executes every statement in schema.sql within a single transaction, then
     * upgrades an outdated {@code delivery_targets} CHECK constraint if needed.
     */
    public void initialize() {
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator(schema);
        populator.setSqlScriptEncoding("UTF-8");
        TransactionTemplate transaction =
                new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        transaction.executeWithoutResult(
                status -> DatabasePopulatorUtils.execute(populator, dataSource));
        log.info("SQLite schema initialized atomically from {}", schema.getDescription());
        migrateDeliveryTargetsChannelCheckIfNeeded();
    }

    /**
     * Idempotent upgrade for databases created before {@code ONEDRIVE} was a
     * legal {@code channel_type}: reads the stored DDL from {@code sqlite_master}
     * and, when the CHECK constraint lacks {@code 'ONEDRIVE'}, rebuilds the
     * {@code delivery_targets} table (and its two indexes) inside ONE
     * transaction while preserving every existing row.
     *
     * <p>SQLite makes {@code PRAGMA foreign_keys} a NO-OP inside a transaction,
     * so FK enforcement is switched OFF before the rebuild transaction starts
     * and switched back ON right after it commits (a plain {@code DROP TABLE}
     * with FK enforcement on would otherwise fail on referencing rows in
     * {@code subscriptions}/{@code delivery_jobs}). No row data is ever logged.</p>
     */
    public void migrateDeliveryTargetsChannelCheckIfNeeded() {
        try (Connection connection = dataSource.getConnection()) {
            exec(connection, "PRAGMA foreign_keys = OFF");
            boolean migrated;
            try {
                connection.setAutoCommit(false);
                try {
                    migrated = rebuildDeliveryTargetsIfOutdated(connection);
                    connection.commit();
                } catch (Exception e) {
                    try {
                        connection.rollback();
                    } catch (SQLException rollbackFailure) {
                        // best-effort; the original failure is the interesting one
                    }
                    throw e;
                }
            } finally {
                connection.setAutoCommit(true);
                // FK enforcement must be back ON for every later statement on this connection.
                exec(connection, "PRAGMA foreign_keys = ON");
            }
            if (migrated) {
                log.info("Upgraded delivery_targets.channel_type CHECK constraint to include ONEDRIVE"
                        + " (existing rows preserved)");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to migrate the delivery_targets table", e);
        }
    }

    /** @return true when the table was rebuilt */
    private static boolean rebuildDeliveryTargetsIfOutdated(Connection connection) throws SQLException {
        String ddl = null;
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = '" + DELIVERY_TARGETS + "'")) {
            if (rs.next()) {
                ddl = rs.getString(1);
            }
        }
        if (ddl == null || ddl.contains(ONEDRIVE_CHECK_MARKER)) {
            return false; // table absent (custom test schema) or already upgraded — idempotent no-op
        }
        exec(connection, DELIVERY_TARGETS_DDL);
        exec(connection, "INSERT INTO delivery_targets_migrated"
                + " (target_id, owner_user_id, label, channel_type, encrypted_config_json, status, created_at)"
                + " SELECT target_id, owner_user_id, label, channel_type, encrypted_config_json, status, created_at"
                + " FROM " + DELIVERY_TARGETS);
        exec(connection, "DROP TABLE " + DELIVERY_TARGETS);
        exec(connection, "ALTER TABLE delivery_targets_migrated RENAME TO " + DELIVERY_TARGETS);
        // The DROP removed the old indexes; recreate them on the renamed table.
        exec(connection, "CREATE INDEX IF NOT EXISTS idx_delivery_targets_owner ON " + DELIVERY_TARGETS + " (owner_user_id)");
        exec(connection, "CREATE INDEX IF NOT EXISTS idx_delivery_targets_status ON " + DELIVERY_TARGETS + " (status)");
        return true;
    }

    private static void exec(Connection connection, String sql) throws SQLException {
        try (Statement st = connection.createStatement()) {
            st.execute(sql);
        }
    }
}
