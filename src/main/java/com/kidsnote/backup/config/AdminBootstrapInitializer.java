package com.kidsnote.backup.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.UserRepository;

/**
 * One-time initial ADMIN seed. Creates the {@code ADMIN} account exactly once
 * — only when BOTH {@code app.bootstrap-admin.username} and
 * {@code app.bootstrap-admin.password} (env {@code APP_BOOTSTRAP_ADMIN_USERNAME}
 * / {@code APP_BOOTSTRAP_ADMIN_PASSWORD}) are non-blank AND the {@code users}
 * table is still empty. There is no hardcoded default credential, and a
 * configured password shorter than 8 characters fails fast (the length is
 * never logged).
 *
 * <p>SECURITY (AGENTS.md 1.1): the password is BCrypt-hashed before it ever
 * reaches the database, and neither the password nor the property value is
 * ever logged or embedded in an exception — the log line below only records
 * that the seed ran. The check-and-insert runs inside one transaction (L-5).</p>
 */
@Component
public class AdminBootstrapInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrapInitializer.class);

    /** Minimum length for the bootstrap admin password (fail-fast, value never logged). */
    private static final int MIN_PASSWORD_LENGTH = 8;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final BootstrapAdminProperties properties;
    private final TransactionTemplate transactionTemplate;

    public AdminBootstrapInitializer(
            UserRepository userRepository, PasswordEncoder passwordEncoder, BootstrapAdminProperties properties,
            TransactionTemplate transactionTemplate) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.isConfigured()) {
            return;
        }
        String password = properties.getPassword();
        if (password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalStateException(
                    "app.bootstrap-admin.password must be at least " + MIN_PASSWORD_LENGTH + " characters long");
        }
        String username = properties.getUsername().trim();
        // Check-and-insert in ONE transaction so a concurrent first-boot cannot
        // create two admin accounts.
        boolean[] seeded = {false};
        transactionTemplate.executeWithoutResult(tx -> {
            if (userRepository.count() != 0) {
                // Never overwrite or add to an existing user base.
                return;
            }
            userRepository.insert(new User(0, username, passwordEncoder.encode(password),
                    UserRole.ADMIN, null, null));
            seeded[0] = true;
        });
        if (seeded[0]) {
            log.info("Initial ADMIN account was seeded because app.bootstrap-admin.* was set and the users table was empty");
        }
    }
}
