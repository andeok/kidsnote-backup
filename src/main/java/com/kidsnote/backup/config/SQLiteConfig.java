package com.kidsnote.backup.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;

import javax.sql.DataSource;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Lightweight SQLite {@link DataSource} for a 1GB RAM VM (AGENTS.md 1.3):
 * a raw {@code SQLiteDataSource} + {@code SQLiteConfig} with no connection pool
 * on top. Every physical connection opened through this data source gets the
 * same PRAGMAs applied by sqlite-jdbc itself, so behaviour is consistent
 * across all connections.
 *
 * <p>The schema is initialized inside the {@link #dataSource} bean factory
 * method (via {@link SqliteSchemaInitializer}), so every bean that consumes the
 * {@link DataSource} (e.g. the auto-configured {@code JdbcTemplate}) can only be
 * created after the schema exists.</p>
 */
@Configuration
public class SQLiteConfig {

    @Bean
    public DataSource dataSource(SqliteProperties properties, ResourceLoader resourceLoader) {
        DataSource dataSource = createDataSource(properties.getPath());
        // Initialize the schema at DataSource creation time to guarantee that
        // no consumer queries the database before the schema exists.
        try {
            new SqliteSchemaInitializer(dataSource, resourceLoader).initialize();
        } catch (RuntimeException | Error e) {
            // Initialization failed: release the underlying resource (e.g. the
            // single physical in-memory connection) before propagating.
            if (dataSource instanceof DisposableBean disposable) {
                try {
                    disposable.destroy();
                } catch (Exception destroyFailure) {
                    e.addSuppressed(destroyFailure);
                }
            }
            throw e;
        }
        return dataSource;
    }

    /**
     * Creates a SQLite {@link DataSource} for the given path.
     *
     * <p>For file databases the parent directory is created automatically.
     * For in-memory databases ({@code :memory:} or a {@code file:...?mode=memory...}
     * URI) a {@link SingleConnectionDataSource} with {@code suppressClose = true}
     * keeps exactly one physical connection alive for the lifetime of the returned
     * data source (closed on context shutdown via {@code DisposableBean.destroy()}),
     * so the schema and data survive across {@code getConnection()} calls.</p>
     */
    public static DataSource createDataSource(String path) {
        String trimmed = path == null ? null : path.trim();
        if (trimmed == null || trimmed.isEmpty()) {
            throw new IllegalArgumentException("SQLite path must not be blank (app.sqlite.path)");
        }
        prepareDatabaseFile(trimmed);

        org.sqlite.SQLiteConfig config = new org.sqlite.SQLiteConfig(pragmas());
        // IMMEDIATE: take the write lock at BEGIN, avoiding the DEFERRED
        // lock-upgrade deadlock (SQLITE_BUSY) when web + batch writers overlap.
        config.setTransactionMode(org.sqlite.SQLiteConfig.TransactionMode.IMMEDIATE);
        org.sqlite.SQLiteDataSource sqliteDataSource = new org.sqlite.SQLiteDataSource(config);
        sqliteDataSource.setUrl("jdbc:sqlite:" + trimmed);

        if (isInMemory(trimmed)) {
            try {
                Connection connection = sqliteDataSource.getConnection();
                return new SingleConnectionDataSource(connection, true);
            } catch (SQLException e) {
                throw new IllegalStateException("Cannot open in-memory SQLite database", e);
            }
        }
        return sqliteDataSource;
    }

    /**
     * {@code :memory:} or a SQLite URI with {@code mode=memory} (e.g.
     * {@code file:memdb1?mode=memory&cache=shared}).
     */
    static boolean isInMemory(String path) {
        String p = path.trim();
        String withoutFilePrefix = p.startsWith("file:") ? p.substring("file:".length()) : p;
        int queryIndex = withoutFilePrefix.indexOf('?');
        String pathPart = queryIndex >= 0 ? withoutFilePrefix.substring(0, queryIndex) : withoutFilePrefix;
        if (":memory:".equals(pathPart)) {
            return true;
        }
        if (queryIndex < 0) {
            return false;
        }
        // exact parameter match: "mode=memory" (must not match e.g. "xmode=memory")
        for (String param : withoutFilePrefix.substring(queryIndex + 1).split("&")) {
            if ("mode=memory".equals(param)) {
                return true;
            }
        }
        return false;
    }

    private static Properties pragmas() {
        Properties pragmas = new Properties();
        // WAL mode: readers do not block the single writer; safe on a small VM.
        pragmas.setProperty("journal_mode", "WAL");
        // Enforce foreign keys on EVERY connection (per-connection PRAGMA).
        pragmas.setProperty("foreign_keys", "on");
        // Wait up to 5s instead of failing immediately when the writer is busy.
        pragmas.setProperty("busy_timeout", "5000");
        // NORMAL is durable enough with WAL and much faster on slow disks.
        pragmas.setProperty("synchronous", "NORMAL");
        return pragmas;
    }

    private static void prepareDatabaseFile(String path) {
        // ":memory:" and file:...?mode=memory... URIs are NOT file paths;
        // never create directories for them.
        if (isInMemory(path)) {
            return;
        }
        String normalized = path;
        if (normalized.startsWith("file:")) {
            normalized = normalized.substring("file:".length());
        }
        int queryIndex = normalized.indexOf('?');
        if (queryIndex >= 0) {
            normalized = normalized.substring(0, queryIndex);
        }
        try {
            Path parent = Paths.get(normalized).toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException e) {
            // e.g. a parent path component exists as a regular file
            throw new IllegalStateException("Cannot create parent directory for SQLite database file", e);
        }
    }
}
