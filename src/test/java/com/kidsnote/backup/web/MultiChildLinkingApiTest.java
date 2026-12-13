package com.kidsnote.backup.web;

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
import com.kidsnote.backup.client.KidsnoteChildInfo;
import com.kidsnote.backup.client.KidsnoteLoginChildren;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.SourceStatus;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.KidsnoteSourceRepository;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoService;
import com.kidsnote.backup.web.dto.LinkChildrenRequest;
import com.kidsnote.backup.web.dto.PreviewChildrenRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Multi-child linking API tests ({@code POST /api/sources/preview-children} +
 * {@code POST /api/sources/link-children}). The kidsnote client is a Mockito
 * stub — zero external network calls.
 *
 * <p>Covered: preview returns all children + a one-time {@code previewToken}
 * and NEVER the {@code sessionid}; link persists one encrypted source per
 * selected child (201); token reuse -> 400 {@code INVALID_PREVIEW_TOKEN};
 * cross-owner token use -> 400 {@code INVALID_PREVIEW_TOKEN} (no existence
 * leak); forged childId -> 400 {@code INVALID_CHILD_SELECTION} WITHOUT
 * consuming the token; DTO/record masking; 401 unauthenticated; 403 missing
 * CSRF. Zero-credential: no kidsnote credential or plaintext session anywhere
 * in the DB.</p>
 */
class MultiChildLinkingApiTest extends WebIntegrationTestSupport {

    private static final String KN_USER = "kn-multi-user";
    private static final String KN_PASS = "kn-multi-pass-SECRET";
    private static final String PLAIN_SESSION = "plain-session-multi-SECRET";
    private static final String CHILD_A = "child-alpha-1";
    private static final String CHILD_B = "child-beta-2";

    @MockitoBean
    private KidsnoteApiClient kidsnoteApiClient;

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private KidsnoteSourceRepository sourceRepository;
    @Autowired
    private CryptoService cryptoService;

    private User userA;
    private User userB;

    @BeforeEach
    void resetDatabaseAndCreateUsers() {
        jdbcTemplate.update("DELETE FROM delivery_jobs");
        jdbcTemplate.update("DELETE FROM subscriptions");
        jdbcTemplate.update("DELETE FROM collected_photos");
        jdbcTemplate.update("DELETE FROM delivery_targets");
        jdbcTemplate.update("DELETE FROM kidsnote_sources");
        jdbcTemplate.update("DELETE FROM invite_codes");
        jdbcTemplate.update("DELETE FROM users");
        userA = userRepository.insert(new User(0, "mc-user-a", passwordEncoder.encode("pass-a-123"), UserRole.USER, null, null));
        userB = userRepository.insert(new User(0, "mc-user-b", passwordEncoder.encode("pass-b-123"), UserRole.USER, null, null));
        when(kidsnoteApiClient.loginWithChildren(anyString(), anyString())).thenReturn(
                new KidsnoteLoginChildren(PLAIN_SESSION, List.of(
                        new KidsnoteChildInfo(CHILD_A, "첫째", "햇살어린이집", "햇님반"),
                        new KidsnoteChildInfo(CHILD_B, "둘째", "달빛어린이집", "달반"))));
    }

    @Test
    void previewThenLinkTwoChildrenPersistsTwoEncryptedSources() throws Exception {
        LoginSession a = login("mc-user-a", "pass-a-123");

        // step 1: preview — 200, 2 children, previewToken present, session NEVER exposed
        MvcResult preview = mockMvc.perform(withAuth(post("/api/sources/preview-children"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("kidsnoteUsername", KN_USER, "kidsnotePassword", KN_PASS))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.previewToken").isString())
                .andExpect(jsonPath("$.children.length()").value(2))
                .andExpect(jsonPath("$.children[0].childId").value(CHILD_A))
                .andExpect(jsonPath("$.children[0].name").value("첫째"))
                .andExpect(jsonPath("$.children[0].centerName").value("햇살어린이집"))
                .andExpect(jsonPath("$.children[0].className").value("햇님반"))
                .andExpect(jsonPath("$.children[1].childId").value(CHILD_B))
                .andReturn();
        String previewBody = body(preview);
        assertThat(previewBody)
                .doesNotContain(PLAIN_SESSION, KN_USER, KN_PASS)
                .doesNotContain("sessionId", "sessionid", "session_id");
        String previewToken = objectMapper.readTree(previewBody).get("previewToken").asText();
        assertThat(previewToken).isNotBlank();

        // step 2: link BOTH children (one with a custom label, one with an empty label)
        Map<String, Object> linkBody = new LinkedHashMap<>();
        linkBody.put("previewToken", previewToken);
        linkBody.put("children", List.of(
                Map.of("childId", CHILD_A, "label", "  첫째별명  "),
                Map.of("childId", CHILD_B, "label", "")));
        MvcResult link = mockMvc.perform(withAuth(post("/api/sources/link-children"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(linkBody)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].label").value("첫째별명"))
                .andExpect(jsonPath("$[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$[1].label").value("둘째"))
                .andReturn();
        String linkBodyText = body(link);
        assertThat(linkBodyText)
                .doesNotContain(PLAIN_SESSION, CHILD_A, CHILD_B, KN_USER, KN_PASS)
                .doesNotContain("encryptedChildId", "encryptedSessionId");

        // DB: exactly two ACTIVE rows for user A, only AES-256-GCM ciphertext inside
        List<KidsnoteSource> rows = sourceRepository.findByOwnerUserId(userA.userId());
        assertThat(rows).hasSize(2);
        for (KidsnoteSource row : rows) {
            assertThat(row.status()).isEqualTo(SourceStatus.ACTIVE);
            assertThat(row.encryptedSessionId()).isNotEqualTo(PLAIN_SESSION);
            assertThat(CryptoContexts.decrypt(cryptoService, row.encryptedSessionId())).isEqualTo(PLAIN_SESSION);
        }
        assertThat(rows.stream().map(r -> CryptoContexts.decrypt(cryptoService, r.encryptedChildId())).toList())
                .containsExactlyInAnyOrder(CHILD_A, CHILD_B);
        // each row got its own ciphertext (fresh IV per row)
        assertThat(rows.get(0).encryptedSessionId()).isNotEqualTo(rows.get(1).encryptedSessionId());
        assertThat(rows.get(0).encryptedChildId()).isNotEqualTo(rows.get(1).encryptedChildId());

        // full DB scan: no plaintext secret in ANY table/column
        assertNoPlaintextAnywhere(KN_USER, KN_PASS, PLAIN_SESSION, CHILD_A, CHILD_B);
    }

    @Test
    void previewTokenIsSingleUse() throws Exception {
        LoginSession a = login("mc-user-a", "pass-a-123");
        String token = preview(a);

        mockMvc.perform(withAuth(post("/api/sources/link-children"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(linkRequest(token, List.of(Map.of("childId", CHILD_A, "label", ""))))))
                .andExpect(status().isCreated());

        // same token again -> 400 INVALID_PREVIEW_TOKEN (one-time consumption)
        MvcResult reuse = mockMvc.perform(withAuth(post("/api/sources/link-children"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(linkRequest(token, List.of(Map.of("childId", CHILD_B, "label", ""))))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PREVIEW_TOKEN"))
                .andReturn();
        assertThat(body(reuse)).doesNotContain(CHILD_B, PLAIN_SESSION);
        assertThat(sourceRepository.findByOwnerUserId(userA.userId())).hasSize(1);
    }

    @Test
    void foreignOwnerPreviewTokenIsRejectedWithoutExistenceLeak() throws Exception {
        LoginSession a = login("mc-user-a", "pass-a-123");
        LoginSession b = login("mc-user-b", "pass-b-123");
        String tokenOfA = preview(a);

        // B tries to consume A's token -> same 400 INVALID_PREVIEW_TOKEN as an unknown token
        MvcResult foreign = mockMvc.perform(withAuth(post("/api/sources/link-children"), b)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(linkRequest(tokenOfA, List.of(Map.of("childId", CHILD_A, "label", ""))))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PREVIEW_TOKEN"))
                .andReturn();
        assertThat(body(foreign)).doesNotContain(CHILD_A, PLAIN_SESSION);

        MvcResult unknown = mockMvc.perform(withAuth(post("/api/sources/link-children"), b)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(linkRequest("no-such-token", List.of(Map.of("childId", CHILD_A, "label", ""))))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PREVIEW_TOKEN"))
                .andReturn();
        // identical code+message for foreign vs unknown token (existence not revealed)
        assertThat(body(foreign)).isEqualTo(body(unknown));

        // nothing was created for B; A can still use the token
        assertThat(sourceRepository.findByOwnerUserId(userB.userId())).isEmpty();
        mockMvc.perform(withAuth(post("/api/sources/link-children"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(linkRequest(tokenOfA, List.of(Map.of("childId", CHILD_A, "label", ""))))))
                .andExpect(status().isCreated());
    }

    @Test
    void forgedChildIdIsRejectedAndDoesNotConsumeTheToken() throws Exception {
        LoginSession a = login("mc-user-a", "pass-a-123");
        String token = preview(a);

        MvcResult forged = mockMvc.perform(withAuth(post("/api/sources/link-children"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(linkRequest(token, List.of(
                                Map.of("childId", CHILD_A, "label", ""),
                                Map.of("childId", "forged-child-999", "label", ""))))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHILD_SELECTION"))
                .andReturn();
        assertThat(body(forged)).doesNotContain("forged-child-999", CHILD_A, PLAIN_SESSION);
        assertThat(sourceRepository.findByOwnerUserId(userA.userId())).isEmpty();

        // token NOT consumed: a valid selection afterwards still succeeds
        mockMvc.perform(withAuth(post("/api/sources/link-children"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(linkRequest(token, List.of(Map.of("childId", CHILD_B, "label", "우리아들"))))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$[0].label").value("우리아들"));
        assertThat(sourceRepository.findByOwnerUserId(userA.userId())).hasSize(1);
    }

    @Test
    void childWithoutNameFallsBackToDefaultLabel() throws Exception {
        when(kidsnoteApiClient.loginWithChildren(anyString(), anyString())).thenReturn(
                new KidsnoteLoginChildren(PLAIN_SESSION,
                        List.of(new KidsnoteChildInfo("nameless-child-1", "", null, null))));
        LoginSession a = login("mc-user-a", "pass-a-123");
        String token = preview(a);

        mockMvc.perform(withAuth(post("/api/sources/link-children"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(linkRequest(token, List.of(Map.of("childId", "nameless-child-1"))))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$[0].label").value("우리 아이"));
    }

    @Test
    void maskingOfPreviewDtosAndClientRecords() {
        PreviewChildrenRequest req = new PreviewChildrenRequest(KN_USER, KN_PASS);
        assertThat(req.toString()).doesNotContain(KN_USER, KN_PASS);
        assertThat(req.toString()).contains("kidsnoteUsername=***").contains("kidsnotePassword=***");

        KidsnoteChildInfo child = new KidsnoteChildInfo(CHILD_A, "첫째", "원", "반");
        assertThat(child.toString()).doesNotContain(CHILD_A);
        assertThat(child.toString()).contains("childId=***");

        KidsnoteLoginChildren login = new KidsnoteLoginChildren(PLAIN_SESSION, List.of(child));
        assertThat(login.toString()).doesNotContain(PLAIN_SESSION, CHILD_A);
        assertThat(login.toString()).contains("sessionId=***");

        LinkChildrenRequest link = new LinkChildrenRequest("token-SECRET-1",
                List.of(new LinkChildrenRequest.ChildSelection(CHILD_A, "라벨")));
        assertThat(link.toString()).doesNotContain("token-SECRET-1", CHILD_A);
        assertThat(link.children().get(0).toString()).doesNotContain(CHILD_A);
    }

    @Test
    void unauthenticatedAndCsrfMissingRequestsAreRejected() throws Exception {
        // valid CSRF pair but NO session -> 401 UNAUTHORIZED (JSON, never a redirect)
        Csrf csrf = fetchCsrf();
        mockMvc.perform(post("/api/sources/preview-children")
                        .cookie(csrf.cookie())
                        .header("X-XSRF-TOKEN", csrf.rawToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("kidsnoteUsername", KN_USER, "kidsnotePassword", KN_PASS))))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/sources/link-children")
                        .cookie(csrf.cookie())
                        .header("X-XSRF-TOKEN", csrf.rawToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(linkRequest("any-token", List.of(Map.of("childId", CHILD_A))))))
                .andExpect(status().isUnauthorized());

        // authenticated session but NO CSRF header -> 403 CSRF_REJECTED
        LoginSession a = login("mc-user-a", "pass-a-123");
        mockMvc.perform(post("/api/sources/preview-children")
                        .session(a.session())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("kidsnoteUsername", KN_USER, "kidsnotePassword", KN_PASS))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
        mockMvc.perform(post("/api/sources/link-children")
                        .session(a.session())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(linkRequest("any-token", List.of(Map.of("childId", CHILD_A))))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
    }

    // ---------- helpers ----------

    private String preview(LoginSession session) throws Exception {
        MvcResult result = mockMvc.perform(withAuth(post("/api/sources/preview-children"), session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("kidsnoteUsername", KN_USER, "kidsnotePassword", KN_PASS))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(body(result)).get("previewToken").asText();
    }

    private Map<String, Object> linkRequest(String previewToken, List<Map<String, Object>> children) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("previewToken", previewToken);
        map.put("children", children);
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
