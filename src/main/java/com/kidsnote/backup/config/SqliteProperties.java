package com.kidsnote.backup.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.sqlite")
public class SqliteProperties {

    /**
     * SQLite database file path. Use {@code :memory:} for an in-memory database.
     */
    private String path = "./data/kidsnote-backup.db";

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }
}
