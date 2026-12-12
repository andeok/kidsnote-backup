package com.kidsnote.backup.service;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

import com.kidsnote.backup.config.SQLiteConfig;
import com.kidsnote.backup.config.SqliteSchemaInitializer;
import com.kidsnote.backup.domain.InviteCode;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.InviteCodeRepository;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.web.ApiException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P0-7 concurrency: many threads racing the signup with the SAME invite code
 * (exactly one may consume it) or the SAME username (exactly one may win; the
 * losers' invite codes must stay unconsumed). Uses a real FILE-based WAL
 * SQLite database so the threads get independent connections with
 * busy_timeout, exactly like production.
 */
class AuthServiceConcurrencyTest {

    @TempDir
    Path tempDir;

    private UserRepository userRepository;
    private InviteCodeRepository inviteCodeRepository;
    private AuthService authService;
    private long adminId;

    @BeforeEach
    void setUp() {
        String dbPath = tempDir.resolve("race-" + UUID.randomUUID() + ".db").toString();
        DataSource dataSource = SQLiteConfig.createDataSource(dbPath);
        new SqliteSchemaInitializer(dataSource, new DefaultResourceLoader()).initialize();
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        userRepository = new UserRepository(jdbcTemplate);
        inviteCodeRepository = new InviteCodeRepository(jdbcTemplate);
        TransactionTemplate transactionTemplate =
                new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        authService = new AuthService(userRepository, inviteCodeRepository, new BCryptPasswordEncoder(),
                transactionTemplate, Clock.systemUTC());
        adminId = userRepository.insert(new User(0, "admin", "hash", UserRole.ADMIN, null, null)).userId();
    }

    @Test
    void sameInviteCodeRaceConsumedExactlyOnce() throws Exception {
        String code = "race-code-shared";
        inviteCodeRepository.insert(new InviteCode(code, adminId, null, Instant.now().plusSeconds(3600), null));

        int threads = 8;
        List<User> winners = race(threads, i -> authService.signup("race-user-" + i, "password-" + i, code));

        assertThat(winners).hasSize(1);
        assertThat(userRepository.count()).isEqualTo(2); // admin + the single winner
        InviteCode stored = inviteCodeRepository.findByCode(code).orElseThrow();
        assertThat(stored.usedBy()).isEqualTo(winners.get(0).userId());
    }

    @Test
    void sameUsernameRaceWinsOnceAndLoserCodesStayUnused() throws Exception {
        int threads = 8;
        // each racer gets its OWN valid invite code, all target the same username
        List<String> codes = new java.util.ArrayList<>();
        for (int i = 0; i < threads; i++) {
            String code = "race-code-" + i;
            inviteCodeRepository.insert(new InviteCode(code, adminId, null, Instant.now().plusSeconds(3600), null));
            codes.add(code);
        }

        ConcurrentLinkedQueue<ApiException> conflicts = new ConcurrentLinkedQueue<>();
        List<User> winners = race(threads, i -> {
            try {
                return authService.signup("same-name", "password-" + i, codes.get(i));
            } catch (ApiException e) {
                conflicts.add(e);
                return null;
            }
        });

        assertThat(winners).hasSize(1);
        assertThat(conflicts).hasSize(threads - 1);
        assertThat(conflicts).allSatisfy(e -> {
            assertThat(e.getCode()).isEqualTo("USERNAME_TAKEN");
            assertThat(e.getStatus().value()).isEqualTo(409);
        });
        // the winner consumed exactly its own code; every loser code is still unused
        for (int i = 0; i < threads; i++) {
            InviteCode stored = inviteCodeRepository.findByCode(codes.get(i)).orElseThrow();
            if (stored.usedBy() != null) {
                assertThat(stored.usedBy()).isEqualTo(winners.get(0).userId());
            } else {
                assertThat(conflicts).isNotEmpty();
            }
        }
        long usedCodes = codes.stream()
                .map(c -> inviteCodeRepository.findByCode(c).orElseThrow())
                .filter(c -> c.usedBy() != null)
                .count();
        assertThat(usedCodes).isEqualTo(1);
    }

    private List<User> race(int threads, java.util.function.IntFunction<User> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch gate = new CountDownLatch(1);
        ConcurrentLinkedQueue<User> results = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int index = i;
                pool.submit(() -> {
                    try {
                        gate.await();
                        User user = task.apply(index);
                        if (user != null) {
                            results.add(user);
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                });
            }
            gate.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
            // unexpected errors (anything that is not an ApiException) fail the test
            for (Throwable error : errors) {
                assertThat(error).isInstanceOf(ApiException.class);
            }
            return List.copyOf(results);
        } finally {
            pool.shutdownNow();
        }
    }
}
