package com.kidsnote.backup.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.config.SQLiteConfig;
import com.kidsnote.backup.config.SqliteSchemaInitializer;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.SourceStatus;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.CollectedPhotoRepository;
import com.kidsnote.backup.repository.DeliveryJobRepository;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.repository.KidsnoteSourceRepository;
import com.kidsnote.backup.repository.SubscriptionRepository;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.util.CryptoService;

/**
 * Shared fixture for the Phase 3 service tests: a fresh FILE-based SQLite
 * database per test method (WAL, schema applied), a real {@link CryptoService}
 * with a test-only key, temp staging/outbox dirs, a mutable clock and a
 * recording sleeper. No external network is touched.
 */
public abstract class ServiceTestSupport {

    /** Test-only 32-byte key (Base64 of "0123456789abcdef0123456789abcdef"). Not a production key. */
    static final String TEST_MASTER_KEY = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @TempDir
    Path tempDir;

    DataSource dataSource;
    JdbcTemplate jdbcTemplate;
    UserRepository userRepository;
    KidsnoteSourceRepository sourceRepository;
    DeliveryTargetRepository targetRepository;
    SubscriptionRepository subscriptionRepository;
    CollectedPhotoRepository photoRepository;
    DeliveryJobRepository jobRepository;

    CryptoService cryptoService;
    BackupProperties properties;
    Path stagingDir;
    Path outboxDir;
    MutableClock clock;

    @BeforeEach
    void setUpFreshDatabaseAndDirs() throws IOException {
        String dbPath = tempDir.resolve("service-test-" + UUID.randomUUID() + ".db").toString();
        dataSource = SQLiteConfig.createDataSource(dbPath);
        new SqliteSchemaInitializer(dataSource, new DefaultResourceLoader()).initialize();
        jdbcTemplate = new JdbcTemplate(dataSource);

        userRepository = new UserRepository(jdbcTemplate);
        sourceRepository = new KidsnoteSourceRepository(jdbcTemplate);
        targetRepository = new DeliveryTargetRepository(jdbcTemplate);
        subscriptionRepository = new SubscriptionRepository(jdbcTemplate);
        photoRepository = new CollectedPhotoRepository(jdbcTemplate);
        jobRepository = new DeliveryJobRepository(jdbcTemplate);

        cryptoService = new CryptoService(TEST_MASTER_KEY);

        stagingDir = tempDir.resolve("staging");
        outboxDir = tempDir.resolve("outbox");
        Files.createDirectories(stagingDir);
        Files.createDirectories(outboxDir);

        properties = new BackupProperties();
        properties.setStagingDir(stagingDir);
        properties.setOutboxBaseDir(outboxDir);

        // Start from the REAL current time: collected_photos.created_at is stamped
        // by SQLite's strftime('now'), so the 14-day expiry test compares against it.
        clock = new MutableClock(Instant.now());
    }

    PlatformTransactionManager transactionManager() {
        return new DataSourceTransactionManager(dataSource);
    }

    User insertUser(String username) {
        return userRepository.insert(new User(0, username, "hash-" + username, UserRole.USER, null, null));
    }

    KidsnoteSource insertSource(long ownerUserId, String plainChildId, String plainSessionId) {
        return sourceRepository.insert(new KidsnoteSource(
                0, ownerUserId, "source-of-" + ownerUserId,
                cryptoService.encrypt(plainChildId), cryptoService.encrypt(plainSessionId),
                SourceStatus.ACTIVE, null, null));
    }

    KidsnoteSource insertSourceWithRawEncrypted(long ownerUserId, String rawEncryptedChild, String rawEncryptedSession) {
        return sourceRepository.insert(new KidsnoteSource(
                0, ownerUserId, "raw-source", rawEncryptedChild, rawEncryptedSession,
                SourceStatus.ACTIVE, null, null));
    }

    DeliveryTarget insertTarget(long ownerUserId, ChannelType channelType, String plainConfigJson) {
        return targetRepository.insert(new DeliveryTarget(
                0, ownerUserId, channelType.name().toLowerCase(java.util.Locale.ROOT) + "-target",
                channelType, cryptoService.encrypt(plainConfigJson), TargetStatus.ACTIVE, null));
    }

    CollectedPhoto insertPhotoWithStaging(long sourceId, String imageId, byte[] content) throws IOException {
        Path file = stagingDir.resolve(imageId + ".jpg");
        Files.write(file, content);
        return photoRepository.insertOrIgnore(new CollectedPhoto(
                0, sourceId, "report-" + imageId, imageId,
                Instant.parse("2026-05-20T06:30:00.000Z"),
                imageId + ".jpg", file.toAbsolutePath().toString(), null))
                .orElseThrow(() -> new IllegalStateException("fixture photo insert was ignored"));
    }

    long jobIdOf(long photoId, long targetId) {
        return jobRepository.findByPhotoId(photoId).stream()
                .filter(job -> job.targetId() == targetId)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no job for photo=" + photoId + " target=" + targetId))
                .jobId();
    }

    /** Mutable clock so tests can simulate the passage of time (backoff, 14-day expiry). */
    public static final class MutableClock extends Clock {
        private Instant instant;

        public MutableClock(Instant initial) {
            this.instant = initial;
        }

        public void set(Instant newInstant) {
            this.instant = newInstant;
        }

        public void advance(Duration duration) {
            this.instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    /** Records requested delays instead of actually sleeping. */
    public static final class RecordingSleeper implements Sleeper {
        final List<Long> sleeps = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void sleepMillis(long millis) {
            sleeps.add(millis);
        }
    }
}
