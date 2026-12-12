package com.kidsnote.backup.repository;

import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;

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

/**
 * Shared fixture for the repository integration tests: every test method
 * gets a fresh temporary FILE-based SQLite database in WAL mode (created via
 * {@link SQLiteConfig}, schema applied via {@link SqliteSchemaInitializer}),
 * so no external service or pre-existing database is needed.
 */
abstract class RepositoryTestSupport {

    @TempDir
    Path tempDir;

    DataSource dataSource;
    JdbcTemplate jdbcTemplate;

    UserRepository userRepository;
    InviteCodeRepository inviteCodeRepository;
    KidsnoteSourceRepository kidsnoteSourceRepository;
    DeliveryTargetRepository deliveryTargetRepository;
    SubscriptionRepository subscriptionRepository;
    CollectedPhotoRepository collectedPhotoRepository;
    DeliveryJobRepository deliveryJobRepository;

    @BeforeEach
    void setUpFreshWalFileDatabase() {
        String dbPath = tempDir.resolve("repo-test-" + UUID.randomUUID() + ".db").toString();
        dataSource = SQLiteConfig.createDataSource(dbPath);
        new SqliteSchemaInitializer(dataSource, new DefaultResourceLoader()).initialize();
        jdbcTemplate = new JdbcTemplate(dataSource);

        userRepository = new UserRepository(jdbcTemplate);
        inviteCodeRepository = new InviteCodeRepository(jdbcTemplate);
        kidsnoteSourceRepository = new KidsnoteSourceRepository(jdbcTemplate);
        deliveryTargetRepository = new DeliveryTargetRepository(jdbcTemplate);
        subscriptionRepository = new SubscriptionRepository(jdbcTemplate);
        collectedPhotoRepository = new CollectedPhotoRepository(jdbcTemplate);
        deliveryJobRepository = new DeliveryJobRepository(jdbcTemplate);
    }

    // ---------- fixture helpers ----------

    User insertUser(String username) {
        return insertUser(username, UserRole.USER);
    }

    User insertUser(String username, UserRole role) {
        return userRepository.insert(new User(0, username, "bcrypt-hash-of-" + username, role, null, null));
    }

    KidsnoteSource insertSource(long ownerUserId) {
        return insertSource(ownerUserId, SourceStatus.ACTIVE);
    }

    KidsnoteSource insertSource(long ownerUserId, SourceStatus status) {
        return kidsnoteSourceRepository.insert(new KidsnoteSource(
                0, ownerUserId, "source-of-" + ownerUserId,
                "v1:enc-child", "v1:enc-session", status, null, null));
    }

    DeliveryTarget insertTarget(long ownerUserId, ChannelType channelType) {
        return insertTarget(ownerUserId, channelType, TargetStatus.ACTIVE);
    }

    DeliveryTarget insertTarget(long ownerUserId, ChannelType channelType, TargetStatus status) {
        return deliveryTargetRepository.insert(new DeliveryTarget(
                0, ownerUserId, channelType.name().toLowerCase(java.util.Locale.ROOT) + "-target",
                channelType, "v1:enc-config", status, null));
    }

    CollectedPhoto insertPhoto(long sourceId, String imageId) {
        return collectedPhotoRepository.insertOrIgnore(new CollectedPhoto(
                0, sourceId, "report-" + imageId, imageId,
                Instant.parse("2026-05-20T06:30:00.123Z"),
                imageId + ".jpg", "/app/staging/" + imageId + ".jpg", null))
                .orElseThrow(() -> new IllegalStateException("fixture photo insert was ignored"));
    }

    long jobIdOf(long photoId, long targetId) {
        return deliveryJobRepository.findByPhotoId(photoId).stream()
                .filter(job -> job.targetId() == targetId)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no job for photo=" + photoId + " target=" + targetId))
                .jobId();
    }
}
