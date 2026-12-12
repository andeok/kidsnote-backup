package com.kidsnote.backup.web;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;

import com.kidsnote.backup.client.KidsnoteApiClient;
import com.kidsnote.backup.client.KidsnoteApiException;
import com.kidsnote.backup.client.KidsnoteSession;
import com.kidsnote.backup.client.SessionExpiredException;
import com.kidsnote.backup.config.BackupProperties;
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
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoService;
import com.kidsnote.backup.web.dto.SourceCredentialsRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 4 source/target/subscription API tests: zero-credential storage (only
 * AES-256-GCM ciphertext in the DB, no plaintext anywhere), response
 * non-exposure, path-traversal rejection, EXPIRED->ACTIVE 409, IDOR blocking
 * for every mutation, subscription ownership and the owner-scoped dashboard.
 * The kidsnote client is a Mockito stub — zero external network calls.
 */
class SourceTargetSubscriptionApiTest extends WebIntegrationTestSupport {

    private static final String KN_USER = "kn-user-a";
    private static final String KN_PASS = "kn-pass-a";
    private static final String PLAIN_SESSION = "plain-session-xyz-123";
    private static final String PLAIN_CHILD = "plain-child-77";
    private static final String SECRET_PAT = "SECRET-PAT-999";

    @MockitoBean
    private KidsnoteApiClient kidsnoteApiClient;

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private KidsnoteSourceRepository sourceRepository;
    @Autowired
    private DeliveryTargetRepository targetRepository;
    @Autowired
    private SubscriptionRepository subscriptionRepository;
    @Autowired
    private CollectedPhotoRepository photoRepository;
    @Autowired
    private DeliveryJobRepository jobRepository;
    @Autowired
    private CryptoService cryptoService;
    @Autowired
    private BackupProperties backupProperties;
    @Autowired
    private Clock clock;

    private User userA;
    private User userB;

    @BeforeEach
    void resetDatabaseAndCreateUsers() {
        // The in-memory SQLite database lives as long as the application context,
        // so wipe every table (FK order) before each test method.
        jdbcTemplate.update("DELETE FROM delivery_jobs");
        jdbcTemplate.update("DELETE FROM subscriptions");
        jdbcTemplate.update("DELETE FROM collected_photos");
        jdbcTemplate.update("DELETE FROM delivery_targets");
        jdbcTemplate.update("DELETE FROM kidsnote_sources");
        jdbcTemplate.update("DELETE FROM invite_codes");
        jdbcTemplate.update("DELETE FROM users");
        userA = userRepository.insert(new User(0, "user-a", passwordEncoder.encode("pass-a-123"), UserRole.USER, null, null));
        userB = userRepository.insert(new User(0, "user-b", passwordEncoder.encode("pass-b-123"), UserRole.USER, null, null));
    }

    // ---------- zero-credential source creation / reauth ----------

    @Test
    void createSourceStoresOnlyEncryptedSessionAndNeverLeaksCredentials() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");
        when(kidsnoteApiClient.login(KN_USER, KN_PASS)).thenReturn(new KidsnoteSession(PLAIN_SESSION, PLAIN_CHILD));

        MvcResult result = mockMvc.perform(withAuth(post("/api/sources"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(sourceRequest("our kid", KN_USER, KN_PASS))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.label").value("our kid"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.sourceId").isNumber())
                .andReturn();
        String responseBody = body(result);
        long sourceId = objectMapper.readTree(responseBody).get("sourceId").asLong();

        // The API response never exposes the encrypted fields or any credential.
        assertThat(responseBody)
                .doesNotContain(PLAIN_SESSION, PLAIN_CHILD, KN_USER, KN_PASS)
                .doesNotContain("encryptedChildId", "encryptedSessionId", "encrypted_child_id", "encrypted_session_id");

        // The request DTO masks the credentials in toString().
        SourceCredentialsRequest dto = new SourceCredentialsRequest("our kid", KN_USER, KN_PASS);
        assertThat(dto.toString()).doesNotContain(KN_USER, KN_PASS);

        // The DB row stores only AES-256-GCM ciphertext that decrypts to the session material.
        KidsnoteSource stored = sourceRepository.findById(sourceId).orElseThrow();
        assertThat(stored.encryptedSessionId()).isNotEqualTo(PLAIN_SESSION);
        assertThat(CryptoContexts.decrypt(cryptoService, stored.encryptedSessionId())).isEqualTo(PLAIN_SESSION);
        assertThat(CryptoContexts.decrypt(cryptoService, stored.encryptedChildId())).isEqualTo(PLAIN_CHILD);

        // Full DB scan: no plaintext secret in ANY table/column.
        assertNoPlaintextAnywhere(KN_USER, KN_PASS, PLAIN_SESSION, PLAIN_CHILD);

        // GET /api/sources exposes no encrypted fields either.
        MvcResult list = mockMvc.perform(withSession(get("/api/sources"), a))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(body(list))
                .doesNotContain(PLAIN_SESSION, PLAIN_CHILD)
                .doesNotContain("encryptedChildId", "encryptedSessionId");
    }

    @Test
    void kidsnoteLoginFailureReturnsSafeStaticErrorWithoutCredentials() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");
        when(kidsnoteApiClient.login(anyString(), anyString())).thenThrow(new SessionExpiredException());

        MvcResult result = mockMvc.perform(withAuth(post("/api/sources"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(sourceRequest("our kid", KN_USER, KN_PASS))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("KIDSNOTE_AUTH_FAILED"))
                .andReturn();
        assertThat(body(result)).doesNotContain(KN_USER, KN_PASS);
        assertThat(sourceRepository.findByOwnerUserId(userA.userId())).isEmpty();
    }

    @Test
    void reauthReplacesEncryptedSessionAndKeepsZeroCredentialRule() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");
        when(kidsnoteApiClient.login(KN_USER, KN_PASS)).thenReturn(new KidsnoteSession(PLAIN_SESSION, PLAIN_CHILD));
        long sourceId = createSource(a, "our kid", KN_USER, KN_PASS);

        String newUser = "kn-user-a2";
        String newPass = "kn-pass-a2";
        String newSession = "plain-session-999";
        when(kidsnoteApiClient.login(newUser, newPass)).thenReturn(new KidsnoteSession(newSession, "plain-child-88"));

        Map<String, Object> reauth = new LinkedHashMap<>();
        reauth.put("kidsnoteUsername", newUser);
        reauth.put("kidsnotePassword", newPass);
        MvcResult result = mockMvc.perform(withAuth(post("/api/sources/" + sourceId + "/reauth"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(reauth)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andReturn();
        assertThat(body(result)).doesNotContain(newUser, newPass, newSession);

        KidsnoteSource stored = sourceRepository.findById(sourceId).orElseThrow();
        assertThat(CryptoContexts.decrypt(cryptoService, stored.encryptedSessionId())).isEqualTo(newSession);
        assertNoPlaintextAnywhere(KN_USER, KN_PASS, newUser, newPass, PLAIN_SESSION, PLAIN_CHILD, newSession, "plain-child-88");
    }

    @Test
    void expiredSourceBlocksEveryStatusTransitionUntilReauth() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");
        when(kidsnoteApiClient.login(KN_USER, KN_PASS)).thenReturn(new KidsnoteSession(PLAIN_SESSION, PLAIN_CHILD));
        long sourceId = createSource(a, "our kid", KN_USER, KN_PASS);

        // ACTIVE -> PAUSED -> ACTIVE is fine while not expired.
        mockMvc.perform(withAuth(patch("/api/sources/" + sourceId + "/status"), a)
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("status", "PAUSED"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAUSED"));
        mockMvc.perform(withAuth(patch("/api/sources/" + sourceId + "/status"), a)
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("status", "ACTIVE"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));

        sourceRepository.updateStatus(sourceId, SourceStatus.EXPIRED);

        // H-1 / P0-1: EXPIRED -> ACTIVE -> 409
        mockMvc.perform(withAuth(patch("/api/sources/" + sourceId + "/status"), a)
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("status", "ACTIVE"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOURCE_EXPIRED"));
        // H-1 / P0-1: EXPIRED -> PAUSED (the 2-step EXPIRED->PAUSED->ACTIVE bypass) -> 409 too
        mockMvc.perform(withAuth(patch("/api/sources/" + sourceId + "/status"), a)
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("status", "PAUSED"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOURCE_EXPIRED"));
        assertThat(sourceRepository.findById(sourceId).orElseThrow().status()).isEqualTo(SourceStatus.EXPIRED);

        // Unknown status -> 400.
        mockMvc.perform(withAuth(patch("/api/sources/" + sourceId + "/status"), a)
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("status", "BOGUS"))))
                .andExpect(status().isBadRequest());

        // only /reauth can leave EXPIRED
        when(kidsnoteApiClient.login("kn-new", "kn-new-pass")).thenReturn(new KidsnoteSession("sess-new", "child-new"));
        Map<String, Object> reauth = new LinkedHashMap<>();
        reauth.put("kidsnoteUsername", "kn-new");
        reauth.put("kidsnotePassword", "kn-new-pass");
        mockMvc.perform(withAuth(post("/api/sources/" + sourceId + "/reauth"), a)
                        .contentType(MediaType.APPLICATION_JSON).content(json(reauth)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }

    // ---------- targets ----------

    @Test
    void targetCrudValidatesPathsAndNeverExposesPatOrCiphertext() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");

        // SFTP_OUTBOX happy path.
        MvcResult sftp = mockMvc.perform(withAuth(post("/api/targets"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("pixel1", "SFTP_OUTBOX", "pixel1/outbox", null, null))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.channelType").value("SFTP_OUTBOX"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.outboxSubDir").value("pixel1/outbox"))
                .andExpect(jsonPath("$.hasPat").value(false))
                .andReturn();
        long sftpId = objectMapper.readTree(body(sftp)).get("targetId").asLong();

        // Path traversal / boundary attempts -> 400 (P0-8).
        for (String evil : new String[] {
                "../escape", "/etc/passwd", "/abs/inside", "a/../../b", "sub/../../../x", "..", ".",
                "a/..", "sub/../x", "..\\win", "back\\slash", "with\0nul", "with\rreturn", "with\nnewline"}) {
            mockMvc.perform(withAuth(post("/api/targets"), a)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(targetRequest("evil", "SFTP_OUTBOX", evil, null, null))))
                    .andExpect(status().isBadRequest());
        }
        // a normal nested relative path is accepted
        mockMvc.perform(withAuth(post("/api/targets"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("nested", "SFTP_OUTBOX", "a/b/c", null, null))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.outboxSubDir").value("a/b/c"));

        // NAVER_MYBOX happy path (PAT + root folder required).
        MvcResult naver = mockMvc.perform(withAuth(post("/api/targets"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("mybox", "NAVER_MYBOX", null, SECRET_PAT, "root-9"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.channelType").value("NAVER_MYBOX"))
                .andExpect(jsonPath("$.hasPat").value(true))
                .andReturn();
        long naverId = objectMapper.readTree(body(naver)).get("targetId").asLong();

        // NAVER_MYBOX without PAT -> 400.
        mockMvc.perform(withAuth(post("/api/targets"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("mybox2", "NAVER_MYBOX", null, null, "root-9"))))
                .andExpect(status().isBadRequest());

        // GET list: no PAT, no ciphertext column in the JSON.
        MvcResult list = mockMvc.perform(withSession(get("/api/targets"), a))
                .andExpect(status().isOk())
                .andReturn();
        String listBody = body(list);
        assertThat(listBody)
                .doesNotContain(SECRET_PAT)
                .doesNotContain("encryptedConfigJson", "encrypted_config_json");
        assertThat(listBody).contains("pixel1/outbox");

        // The DB stores only ciphertext; the PAT plaintext appears nowhere.
        DeliveryTarget stored = targetRepository.findById(naverId).orElseThrow();
        assertThat(stored.encryptedConfigJson()).doesNotContain(SECRET_PAT);
        assertThat(CryptoContexts.decrypt(cryptoService, stored.encryptedConfigJson())).contains(SECRET_PAT);
        assertNoPlaintextAnywhere(SECRET_PAT);

        // PUT refreshes the config and reactivates (AUTH_FAILED -> ACTIVE).
        targetRepository.updateStatus(naverId, TargetStatus.AUTH_FAILED);
        mockMvc.perform(withAuth(put("/api/targets/" + naverId), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("mybox", "NAVER_MYBOX", null, "NEW-PAT-1", "root-9"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        // Channel type cannot be changed on update.
        mockMvc.perform(withAuth(put("/api/targets/" + sftpId), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("pixel1", "NAVER_MYBOX", null, "p", "r"))))
                .andExpect(status().isBadRequest());

        // DELETE removes the target.
        mockMvc.perform(withAuth(delete("/api/targets/" + naverId), a))
                .andExpect(status().isNoContent());
        assertThat(targetRepository.findById(naverId)).isEmpty();
        assertThat(targetRepository.findById(sftpId)).isPresent();
    }

    // ---------- IDOR ----------

    @Test
    void idorIsBlockedOnEveryMutation() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");
        LoginSession b = login("user-b", "pass-b-123");
        when(kidsnoteApiClient.login(anyString(), anyString())).thenReturn(new KidsnoteSession(PLAIN_SESSION, PLAIN_CHILD));

        long aSource = createSource(a, "a-source", KN_USER, KN_PASS);
        long aTarget = createSftpTarget(a, "a-target", "a/outbox");
        long bTarget = createSftpTarget(b, "b-target", "b/outbox");

        // B attacking A's source: reauth / status / delete -> 403, source untouched.
        Map<String, Object> reauth = new LinkedHashMap<>();
        reauth.put("kidsnoteUsername", "kn-evil");
        reauth.put("kidsnotePassword", "kn-evil-pass");
        mockMvc.perform(withAuth(post("/api/sources/" + aSource + "/reauth"), b)
                        .contentType(MediaType.APPLICATION_JSON).content(json(reauth)))
                .andExpect(status().isForbidden());
        mockMvc.perform(withAuth(patch("/api/sources/" + aSource + "/status"), b)
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("status", "PAUSED"))))
                .andExpect(status().isForbidden());
        mockMvc.perform(withAuth(delete("/api/sources/" + aSource), b))
                .andExpect(status().isForbidden());
        assertThat(sourceRepository.findById(aSource)).isPresent();

        // B attacking A's target: PUT / DELETE -> 403, target untouched.
        mockMvc.perform(withAuth(put("/api/targets/" + aTarget), b)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("hacked", "SFTP_OUTBOX", "evil", null, null))))
                .andExpect(status().isForbidden());
        mockMvc.perform(withAuth(delete("/api/targets/" + aTarget), b))
                .andExpect(status().isForbidden());
        assertThat(targetRepository.findById(aTarget)).isPresent();

        // Cross-owner subscription (A's source + B's target) as B -> 403, nothing stored.
        mockMvc.perform(withAuth(put("/api/subscriptions"), b)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("sourceId", aSource, "targetId", bTarget, "enabled", true))))
                .andExpect(status().isForbidden());
        assertThat(subscriptionRepository.findByOwnerUserId(userA.userId())).isEmpty();

        // Nonexistent ids -> 404.
        mockMvc.perform(withAuth(patch("/api/sources/999999/status"), a)
                        .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("status", "PAUSED"))))
                .andExpect(status().isNotFound());
        mockMvc.perform(withAuth(delete("/api/targets/999999"), a))
                .andExpect(status().isNotFound());

        // B's source list does not leak A's sources.
        MvcResult bSources = mockMvc.perform(withSession(get("/api/sources"), b))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(body(bSources)).doesNotContain("a-source");
    }

    // ---------- subscriptions ----------

    @Test
    void subscriptionUpsertRequiresOwnershipOfBothSides() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");
        when(kidsnoteApiClient.login(anyString(), anyString())).thenReturn(new KidsnoteSession(PLAIN_SESSION, PLAIN_CHILD));
        long sourceId = createSource(a, "a-source", KN_USER, KN_PASS);
        long targetId = createSftpTarget(a, "a-target", "a/outbox");

        mockMvc.perform(withAuth(put("/api/subscriptions"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("sourceId", sourceId, "targetId", targetId, "enabled", true))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceId").value(sourceId))
                .andExpect(jsonPath("$.targetId").value(targetId))
                .andExpect(jsonPath("$.enabled").value(true));

        mockMvc.perform(withSession(get("/api/subscriptions"), a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].sourceId").value(sourceId))
                .andExpect(jsonPath("$[0].enabled").value(true));

        // Toggle off.
        mockMvc.perform(withAuth(put("/api/subscriptions"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("sourceId", sourceId, "targetId", targetId, "enabled", false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false));
    }

    // ---------- cascade delete ----------

    @Test
    void deleteSourceCascadesJobsPhotosSubscriptionsAndStagingFiles() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");
        when(kidsnoteApiClient.login(anyString(), anyString())).thenReturn(new KidsnoteSession(PLAIN_SESSION, PLAIN_CHILD));
        long sourceId = createSource(a, "a-source", KN_USER, KN_PASS);
        long targetId = createSftpTarget(a, "a-target", "a/outbox");
        mockMvc.perform(withAuth(put("/api/subscriptions"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("sourceId", sourceId, "targetId", targetId, "enabled", true))))
                .andExpect(status().isOk());

        Path stagingFile = backupProperties.getStagingDir().resolve("img-1.jpg");
        Files.write(stagingFile, new byte[] {1, 2, 3});
        CollectedPhoto photo = photoRepository.insertOrIgnore(new CollectedPhoto(
                0, sourceId, "report-1", "img-1", Instant.now(), "img-1.jpg",
                stagingFile.toAbsolutePath().toString(), null)).orElseThrow();
        jobRepository.insertPendingIfAbsent(photo.photoId(), targetId, clock.instant());

        mockMvc.perform(withAuth(delete("/api/sources/" + sourceId), a))
                .andExpect(status().isNoContent());

        assertThat(sourceRepository.findById(sourceId)).isEmpty();
        assertThat(photoRepository.findById(photo.photoId())).isEmpty();
        assertThat(jobRepository.findByPhotoId(photo.photoId())).isEmpty();
        assertThat(subscriptionRepository.findBySourceId(sourceId)).isEmpty();
        assertThat(Files.exists(stagingFile)).isFalse();
        assertThat(targetRepository.findById(targetId)).isPresent();
    }

    // ---------- dashboard ----------

    @Test
    void dashboardIsOwnerScoped() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");
        LoginSession b = login("user-b", "pass-b-123");
        when(kidsnoteApiClient.login(anyString(), anyString())).thenReturn(new KidsnoteSession(PLAIN_SESSION, PLAIN_CHILD));

        // A: one EXPIRED + one ACTIVE source; one AUTH_FAILED + one QUOTA_FULL target.
        long expiredSource = createSource(a, "a-expired", KN_USER, KN_PASS);
        sourceRepository.updateStatus(expiredSource, SourceStatus.EXPIRED);
        sourceRepository.updateLastCheckedAt(expiredSource, Instant.parse("2026-05-20T06:30:00Z"));
        long activeSource = createSource(a, "a-active", KN_USER, KN_PASS);
        sourceRepository.updateLastCheckedAt(activeSource, Instant.parse("2026-06-01T00:00:00Z"));
        long authFailedTarget = createSftpTarget(a, "a-auth", "a1");
        targetRepository.updateStatus(authFailedTarget, TargetStatus.AUTH_FAILED);
        long quotaTarget = createSftpTarget(a, "a-quota", "a2");
        targetRepository.updateStatus(quotaTarget, TargetStatus.QUOTA_FULL);

        // Two photos with jobs: one PENDING, one SUCCESS (both on A's targets).
        Instant now = clock.instant();
        CollectedPhoto p1 = photoRepository.insertOrIgnore(new CollectedPhoto(
                0, activeSource, "r1", "img-d1", now, "img-d1.jpg", null, null)).orElseThrow();
        CollectedPhoto p2 = photoRepository.insertOrIgnore(new CollectedPhoto(
                0, activeSource, "r2", "img-d2", now, "img-d2.jpg", null, null)).orElseThrow();
        jobRepository.insertPendingIfAbsent(p1.photoId(), quotaTarget, now);
        jobRepository.insertPendingIfAbsent(p2.photoId(), authFailedTarget, now);
        long successJob = jobRepository.findByPhotoId(p2.photoId()).get(0).jobId();
        jobRepository.markSuccess(successJob, now);

        // B: a single ACTIVE source, nothing else.
        createSource(b, "b-source", KN_USER, KN_PASS);

        mockMvc.perform(withSession(get("/api/dashboard"), a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expiredSourcesCount").value(1))
                .andExpect(jsonPath("$.authFailedTargetsCount").value(1))
                .andExpect(jsonPath("$.quotaFullTargetsCount").value(1))
                .andExpect(jsonPath("$.sourcesCount").value(2))
                .andExpect(jsonPath("$.targetsCount").value(2))
                .andExpect(jsonPath("$.recentPhotosCount").value(2))
                .andExpect(jsonPath("$.lastCheckedAt").value("2026-06-01T00:00:00Z"))
                .andExpect(jsonPath("$.pendingJobs").value(1))
                .andExpect(jsonPath("$.successJobs").value(1))
                .andExpect(jsonPath("$.failedJobs").value(0))
                .andExpect(jsonPath("$.expiredJobs").value(0));

        // B sees only its own (empty) aggregate — no cross-owner leakage.
        mockMvc.perform(withSession(get("/api/dashboard"), b))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sourcesCount").value(1))
                .andExpect(jsonPath("$.targetsCount").value(0))
                .andExpect(jsonPath("$.expiredSourcesCount").value(0))
                .andExpect(jsonPath("$.authFailedTargetsCount").value(0))
                .andExpect(jsonPath("$.quotaFullTargetsCount").value(0))
                .andExpect(jsonPath("$.recentPhotosCount").value(0))
                .andExpect(jsonPath("$.pendingJobs").value(0));
    }

    // ---------- P1: target recovery/label/cascade, cross-owner isolation, client error mapping ----------

    @Test
    void quotaFullTargetRecoversViaPutAndDeleteCascadesChildren() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");
        long targetId = createSftpTarget(a, "a-target", "a/outbox");
        long sourceId = createSourceWithStub(a, "a-source");
        mockMvc.perform(withAuth(put("/api/subscriptions"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("sourceId", sourceId, "targetId", targetId, "enabled", true))))
                .andExpect(status().isOk());
        CollectedPhoto photo = photoRepository.insertOrIgnore(new CollectedPhoto(
                0, sourceId, "r1", "img-c1", clock.instant(), "img-c1.jpg", null, null)).orElseThrow();
        jobRepository.insertPendingIfAbsent(photo.photoId(), targetId, clock.instant());

        // QUOTA_FULL -> PUT with refreshed config -> ACTIVE (P1-5)
        targetRepository.updateStatus(targetId, TargetStatus.QUOTA_FULL);
        mockMvc.perform(withAuth(put("/api/targets/" + targetId), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("a-target-renamed", "SFTP_OUTBOX", "a/outbox-v2", null, null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.outboxSubDir").value("a/outbox-v2"));

        // label change is reflected in the list (P1-5)
        MvcResult list = mockMvc.perform(withSession(get("/api/targets"), a))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(body(list)).contains("a-target-renamed").doesNotContain("a-target\"");

        // DELETE cascades subscriptions + jobs (P1-5)
        mockMvc.perform(withAuth(delete("/api/targets/" + targetId), a))
                .andExpect(status().isNoContent());
        assertThat(targetRepository.findById(targetId)).isEmpty();
        assertThat(subscriptionRepository.findByOwnerUserId(userA.userId())).isEmpty();
        assertThat(jobRepository.findByPhotoId(photo.photoId())).isEmpty();
    }

    @Test
    void crossOwnerSubscriptionInBothDirectionsAndListIsolation() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");
        LoginSession b = login("user-b", "pass-b-123");
        long aSource = createSourceWithStub(a, "a-source");
        long aTarget = createSftpTarget(a, "a-target", "a/outbox");
        long bTarget = createSftpTarget(b, "b-target", "b/outbox");

        // A linking A's source to B's target -> 403 (reverse direction of the earlier IDOR test)
        mockMvc.perform(withAuth(put("/api/subscriptions"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("sourceId", aSource, "targetId", bTarget, "enabled", true))))
                .andExpect(status().isForbidden());
        assertThat(subscriptionRepository.findByOwnerUserId(userA.userId())).isEmpty();

        // GET isolation: B sees none of A's targets/sources/subscriptions
        MvcResult bTargets = mockMvc.perform(withSession(get("/api/targets"), b)).andExpect(status().isOk()).andReturn();
        assertThat(body(bTargets)).doesNotContain("a-target").contains("b-target");
        MvcResult bSubs = mockMvc.perform(withSession(get("/api/subscriptions"), b)).andExpect(status().isOk()).andReturn();
        assertThat(body(bSubs)).isEqualTo("[]");
        MvcResult bSources = mockMvc.perform(withSession(get("/api/sources"), b)).andExpect(status().isOk()).andReturn();
        assertThat(body(bSources)).doesNotContain("a-source");

        // A's own list sees its own resources
        MvcResult aTargets = mockMvc.perform(withSession(get("/api/targets"), a)).andExpect(status().isOk()).andReturn();
        assertThat(body(aTargets)).contains("a-target");
    }

    @Test
    void kidsnoteTransportFailureIs502AndNaverInputIsHardened() throws Exception {
        LoginSession a = login("user-a", "pass-a-123");

        // P1-7: KidsnoteApiException (transport) -> 502, static message
        when(kidsnoteApiClient.login(anyString(), anyString())).thenThrow(new KidsnoteApiException("boom"));
        MvcResult unavailable = mockMvc.perform(withAuth(post("/api/sources"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(sourceRequest("s", KN_USER, KN_PASS))))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("KIDSNOTE_UNAVAILABLE"))
                .andReturn();
        assertThat(body(unavailable)).doesNotContain(KN_USER, KN_PASS);

        // P1-7: NAVER_MYBOX missing rootFolderId -> 400
        mockMvc.perform(withAuth(post("/api/targets"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("m", "NAVER_MYBOX", null, "some-pat", null))))
                .andExpect(status().isBadRequest());

        // P1-7: PAT with control characters -> 400 (header injection guard)
        mockMvc.perform(withAuth(post("/api/targets"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("m", "NAVER_MYBOX", null, "pat\r\nX-Injected: 1", "root-1"))))
                .andExpect(status().isBadRequest());

        // P1-7: PAT longer than 2048 chars -> 400 (@Size)
        String longPat = "p".repeat(2049);
        mockMvc.perform(withAuth(post("/api/targets"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("m", "NAVER_MYBOX", null, longPat, "root-1"))))
                .andExpect(status().isBadRequest());

        // boundary: exactly 2048 chars is accepted
        mockMvc.perform(withAuth(post("/api/targets"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest("m", "NAVER_MYBOX", null, "p".repeat(2048), "root-1"))))
                .andExpect(status().isCreated());
    }

    // ---------- helpers ----------

    private long createSourceWithStub(LoginSession session, String label) throws Exception {
        when(kidsnoteApiClient.login(anyString(), anyString())).thenReturn(new KidsnoteSession(PLAIN_SESSION, PLAIN_CHILD));
        return createSource(session, label, KN_USER, KN_PASS);
    }

    private long createSource(LoginSession session, String label, String knUser, String knPass) throws Exception {
        MvcResult result = mockMvc.perform(withAuth(post("/api/sources"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(sourceRequest(label, knUser, knPass))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(body(result)).get("sourceId").asLong();
    }

    private long createSftpTarget(LoginSession session, String label, String subDir) throws Exception {
        MvcResult result = mockMvc.perform(withAuth(post("/api/targets"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetRequest(label, "SFTP_OUTBOX", subDir, null, null))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(body(result)).get("targetId").asLong();
    }

    private Map<String, Object> sourceRequest(String label, String knUser, String knPass) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("label", label);
        map.put("kidsnoteUsername", knUser);
        map.put("kidsnotePassword", knPass);
        return map;
    }

    private Map<String, Object> targetRequest(String label, String channelType, String sftpSubDir, String pat,
            String rootFolderId) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("label", label);
        map.put("channelType", channelType);
        map.put("sftpSubDir", sftpSubDir);
        map.put("naverPat", pat);
        map.put("naverRootFolderId", rootFolderId);
        return map;
    }

    /** Scans EVERY table/column of the SQLite DB and asserts no plaintext secret is stored anywhere. */
    private void assertNoPlaintextAnywhere(String... secrets) {
        List<String> tables = jdbcTemplate.queryForList(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'", String.class);
        for (String table : tables) {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList("SELECT * FROM \"" + table + "\"");
            for (Map<String, Object> row : rows) {
                for (Object value : row.values()) {
                    if (value == null) {
                        continue;
                    }
                    String text = value.toString();
                    for (String secret : secrets) {
                        assertThat(text).as("plaintext secret found in table '%s'", table).doesNotContain(secret);
                    }
                }
            }
        }
    }
}
