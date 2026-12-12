package com.kidsnote.backup.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;

import com.kidsnote.backup.client.OneDriveApiClient;
import com.kidsnote.backup.client.OneDriveToken;
import com.kidsnote.backup.config.SQLiteConfig;
import com.kidsnote.backup.config.SqliteSchemaInitializer;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.service.ServiceTestSupport.MutableClock;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoService;

import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link OneDriveHandler} with a recording fake
 * {@link OneDriveApiClient} and a REAL file-based SQLite database +
 * AES-256-GCM {@link CryptoService}: KST monthly folder resolution, per-target
 * access token caching (reuse until 60 s before expiry, refresh afterwards),
 * cache eviction on AUTH_FAILED, refresh-token rotation persisted back as
 * encrypted ciphertext, and config validation without secret leakage.
 * No network is touched.
 */
class OneDriveHandlerTest {

    private static final String CLIENT_ID = "od-client-1";
    private static final String CLIENT_SECRET = "od-secret-1";
    private static final String REFRESH_TOKEN = "rt-original-1";
    /** Test-only 32-byte key (Base64 of "0123456789abcdef0123456789abcdef"). Not a production key. */
    private static final String TEST_MASTER_KEY = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @TempDir
    Path tempDir;

    private RecordingOneDriveClient api;
    private OneDriveHandler handler;
    private DeliveryTargetRepository targetRepository;
    private CryptoService cryptoService;
    private MutableClock clock;
    private User owner;
    private DeliveryTarget target;

    /** Records every call; programmable token responses / failures. No network. */
    static final class RecordingOneDriveClient implements OneDriveApiClient {
        int refreshCalls = 0;
        String lastClientId;
        String lastClientSecret;
        String lastRefreshToken;
        OneDriveToken nextToken = new OneDriveToken("AT-1", Instant.now().plusSeconds(3600), null);
        DeliveryException refreshFailure = null;
        DeliveryException uploadFailure = null;

        int uploadCalls = 0;
        String lastAccessToken;
        String lastRemoteFolderPath;
        String lastFileName;
        Path lastFile;

        @Override
        public OneDriveToken refreshAccessToken(String clientId, String clientSecret, String refreshToken) {
            refreshCalls++;
            this.lastClientId = clientId;
            this.lastClientSecret = clientSecret;
            this.lastRefreshToken = refreshToken;
            if (refreshFailure != null) {
                throw refreshFailure;
            }
            return nextToken;
        }

        @Override
        public void uploadFile(String accessToken, String remoteFolderPath, String fileName, Path localFile) {
            uploadCalls++;
            this.lastAccessToken = accessToken;
            this.lastRemoteFolderPath = remoteFolderPath;
            this.lastFileName = fileName;
            this.lastFile = localFile;
            if (uploadFailure != null) {
                throw uploadFailure;
            }
        }
    }

    @BeforeEach
    void setUpHandler() throws Exception {
        DataSource dataSource = SQLiteConfig.createDataSource(
                tempDir.resolve("od-handler-" + UUID.randomUUID() + ".db").toString());
        new SqliteSchemaInitializer(dataSource, new DefaultResourceLoader()).initialize();
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        UserRepository userRepository = new UserRepository(jdbcTemplate);
        targetRepository = new DeliveryTargetRepository(jdbcTemplate);
        cryptoService = new CryptoService(TEST_MASTER_KEY);
        clock = new MutableClock(Instant.parse("2026-05-20T07:00:00Z"));
        api = new RecordingOneDriveClient();
        api.nextToken = new OneDriveToken("AT-1", clock.instant().plusSeconds(3600), null);
        handler = new OneDriveHandler(api, new ObjectMapper(), clock, cryptoService, targetRepository);
        owner = userRepository.insert(new User(0, "od-user", "hash", UserRole.USER, null, null));
        target = insertTarget(owner.userId(), ChannelType.ONEDRIVE,
                "{\"clientId\":\"" + CLIENT_ID + "\",\"clientSecret\":\"" + CLIENT_SECRET
                        + "\",\"refreshToken\":\"" + REFRESH_TOKEN + "\",\"folderPath\":\"Backup\"}");
    }

    private DeliveryTarget insertTarget(long ownerUserId, ChannelType type, String plainConfigJson) {
        return targetRepository.insert(new DeliveryTarget(
                0, ownerUserId, "od-target", type, cryptoService.encrypt(plainConfigJson),
                TargetStatus.ACTIVE, null));
    }

    private String decryptedConfig(DeliveryTarget t) {
        return CryptoContexts.decrypt(cryptoService, t.encryptedConfigJson());
    }

    private CollectedPhoto photo(Instant takenAt, String fileName) {
        return new CollectedPhoto(1, 1, "r1", "img1", takenAt, fileName,
                tempDir.resolve("staging").resolve("img1-staged.jpg").toString(), null);
    }

    private Path stagingFile() throws Exception {
        Path staging = tempDir.resolve("staging");
        Files.createDirectories(staging);
        Path file = staging.resolve("img1-staged.jpg");
        Files.write(file, new byte[] {1, 2, 3});
        return file;
    }

    @Test
    void uploadsToKstMonthlyFolderBelowConfiguredFolderPath() throws Exception {
        Path staging = stagingFile();
        // 2026-04-30T15:30:00Z == 2026-05-01 00:30 KST -> "2026-05"
        handler.deliver(target, decryptedConfig(target),
                photo(Instant.parse("2026-04-30T15:30:00Z"), "a.jpg"), staging);

        assertEquals(1, api.refreshCalls);
        assertEquals(CLIENT_ID, api.lastClientId);
        assertEquals(CLIENT_SECRET, api.lastClientSecret);
        assertEquals(REFRESH_TOKEN, api.lastRefreshToken);
        assertEquals(1, api.uploadCalls);
        assertEquals("AT-1", api.lastAccessToken);
        assertEquals("Backup/2026-05", api.lastRemoteFolderPath, "takenAt in KST decides the yyyy-MM folder");
        assertEquals("a.jpg", api.lastFileName);
        assertEquals(staging, api.lastFile);
    }

    @Test
    void defaultFolderPathIsKidsnote() throws Exception {
        DeliveryTarget defaulted = insertTarget(owner.userId(), ChannelType.ONEDRIVE,
                "{\"clientId\":\"" + CLIENT_ID + "\",\"refreshToken\":\"" + REFRESH_TOKEN + "\"}");
        handler.deliver(defaulted, decryptedConfig(defaulted),
                photo(Instant.parse("2026-05-20T06:30:00Z"), "a.jpg"), stagingFile());
        assertEquals("Kidsnote/2026-05", api.lastRemoteFolderPath);
        assertNull(api.lastClientSecret, "clientSecret is optional");
    }

    @Test
    void accessTokenIsCachedPerTargetUntilSixtySecondsBeforeExpiry() throws Exception {
        Path staging = stagingFile();
        CollectedPhoto p = photo(Instant.parse("2026-05-20T06:30:00Z"), "a.jpg");

        handler.deliver(target, decryptedConfig(target), p, staging);
        handler.deliver(target, decryptedConfig(target), p, staging);
        assertEquals(1, api.refreshCalls, "second deliver must reuse the cached token");
        assertEquals(2, api.uploadCalls);

        // move to 30 s before expiry: still inside the 60 s margin -> refresh
        clock.advance(Duration.ofSeconds(3600 - 30));
        handler.deliver(target, decryptedConfig(target), p, staging);
        assertEquals(2, api.refreshCalls, "token within the 60 s expiry margin must be refreshed");
    }

    @Test
    void authFailedDuringRefreshEvictsCacheAndPropagatesWithoutLeaking() throws Exception {
        Path staging = stagingFile();
        CollectedPhoto p = photo(Instant.parse("2026-05-20T06:30:00Z"), "a.jpg");

        handler.deliver(target, decryptedConfig(target), p, staging);
        assertEquals(1, api.refreshCalls);

        // expire the cached token and make the refresh fail with AUTH_FAILED
        clock.advance(Duration.ofSeconds(3600));
        api.refreshFailure = new DeliveryException(ErrorCategory.AUTH_FAILED, "OneDrive authentication failed (status 401)");
        DeliveryException e = assertThrows(DeliveryException.class,
                () -> handler.deliver(target, decryptedConfig(target), p, staging));
        assertEquals(ErrorCategory.AUTH_FAILED, e.category());
        assertFalse(e.getMessage().contains(REFRESH_TOKEN));
        assertFalse(e.getMessage().contains(CLIENT_SECRET));
        assertEquals(2, api.refreshCalls);
        assertEquals(1, api.uploadCalls, "no upload after an auth failure");

        // cache was evicted: the next deliver refreshes again (and succeeds)
        api.refreshFailure = null;
        api.nextToken = new OneDriveToken("AT-2", clock.instant().plusSeconds(3600), null);
        handler.deliver(target, decryptedConfig(target), p, staging);
        assertEquals(3, api.refreshCalls, "after AUTH_FAILED the cache must be empty -> refresh again");
        assertEquals("AT-2", api.lastAccessToken);
        handler.deliver(target, decryptedConfig(target), p, staging);
        assertEquals(3, api.refreshCalls, "the new token is cached again");
    }

    @Test
    void rotatedRefreshTokenIsPersistedBackAsEncryptedConfigBestEffort() throws Exception {
        api.nextToken = new OneDriveToken("AT-1", clock.instant().plusSeconds(3600), "rt-rotated-9");

        handler.deliver(target, decryptedConfig(target),
                photo(Instant.parse("2026-05-20T06:30:00Z"), "a.jpg"), stagingFile());

        assertEquals(1, api.uploadCalls, "upload continues even though rotation happened");
        DeliveryTarget stored = targetRepository.findById(target.targetId()).orElseThrow();
        assertFalse(stored.encryptedConfigJson().contains("rt-rotated-9"),
                "the DB must only hold ciphertext");
        String decrypted = decryptedConfig(stored);
        assertTrue(decrypted.contains("\"refreshToken\":\"rt-rotated-9\""), decrypted);
        assertFalse(decrypted.contains(REFRESH_TOKEN), "the old refresh token must be replaced");
        assertTrue(decrypted.contains("\"clientId\":\"" + CLIENT_ID + "\""), "other fields are preserved");
        assertTrue(decrypted.contains("\"folderPath\":\"Backup\""));
    }

    @Test
    void rotationPersistenceFailureDoesNotAbortTheUpload() throws Exception {
        // a target id that does not exist in the repository -> updateEncryptedConfig affects 0 rows but must not throw;
        // simulate a hard failure by deleting the target after caching is irrelevant: use a broken repo path via
        // a target that exists — instead verify best-effort semantics with a deleted row.
        DeliveryTarget ghost = new DeliveryTarget(999_999L, owner.userId(), "ghost", ChannelType.ONEDRIVE,
                target.encryptedConfigJson(), TargetStatus.ACTIVE, null);
        api.nextToken = new OneDriveToken("AT-1", clock.instant().plusSeconds(3600), "rt-rotated-x");

        handler.deliver(ghost, decryptedConfig(target),
                photo(Instant.parse("2026-05-20T06:30:00Z"), "a.jpg"), stagingFile());

        assertEquals(1, api.uploadCalls, "best-effort rotation persistence failure must not abort the upload");
        assertEquals("Backup/2026-05", api.lastRemoteFolderPath);
    }

    @Test
    void missingOrUnreadableConfigRaisesAuthFailedWithoutLeakingValues() throws Exception {
        Path staging = stagingFile();
        CollectedPhoto p = photo(Instant.parse("2026-05-20T06:30:00Z"), "a.jpg");

        DeliveryException noClientId = assertThrows(DeliveryException.class, () -> handler.deliver(target,
                "{\"refreshToken\":\"" + REFRESH_TOKEN + "\"}", p, staging));
        assertEquals(ErrorCategory.AUTH_FAILED, noClientId.category());
        assertFalse(noClientId.getMessage().contains(REFRESH_TOKEN));

        DeliveryException noRefresh = assertThrows(DeliveryException.class, () -> handler.deliver(target,
                "{\"clientId\":\"" + CLIENT_ID + "\"}", p, staging));
        assertEquals(ErrorCategory.AUTH_FAILED, noRefresh.category());
        assertFalse(noRefresh.getMessage().contains(CLIENT_ID));

        DeliveryException garbage = assertThrows(DeliveryException.class,
                () -> handler.deliver(target, "{not json", p, staging));
        assertEquals(ErrorCategory.AUTH_FAILED, garbage.category());

        assertEquals(0, api.refreshCalls, "no token refresh without a valid config");
        assertEquals(0, api.uploadCalls);
    }

    @Test
    void unsafeFolderPathInConfigIsRejectedWithoutAnyApiCall() throws Exception {
        Path staging = stagingFile();
        CollectedPhoto p = photo(Instant.parse("2026-05-20T06:30:00Z"), "a.jpg");
        for (String evil : new String[] {"../evil", "/abs", "a/../b", "a\\b", "a\nb", ".."}) {
            DeliveryTarget evilTarget = insertTarget(owner.userId(), ChannelType.ONEDRIVE,
                    "{\"clientId\":\"" + CLIENT_ID + "\",\"refreshToken\":\"" + REFRESH_TOKEN
                            + "\",\"folderPath\":\"" + evil.replace("\\", "\\\\").replace("\n", "\\n") + "\"}");
            DeliveryException e = assertThrows(DeliveryException.class,
                    () -> handler.deliver(evilTarget, decryptedConfig(evilTarget), p, staging), "path=" + evil);
            assertEquals(ErrorCategory.AUTH_FAILED, e.category());
        }
        assertEquals(0, api.refreshCalls);
        assertEquals(0, api.uploadCalls);
    }

    @Test
    void fileNameFallsBackToStagingFileName() throws Exception {
        handler.deliver(target, decryptedConfig(target),
                photo(Instant.parse("2026-05-20T06:30:00Z"), null), stagingFile());
        assertEquals("img1-staged.jpg", api.lastFileName);
    }

    // ---------- H-1 regression tests ----------

    @Test
    void uploadAuthFailedEvictsTokenCacheSoNextDeliverRefreshesAgain() throws Exception {
        Path staging = stagingFile();
        CollectedPhoto p = photo(Instant.parse("2026-05-20T06:30:00Z"), "a.jpg");

        handler.deliver(target, decryptedConfig(target), p, staging);
        assertEquals(1, api.refreshCalls);
        assertEquals(1, api.uploadCalls);

        // the server rejects the cached access token on upload -> AUTH_FAILED
        api.uploadFailure = new DeliveryException(ErrorCategory.AUTH_FAILED,
                "OneDrive authentication failed (status 401)");
        DeliveryException e = assertThrows(DeliveryException.class,
                () -> handler.deliver(target, decryptedConfig(target), p, staging));
        assertEquals(ErrorCategory.AUTH_FAILED, e.category());
        assertEquals(2, api.uploadCalls);

        // H-1: the cache was evicted, so the next deliver refreshes the token
        // even though the old one was valid for another hour.
        api.uploadFailure = null;
        handler.deliver(target, decryptedConfig(target), p, staging);
        assertEquals(2, api.refreshCalls,
                "after an upload AUTH_FAILED the cached token must be gone -> refresh again");
        assertEquals(3, api.uploadCalls);
    }

    @Test
    void changedEncryptedConfigInvalidatesCacheEvenBeforeTokenExpiry() throws Exception {
        Path staging = stagingFile();
        CollectedPhoto p = photo(Instant.parse("2026-05-20T06:30:00Z"), "a.jpg");

        handler.deliver(target, decryptedConfig(target), p, staging);
        assertEquals(1, api.refreshCalls);
        assertEquals(REFRESH_TOKEN, api.lastRefreshToken);

        // simulate the user editing the target credentials via the API: the
        // stored ciphertext (and the refresh token inside it) changes.
        String editedConfig = "{\"clientId\":\"" + CLIENT_ID + "\",\"clientSecret\":\"" + CLIENT_SECRET
                + "\",\"refreshToken\":\"rt-edited-2\",\"folderPath\":\"Backup\"}";
        String editedCiphertext = cryptoService.encrypt(editedConfig);
        targetRepository.updateEncryptedConfig(target.targetId(), editedCiphertext);
        DeliveryTarget edited = targetRepository.findById(target.targetId()).orElseThrow();

        // H-1: even though the cached token is valid for another hour, the
        // changed config fingerprint forces a refresh with the NEW credentials.
        handler.deliver(edited, decryptedConfig(edited), p, staging);
        assertEquals(2, api.refreshCalls, "changed encrypted_config_json must invalidate the cached token");
        assertEquals("rt-edited-2", api.lastRefreshToken, "the refresh must use the new refresh token");
        assertEquals(2, api.uploadCalls);
    }

    @Test
    void rotatedTokenCacheFingerprintIsSyncedWithPersistedCiphertext() throws Exception {
        Path staging = stagingFile();
        CollectedPhoto p = photo(Instant.parse("2026-05-20T06:30:00Z"), "a.jpg");
        api.nextToken = new OneDriveToken("AT-1", clock.instant().plusSeconds(3600), "rt-rotated-9");

        handler.deliver(target, decryptedConfig(target), p, staging);
        assertEquals(1, api.refreshCalls);
        // rotation was persisted -> the stored ciphertext changed
        DeliveryTarget rotated = targetRepository.findById(target.targetId()).orElseThrow();
        assertTrue(decryptedConfig(rotated).contains("rt-rotated-9"));

        // H-1: the cache fingerprint was synced to the new ciphertext, so the
        // next deliver with the reloaded target is a cache HIT (no re-refresh).
        handler.deliver(rotated, decryptedConfig(rotated), p, staging);
        assertEquals(1, api.refreshCalls,
                "after rotation persist the cache fingerprint must match the new ciphertext");
        assertEquals(2, api.uploadCalls);
    }

    @Test
    void evictTokenForcesRefreshOnNextDeliver() throws Exception {
        Path staging = stagingFile();
        CollectedPhoto p = photo(Instant.parse("2026-05-20T06:30:00Z"), "a.jpg");

        handler.deliver(target, decryptedConfig(target), p, staging);
        assertEquals(1, api.refreshCalls);
        handler.evictToken(target.targetId());
        handler.deliver(target, decryptedConfig(target), p, staging);
        assertEquals(2, api.refreshCalls, "evictToken must force a refresh on the next deliver");
    }
}
