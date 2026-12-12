package com.kidsnote.backup.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;

import com.kidsnote.backup.client.KidsnoteApiClient;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Web API tests for the ONEDRIVE channel (channel 3-B): CRUD through
 * {@code /api/targets} with {@code oneDriveClientId} / {@code oneDriveRefreshToken}
 * / optional {@code oneDriveClientSecret} / {@code oneDriveFolderPath}
 * (default {@code Kidsnote}), folder-path validation (traversal / absolute /
 * control chars -> 400), and strict secret non-exposure: the API responses and
 * the DB row must never contain the client id / client secret / refresh token
 * values — only the AES-256-GCM ciphertext and the non-sensitive
 * {@code folderPath} + {@code hasCredentials} summary. No external network.
 */
class OneDriveTargetApiTest extends WebIntegrationTestSupport {

    private static final String CLIENT_ID = "od-client-secret-id-1";
    private static final String CLIENT_SECRET = "od-client-secret-value-2";
    private static final String REFRESH_TOKEN = "od-refresh-token-value-3";

    @MockitoBean
    private KidsnoteApiClient kidsnoteApiClient;

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private DeliveryTargetRepository targetRepository;
    @Autowired
    private CryptoService cryptoService;

    private LoginSession session;

    @BeforeEach
    void setUpUser() {
        jdbcTemplate.update("DELETE FROM delivery_jobs");
        jdbcTemplate.update("DELETE FROM subscriptions");
        jdbcTemplate.update("DELETE FROM collected_photos");
        jdbcTemplate.update("DELETE FROM delivery_targets");
        jdbcTemplate.update("DELETE FROM kidsnote_sources");
        jdbcTemplate.update("DELETE FROM invite_codes");
        jdbcTemplate.update("DELETE FROM users");
        userRepository.insert(new User(0, "od-user", passwordEncoder.encode("pass-od-123"), UserRole.USER, null, null));
        try {
            session = login("od-user", "pass-od-123");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> oneDriveRequest(String label, String clientId, String clientSecret,
            String refreshToken, String folderPath) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("label", label);
        map.put("channelType", "ONEDRIVE");
        map.put("sftpSubDir", null);
        map.put("naverPat", null);
        map.put("naverRootFolderId", null);
        map.put("oneDriveClientId", clientId);
        map.put("oneDriveClientSecret", clientSecret);
        map.put("oneDriveRefreshToken", refreshToken);
        map.put("oneDriveFolderPath", folderPath);
        return map;
    }

    @Test
    void onedriveTargetCrudValidatesFolderPathAndNeverExposesSecrets() throws Exception {
        // --- create happy path (explicit folder path + client secret) ---
        MvcResult created = mockMvc.perform(withAuth(post("/api/targets"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(oneDriveRequest("내 OneDrive", CLIENT_ID, CLIENT_SECRET, REFRESH_TOKEN, "My Backup"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.channelType").value("ONEDRIVE"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.folderPath").value("My Backup"))
                .andExpect(jsonPath("$.hasCredentials").value(true))
                .andExpect(jsonPath("$.hasPat").value(false))
                .andReturn();
        String createdBody = body(created);
        assertThat(createdBody)
                .doesNotContain(CLIENT_ID, CLIENT_SECRET, REFRESH_TOKEN)
                .doesNotContain("encryptedConfigJson", "encrypted_config_json");
        long targetId = objectMapper.readTree(createdBody).get("targetId").asLong();

        // --- default folder path is Kidsnote ---
        MvcResult defaulted = mockMvc.perform(withAuth(post("/api/targets"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(oneDriveRequest("기본 폴더", CLIENT_ID, null, REFRESH_TOKEN, null))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.folderPath").value("Kidsnote"))
                .andExpect(jsonPath("$.hasCredentials").value(true))
                .andReturn();
        long defaultId = objectMapper.readTree(body(defaulted)).get("targetId").asLong();

        // --- required-field validation ---
        mockMvc.perform(withAuth(post("/api/targets"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(oneDriveRequest("x", null, null, REFRESH_TOKEN, null))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ONEDRIVE_CLIENT_ID_REQUIRED"));
        mockMvc.perform(withAuth(post("/api/targets"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(oneDriveRequest("x", CLIENT_ID, null, " ", null))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ONEDRIVE_REFRESH_TOKEN_REQUIRED"));

        // --- folder path validation: traversal / absolute / control chars -> 400 ---
        for (String evil : new String[] {"../escape", "a/../b", "..", ".", "/abs/path", "a\\b", "with\0nul",
                "with\rreturn", "with\nnewline", "a//b"}) {
            mockMvc.perform(withAuth(post("/api/targets"), session)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(oneDriveRequest("evil", CLIENT_ID, null, REFRESH_TOKEN, evil))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_ONEDRIVE_FOLDER_PATH"));
        }
        // a normal nested relative path is accepted
        mockMvc.perform(withAuth(post("/api/targets"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(oneDriveRequest("nested", CLIENT_ID, null, REFRESH_TOKEN, "a/b/c"))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.folderPath").value("a/b/c"));

        // --- GET list: summary only, never the secrets ---
        MvcResult list = mockMvc.perform(withSession(get("/api/targets"), session))
                .andExpect(status().isOk())
                .andReturn();
        String listBody = body(list);
        assertThat(listBody)
                .contains("My Backup")
                .contains("Kidsnote")
                .doesNotContain(CLIENT_ID, CLIENT_SECRET, REFRESH_TOKEN)
                .doesNotContain("encryptedConfigJson", "encrypted_config_json");

        // --- DB holds only AES-256-GCM ciphertext; decrypting yields the config ---
        DeliveryTarget stored = targetRepository.findById(targetId).orElseThrow();
        assertThat(stored.encryptedConfigJson()).doesNotContain(CLIENT_ID, CLIENT_SECRET, REFRESH_TOKEN);
        String decrypted = CryptoContexts.decrypt(cryptoService, stored.encryptedConfigJson());
        assertThat(decrypted)
                .contains("\"clientId\":\"" + CLIENT_ID + "\"")
                .contains("\"clientSecret\":\"" + CLIENT_SECRET + "\"")
                .contains("\"refreshToken\":\"" + REFRESH_TOKEN + "\"")
                .contains("\"folderPath\":\"My Backup\"");
        // the client-secret-less target must not carry a clientSecret key at all
        DeliveryTarget noSecret = targetRepository.findById(defaultId).orElseThrow();
        assertThat(CryptoContexts.decrypt(cryptoService, noSecret.encryptedConfigJson()))
                .contains("\"folderPath\":\"Kidsnote\"")
                .doesNotContain("clientSecret");

        // --- PUT refreshes the config and reactivates (AUTH_FAILED -> ACTIVE) ---
        targetRepository.updateStatus(targetId, TargetStatus.AUTH_FAILED);
        String newRefreshToken = "od-refresh-token-value-NEW-4";
        mockMvc.perform(withAuth(put("/api/targets/" + targetId), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(oneDriveRequest("내 OneDrive", CLIENT_ID, CLIENT_SECRET, newRefreshToken, "My Backup"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.folderPath").value("My Backup"));
        DeliveryTarget updated = targetRepository.findById(targetId).orElseThrow();
        assertThat(CryptoContexts.decrypt(cryptoService, updated.encryptedConfigJson()))
                .contains(newRefreshToken)
                .doesNotContain(REFRESH_TOKEN);

        // --- channel type cannot be changed on update ---
        Map<String, Object> mismatch = new LinkedHashMap<>();
        mismatch.put("label", "x");
        mismatch.put("channelType", "NAVER_MYBOX");
        mismatch.put("naverPat", "p");
        mismatch.put("naverRootFolderId", "r");
        mockMvc.perform(withAuth(put("/api/targets/" + targetId), session)
                        .contentType(MediaType.APPLICATION_JSON).content(json(mismatch)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CHANNEL_TYPE_MISMATCH"));

        // --- DELETE ---
        mockMvc.perform(withAuth(delete("/api/targets/" + targetId), session))
                .andExpect(status().isNoContent());
        assertThat(targetRepository.findById(targetId)).isEmpty();
        assertThat(targetRepository.findById(defaultId)).isPresent();
    }
}
