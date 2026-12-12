package com.kidsnote.backup.config;

import java.nio.file.Path;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.UserRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the one-time ADMIN bootstrap: the seed runs ONLY when both
 * properties are set AND the users table is empty, stores a BCrypt hash (never
 * the raw password), fails fast on too-short passwords, and never creates a
 * second account on later runs.
 */
class AdminBootstrapInitializerTest {

    @TempDir
    Path tempDir;

    private UserRepository userRepository;
    private PasswordEncoder passwordEncoder;
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void setUp() {
        String dbPath = tempDir.resolve("bootstrap-" + UUID.randomUUID() + ".db").toString();
        DataSource dataSource = SQLiteConfig.createDataSource(dbPath);
        new SqliteSchemaInitializer(dataSource, new DefaultResourceLoader()).initialize();
        userRepository = new UserRepository(new JdbcTemplate(dataSource));
        passwordEncoder = new BCryptPasswordEncoder();
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    private AdminBootstrapInitializer initializer(String username, String password) {
        BootstrapAdminProperties properties = new BootstrapAdminProperties();
        properties.setUsername(username);
        properties.setPassword(password);
        return new AdminBootstrapInitializer(userRepository, passwordEncoder, properties, transactionTemplate);
    }

    @Test
    void seedsAdminOnceWithBcryptHashWhenUsersTableIsEmpty() {
        AdminBootstrapInitializer initializer = initializer("root-admin", "s3cret-pass");

        initializer.run(null);
        assertThat(userRepository.count()).isEqualTo(1);
        User admin = userRepository.findByUsername("root-admin").orElseThrow();
        assertThat(admin.role()).isEqualTo(UserRole.ADMIN);
        // BCrypt hash stored, raw password nowhere in the row.
        assertThat(admin.passwordHash()).startsWith("$2");
        assertThat(passwordEncoder.matches("s3cret-pass", admin.passwordHash())).isTrue();
        assertThat(admin.toString()).doesNotContain("s3cret-pass");

        // Running again does NOT create another account (one-time seed).
        initializer.run(null);
        assertThat(userRepository.count()).isEqualTo(1);
    }

    @Test
    void tooShortBootstrapPasswordFailsFastWithoutLoggingTheValue() {
        AdminBootstrapInitializer initializer = initializer("root-admin", "short");
        assertThatThrownBy(() -> initializer.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 8 characters")
                .hasMessageNotContaining("short");
        assertThat(userRepository.count()).isZero();
    }

    @Test
    void doesNothingWhenPropertiesAreBlank() {
        initializer("", "").run(null);
        initializer("only-user", "").run(null);
        initializer("", "only-pass").run(null);
        assertThat(userRepository.count()).isZero();
    }

    @Test
    void doesNothingWhenUsersTableIsNotEmpty() {
        userRepository.insert(new User(0, "existing", passwordEncoder.encode("x".repeat(10)), UserRole.USER, null, null));
        initializer("root-admin", "s3cret-pass").run(null);
        assertThat(userRepository.count()).isEqualTo(1);
        assertThat(userRepository.findByUsername("root-admin")).isEmpty();
    }

    @Test
    void propertiesToStringMasksSecrets() {
        BootstrapAdminProperties properties = new BootstrapAdminProperties();
        properties.setUsername("root-admin");
        properties.setPassword("s3cret-pass");
        assertThat(properties.toString()).doesNotContain("root-admin", "s3cret-pass");
    }
}
