package com.kidsnote.backup.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.SourceStatus;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.util.CryptoService;

/**
 * P1-6/7/10: Spring 통합 테스트 — 7개 @Repository 빈의 컴포넌트 스캔/주입,
 * 트랜잭션 내 collected_photos + delivery_jobs 원자적 롤백, 그리고
 * CryptoService ↔ Repository 암복호화 라운드트립 + toString() 비노출을 검증한다.
 */
@SpringBootTest
class RepositorySpringIntegrationTest {

    /** Test-only 32-byte key (Base64 of "0123456789abcdef0123456789abcdef"). Not a production key. */
    private static final String TEST_MASTER_KEY = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dynamicProperties(DynamicPropertyRegistry registry) {
        registry.add("app.sqlite.path", () -> tempDir.resolve("spring-it.db").toString());
        registry.add("app.crypto.master-key", () -> TEST_MASTER_KEY);
        // Phase 3: never let a @Scheduled batch fire during tests.
        registry.add("app.backup.scheduling-enabled", () -> "false");
    }

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private InviteCodeRepository inviteCodeRepository;
    @Autowired
    private KidsnoteSourceRepository kidsnoteSourceRepository;
    @Autowired
    private DeliveryTargetRepository deliveryTargetRepository;
    @Autowired
    private SubscriptionRepository subscriptionRepository;
    @Autowired
    private CollectedPhotoRepository collectedPhotoRepository;
    @Autowired
    private DeliveryJobRepository deliveryJobRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private CryptoService cryptoService;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void allSevenRepositoriesAreComponentScannedAndInjected() {
        assertNotNull(userRepository);
        assertNotNull(inviteCodeRepository);
        assertNotNull(kidsnoteSourceRepository);
        assertNotNull(deliveryTargetRepository);
        assertNotNull(subscriptionRepository);
        assertNotNull(collectedPhotoRepository);
        assertNotNull(deliveryJobRepository);
    }

    /** P1-7: inside one transaction, a failure after photo+job inserts must roll back BOTH atomically. */
    @Test
    void photoAndJobInsertsRollBackAtomicallyInsideTransaction() {
        User user = userRepository.insert(new User(0, "tx-user", "hash", UserRole.USER, null, null));
        KidsnoteSource source = kidsnoteSourceRepository.insert(new KidsnoteSource(
                0, user.userId(), "s", "enc-child", "enc-session", SourceStatus.ACTIVE, null, null));
        DeliveryTarget target = deliveryTargetRepository.insert(new DeliveryTarget(
                0, user.userId(), "t", ChannelType.SFTP_OUTBOX, "enc-cfg", TargetStatus.ACTIVE, null));

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(status -> {
            CollectedPhoto photo = collectedPhotoRepository.insertOrIgnore(new CollectedPhoto(
                    0, source.sourceId(), "report", "img-tx", null, "img-tx.jpg", "/app/staging/img-tx.jpg", null))
                    .orElseThrow();
            deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), target.targetId(), Instant.now());
            throw new RuntimeException("simulated failure after both inserts");
        }));

        assertTrue(collectedPhotoRepository.findBySourceIdAndImageId(source.sourceId(), "img-tx").isEmpty(),
                "photo insert must be rolled back together with the transaction");
        // scoped to this test's target so the assertion is independent of test order
        Long jobCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM delivery_jobs WHERE target_id = ?", Long.class, target.targetId());
        assertEquals(0L, jobCount, "job insert must be rolled back together with the transaction");
    }

    /** P1-10: CryptoService encrypt -> repository store -> read -> decrypt round-trip, with no toString() leak. */
    @Test
    void cryptoServiceRoundTripsRepositoryEncryptedFieldsWithoutLeaking() {
        User user = userRepository.insert(new User(0, "crypto-user", "hash", UserRole.USER, null, null));

        String sessionId = "sessionid=SUPER-SECRET-123";
        String childId = "child-42";
        String configJson = "{\"pat\":\"SECRET-PAT-XYZ\"}";

        KidsnoteSource source = kidsnoteSourceRepository.insert(new KidsnoteSource(
                0, user.userId(), "kid", cryptoService.encrypt(childId), cryptoService.encrypt(sessionId),
                SourceStatus.ACTIVE, null, null));
        KidsnoteSource loadedSource = kidsnoteSourceRepository.findById(source.sourceId()).orElseThrow();
        assertEquals(childId, cryptoService.decrypt(loadedSource.encryptedChildId()));
        assertEquals(sessionId, cryptoService.decrypt(loadedSource.encryptedSessionId()));
        assertFalse(loadedSource.toString().contains("SUPER-SECRET-123"),
                "toString() must never leak decrypted or raw session material");
        assertFalse(loadedSource.toString().contains(childId));

        DeliveryTarget target = deliveryTargetRepository.insert(new DeliveryTarget(
                0, user.userId(), "mybox", ChannelType.NAVER_MYBOX, cryptoService.encrypt(configJson),
                TargetStatus.ACTIVE, null));
        DeliveryTarget loadedTarget = deliveryTargetRepository.findById(target.targetId()).orElseThrow();
        assertEquals(configJson, cryptoService.decrypt(loadedTarget.encryptedConfigJson()));
        assertFalse(loadedTarget.toString().contains("SECRET-PAT-XYZ"),
                "toString() must never leak the channel config (PAT)");
        assertFalse(loadedTarget.toString().contains(configJson));
    }
}
