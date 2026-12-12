package com.kidsnote.backup.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Optional one-time initial ADMIN seed (Phase 4). Both values must be
 * supplied via environment variables ({@code APP_BOOTSTRAP_ADMIN_USERNAME} /
 * {@code APP_BOOTSTRAP_ADMIN_PASSWORD}); there is deliberately NO hardcoded
 * default. When either value is blank the initializer does nothing.
 *
 * <p>SECURITY: the password is never logged and never printed; {@link #toString()}
 * only reports whether a value is set.</p>
 */
@ConfigurationProperties(prefix = "app.bootstrap-admin")
public class BootstrapAdminProperties {

    /** Initial admin username (env {@code APP_BOOTSTRAP_ADMIN_USERNAME}); blank = disabled. */
    private String username = "";

    /** Initial admin password (env {@code APP_BOOTSTRAP_ADMIN_PASSWORD}); blank = disabled. */
    private String password = "";

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username == null ? "" : username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password == null ? "" : password;
    }

    public boolean isConfigured() {
        return !username.isBlank() && !password.isBlank();
    }

    @Override
    public String toString() {
        return "BootstrapAdminProperties[username=" + (username.isBlank() ? "<unset>" : "***")
                + ", password=" + (password.isBlank() ? "<unset>" : "***") + "]";
    }
}
