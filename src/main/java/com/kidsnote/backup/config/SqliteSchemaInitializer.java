package com.kidsnote.backup.config;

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
 */
public class SqliteSchemaInitializer {

    private static final Logger log = LoggerFactory.getLogger(SqliteSchemaInitializer.class);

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
     * Executes every statement in schema.sql within a single transaction.
     */
    public void initialize() {
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator(schema);
        populator.setSqlScriptEncoding("UTF-8");
        TransactionTemplate transaction =
                new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        transaction.executeWithoutResult(
                status -> DatabasePopulatorUtils.execute(populator, dataSource));
        log.info("SQLite schema initialized atomically from {}", schema.getDescription());
    }
}
