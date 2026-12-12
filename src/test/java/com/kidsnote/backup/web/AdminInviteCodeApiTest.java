package com.kidsnote.backup.web;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;

import com.kidsnote.backup.domain.InviteCode;
import com.kidsnote.backup.repository.InviteCodeRepository;
import com.kidsnote.backup.repository.InviteCodeRepository.InviteCodeRow;
import com.kidsnote.backup.repository.UserRepository;

import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for the admin invite-code list &amp; delete endpoints:
 * {@code GET /api/admin/invite-codes} (id included, plaintext never exposed)
 * and {@code DELETE /api/admin/invite-codes/{id}} (204 unused / 409 used /
 * 404 missing / 403 for plain USER and for missing CSRF). In-memory DB,
 * scheduling off, no external network. Uses its own bootstrap admin so the
 * Spring context (and in-memory DB) is isolated from the other web tests.
 */
class AdminInviteCodeApiTest extends WebIntegrationTestSupport {

    private static final String ADMIN_USER = "inviteadmin";
    private static final String ADMIN_PASS = "invite-admin-pass-123";

    @Autowired
    private InviteCodeRepository inviteCodeRepository;

    @Autowired
    private UserRepository userRepository;

    @DynamicPropertySource
    static void bootstrapAdminProperties(DynamicPropertyRegistry registry) {
        registry.add("app.bootstrap-admin.username", () -> ADMIN_USER);
        registry.add("app.bootstrap-admin.password", () -> ADMIN_PASS);
    }

    @Test
    void listInviteCodesIncludesOpaqueIdAndNeverExposesPlaintextCode() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        String plaintext = issueInviteCode(admin, 72);
        assertThat(plaintext).isNotBlank();

        MvcResult list = mockMvc.perform(withSession(get("/api/admin/invite-codes"), admin))
                .andExpect(status().isOk())
                .andReturn();
        String body = body(list);
        // SECURITY: the plaintext code must NEVER appear in the list response.
        assertThat(body).doesNotContain(plaintext);

        JsonNode array = objectMapper.readTree(body);
        assertThat(array.isArray()).isTrue();
        assertThat(array.size()).isGreaterThanOrEqualTo(1);
        JsonNode entry = array.get(0);
        // every element carries the opaque numeric id plus the masked code + metadata
        assertThat(entry.get("id").isNumber()).as("id must be a number").isTrue();
        assertThat(entry.get("id").asLong()).isPositive();
        assertThat(entry.get("codeMasked").asText()).isNotBlank();
        assertThat(entry.get("codeMasked").asText()).doesNotContain(plaintext);
        assertThat(entry.has("used")).isTrue();
        assertThat(entry.has("expired")).isTrue();
        assertThat(entry.has("expiresAt")).isTrue();
        assertThat(entry.has("createdAt")).isTrue();
        // masking shape: first/last 4 chars around ***
        assertThat(entry.get("codeMasked").asText())
                .isEqualTo(plaintext.substring(0, 4) + "***" + plaintext.substring(plaintext.length() - 4));

        // the id in the response matches the DB rowid of the issued code
        long id = entry.get("id").asLong();
        InviteCodeRow row = inviteCodeRepository.findById(id).orElseThrow();
        assertThat(row.inviteCode().code()).isEqualTo(plaintext);
    }

    @Test
    void deleteUnusedInviteCodeReturns204AndRemovesTheRow() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        String plaintext = issueInviteCode(admin, 24);
        long id = idOfCode(plaintext);

        mockMvc.perform(withAuth(delete("/api/admin/invite-codes/" + id), admin))
                .andExpect(status().isNoContent())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString()).isEmpty());

        // row really gone (and the list no longer contains it)
        assertThat(inviteCodeRepository.findById(id)).isEmpty();
        MvcResult list = mockMvc.perform(withSession(get("/api/admin/invite-codes"), admin))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(body(list)).doesNotContain(plaintext);
        for (JsonNode node : objectMapper.readTree(body(list))) {
            assertThat(node.get("id").asLong()).isNotEqualTo(id);
        }

        // deleting the same id again -> 404 INVITE_CODE_NOT_FOUND
        mockMvc.perform(withAuth(delete("/api/admin/invite-codes/" + id), admin))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INVITE_CODE_NOT_FOUND"))
                .andExpect(result -> assertThat(body(result)).doesNotContain(plaintext));
    }

    @Test
    void deleteUsedInviteCodeReturns409AndKeepsTheRow() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        String plaintext = issueInviteCode(admin, 48);
        long id = idOfCode(plaintext);
        signup("inviteconsumer", "password-1", plaintext, 201);
        assertThat(inviteCodeRepository.findById(id).orElseThrow().inviteCode().usedBy()).isNotNull();

        MvcResult conflict = mockMvc.perform(withAuth(delete("/api/admin/invite-codes/" + id), admin))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVITE_CODE_ALREADY_USED"))
                .andReturn();
        // the plaintext code must not leak through the error body either
        assertThat(body(conflict)).doesNotContain(plaintext);
        // used codes are never deleted
        assertThat(inviteCodeRepository.findById(id)).isPresent();
    }

    @Test
    void deleteMissingInviteCodeReturns404() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        mockMvc.perform(withAuth(delete("/api/admin/invite-codes/987654321"), admin))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INVITE_CODE_NOT_FOUND"));
    }

    @Test
    void deleteAndListAreForbiddenForPlainUserAndForMissingCsrf() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        String plaintext = issueInviteCode(admin, 24);
        long id = idOfCode(plaintext);
        signup("plainuser-invite", "password-1", plaintext, 201);
        LoginSession user = login("plainuser-invite", "password-1");

        // plain USER -> 403 on both endpoints (ROLE_ADMIN required)
        mockMvc.perform(withSession(get("/api/admin/invite-codes"), user))
                .andExpect(status().isForbidden());
        mockMvc.perform(withAuth(delete("/api/admin/invite-codes/" + id), user))
                .andExpect(status().isForbidden());

        // admin session but NO CSRF token -> 403 CSRF_REJECTED, row untouched
        mockMvc.perform(delete("/api/admin/invite-codes/" + id)
                        .session(admin.session())
                        .cookie(admin.csrf().cookie()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
        assertThat(inviteCodeRepository.findById(id)).isPresent();

        // unauthenticated read -> 401 (a bare DELETE without a CSRF token is
        // rejected 403 by the CsrfFilter before the auth check, so use a GET)
        mockMvc.perform(get("/api/admin/invite-codes"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void expiredButUnusedInviteCodeIsStillDeletable() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        // insert an already-expired but unused code directly (created_at is DB-defaulted)
        long adminId = userRepository.findByUsername(ADMIN_USER).orElseThrow().userId();
        inviteCodeRepository.insert(new InviteCode("expired-unused-code-abc", adminId, null,
                Instant.now().minus(1, ChronoUnit.HOURS), null));
        long id = idOfCode("expired-unused-code-abc");

        mockMvc.perform(withAuth(delete("/api/admin/invite-codes/" + id), admin))
                .andExpect(status().isNoContent());
        assertThat(inviteCodeRepository.findById(id)).isEmpty();
    }

    // ---------- helpers ----------

    private String issueInviteCode(LoginSession admin, int expiresInHours) throws Exception {
        MvcResult result = mockMvc.perform(withAuth(post("/api/admin/invite-codes"), admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("expiresInHours", expiresInHours))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").isString())
                .andReturn();
        return objectMapper.readTree(body(result)).get("code").asText();
    }

    private long idOfCode(String plaintextCode) {
        return inviteCodeRepository.findAllWithIdOrderByCreatedAtDesc().stream()
                .filter(row -> row.inviteCode().code().equals(plaintextCode))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("issued code not in DB: " + plaintextCode))
                .id();
    }

    private void signup(String username, String password, String inviteCode, int expectedStatus) throws Exception {
        Csrf csrf = fetchCsrf();
        mockMvc.perform(post("/api/auth/signup")
                        .cookie(csrf.cookie())
                        .header("X-XSRF-TOKEN", csrf.rawToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "username", username,
                                "password", password,
                                "inviteCode", inviteCode))))
                .andExpect(status().is(expectedStatus));
    }
}
