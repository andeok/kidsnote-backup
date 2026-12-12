package com.kidsnote.backup.web;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;

import com.kidsnote.backup.channel.NaverMyboxHandler;
import com.kidsnote.backup.channel.SftpOutboxHandler;
import com.kidsnote.backup.client.KidsnoteApiClient;
import com.kidsnote.backup.client.KidsnoteSession;
import com.kidsnote.backup.client.NaverMyboxApiClient;
import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.repository.KidsnoteSourceRepository;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P0-6 round-trip: resources created through the Phase 4 REST API are read
 * back from the DB, decrypted with {@link CryptoContexts} exactly like the
 * Phase 3 services do, and fed into the REAL Phase 3 channel handlers
 * ({@link SftpOutboxHandler}, {@link NaverMyboxHandler}) — proving the API
 * writes configs in the format the batch engine consumes. No external network.
 */
class TargetConfigRoundTripTest extends WebIntegrationTestSupport {

    private static final String SECRET_PAT = "roundtrip-pat-secret-1";

    @MockitoBean
    private KidsnoteApiClient kidsnoteApiClient;

    @MockitoBean
    private NaverMyboxApiClient naverMyboxApiClient;

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private KidsnoteSourceRepository sourceRepository;
    @Autowired
    private DeliveryTargetRepository targetRepository;
    @Autowired
    private CryptoService cryptoService;
    @Autowired
    private BackupProperties backupProperties;
    @Autowired
    private SftpOutboxHandler sftpOutboxHandler;
    @Autowired
    private NaverMyboxHandler naverMyboxHandler;
    @Autowired
    private Clock clock;

    private LoginSession session;

    @BeforeEach
    void setUp() throws Exception {
        jdbcTemplate.update("DELETE FROM delivery_jobs");
        jdbcTemplate.update("DELETE FROM subscriptions");
        jdbcTemplate.update("DELETE FROM collected_photos");
        jdbcTemplate.update("DELETE FROM delivery_targets");
        jdbcTemplate.update("DELETE FROM kidsnote_sources");
        jdbcTemplate.update("DELETE FROM invite_codes");
        jdbcTemplate.update("DELETE FROM users");
        userRepository.insert(new User(0, "rt-user", passwordEncoder.encode("pass-rt-123"), UserRole.USER, null, null));
        session = login("rt-user", "pass-rt-123");
    }

    @Test
    void apiCreatedResourcesRoundTripThroughPhase3Components() throws Exception {
        // --- create a kidsnote source via the API (mocked one-shot login) ---
        when(kidsnoteApiClient.login("kn-rt", "kn-rt-pass"))
                .thenReturn(new KidsnoteSession("rt-session-secret", "rt-child-secret"));
        Map<String, Object> sourceReq = new LinkedHashMap<>();
        sourceReq.put("label", "rt-source");
        sourceReq.put("kidsnoteUsername", "kn-rt");
        sourceReq.put("kidsnotePassword", "kn-rt-pass");
        MvcResult sourceResult = mockMvc.perform(withAuth(post("/api/sources"), session)
                        .contentType(MediaType.APPLICATION_JSON).content(json(sourceReq)))
                .andExpect(status().isCreated())
                .andReturn();
        long sourceId = objectMapper.readTree(body(sourceResult)).get("sourceId").asLong();

        // --- create SFTP_OUTBOX + NAVER_MYBOX targets via the API ---
        MvcResult sftpResult = mockMvc.perform(withAuth(post("/api/targets"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetReq("rt-sftp", "SFTP_OUTBOX", "rt/outbox", null, null))))
                .andExpect(status().isCreated())
                .andReturn();
        long sftpId = objectMapper.readTree(body(sftpResult)).get("targetId").asLong();

        MvcResult naverResult = mockMvc.perform(withAuth(post("/api/targets"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(targetReq("rt-naver", "NAVER_MYBOX", null, SECRET_PAT, "root-rt-9"))))
                .andExpect(status().isCreated())
                .andReturn();
        long naverId = objectMapper.readTree(body(naverResult)).get("targetId").asLong();

        // --- source round-trip: decrypt exactly like KidsnoteCollectionService ---
        KidsnoteSource storedSource = sourceRepository.findById(sourceId).orElseThrow();
        String sessionId = CryptoContexts.decrypt(cryptoService, storedSource.encryptedSessionId());
        String childId = CryptoContexts.decrypt(cryptoService, storedSource.encryptedChildId());
        assertThat(sessionId).isEqualTo("rt-session-secret");
        assertThat(childId).isEqualTo("rt-child-secret");

        // --- SFTP target round-trip through the real handler ---
        DeliveryTarget sftpTarget = targetRepository.findById(sftpId).orElseThrow();
        String sftpConfig = CryptoContexts.decrypt(cryptoService, sftpTarget.encryptedConfigJson());
        Path stagingFile = backupProperties.getStagingDir().resolve("rt-img.jpg");
        Files.write(stagingFile, new byte[] {9, 9, 9});
        CollectedPhoto photo = new CollectedPhoto(1L, sourceId, "rt-report", "rt-img",
                Instant.parse("2026-06-15T01:00:00Z"), "rt-img.jpg", stagingFile.toAbsolutePath().toString(), null);
        sftpOutboxHandler.deliver(sftpTarget, sftpConfig, photo, stagingFile);
        Path expected = backupProperties.getOutboxBaseDir().resolve("rt/outbox").resolve("rt-img.jpg");
        assertThat(expected).exists();
        assertThat(Files.readAllBytes(expected)).containsExactly(9, 9, 9);
        // staging original survives (copy-then-move semantics)
        assertThat(stagingFile).exists();

        // --- NAVER target round-trip through the real handler (mocked mybox API) ---
        DeliveryTarget naverTarget = targetRepository.findById(naverId).orElseThrow();
        String naverConfig = CryptoContexts.decrypt(cryptoService, naverTarget.encryptedConfigJson());
        when(naverMyboxApiClient.ensureMonthlyFolder(eq(naverId), eq(SECRET_PAT), eq("root-rt-9"), anyString()))
                .thenReturn("folder-2026-06");
        naverMyboxHandler.deliver(naverTarget, naverConfig, photo, stagingFile);
        // the PAT that travelled API -> AES-GCM DB -> decrypt -> handler is the original one
        verify(naverMyboxApiClient).ensureMonthlyFolder(eq(naverId), eq(SECRET_PAT), eq("root-rt-9"), eq("2026-06"));
        verify(naverMyboxApiClient).uploadFile(eq(SECRET_PAT), eq("folder-2026-06"), any(Path.class), eq("rt-img.jpg"));
    }

    private Map<String, Object> targetReq(String label, String channelType, String sftpSubDir, String pat,
            String rootFolderId) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("label", label);
        map.put("channelType", channelType);
        map.put("sftpSubDir", sftpSubDir);
        map.put("naverPat", pat);
        map.put("naverRootFolderId", rootFolderId);
        return map;
    }
}
