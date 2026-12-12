package com.kidsnote.backup.web;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.kidsnote.backup.domain.InviteCode;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.InviteCodeRepository;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.service.BackupBatchService;
import com.kidsnote.backup.service.BatchRunSummary;
import com.kidsnote.backup.service.CleanupSummary;
import com.kidsnote.backup.service.CollectionSummary;
import com.kidsnote.backup.service.DeliverySummary;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 4 auth & security integration tests (P0/P1): public actuator health
 * probe, JSON 401/403 (never a 302), the full CSRF rejection matrix, session-id
 * and CSRF rotation on login, invite-code signup flows (atomic, no
 * enumeration), role-based admin access, the async batch trigger (202/409) +
 * status endpoint, logout, and log/response secret-leak checks. In-memory DB,
 * scheduling off, no external network.
 */
class AuthAndSecurityIntegrationTest extends WebIntegrationTestSupport {

    private static final String ADMIN_USER = "bootadmin";
    private static final String ADMIN_PASS = "boot-admin-pass-123";

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private InviteCodeRepository inviteCodeRepository;

    /** Mocked so the batch trigger tests are deterministic (202 vs 409). */
    @MockitoBean
    private BackupBatchService backupBatchService;

    @DynamicPropertySource
    static void bootstrapAdminProperties(DynamicPropertyRegistry registry) {
        registry.add("app.bootstrap-admin.username", () -> ADMIN_USER);
        registry.add("app.bootstrap-admin.password", () -> ADMIN_PASS);
    }

    @Test
    void healthEndpointIsPublicWithBareUpBodyWhileOtherActuatorEndpointsAreBlocked() throws Exception {
        MvcResult health = mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andReturn();
        // P1-3: show-details=never — no components/details keys in the body.
        String healthBody = body(health);
        assertThat(healthBody).contains("\"status\":\"UP\"").doesNotContain("components").doesNotContain("details");

        mockMvc.perform(get("/actuator/env"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mockMvc.perform(get("/actuator/metrics"))
                .andExpect(status().is4xxClientError());

        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        mockMvc.perform(withSession(get("/actuator/env"), admin))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void unauthenticatedApiRequestReturnsJson401NotRedirect() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/sources"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andReturn();
        assertThat(result.getResponse().getHeader("Location")).isNull();
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void everyStateChangingEndpointRejectsMissingAndForgedCsrfTokens() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        List<MockHttpServletRequestBuilder> mutations = List.of(
                post("/api/auth/login"),
                post("/api/auth/signup"),
                post("/api/sources"),
                post("/api/auth/logout"),
                put("/api/targets/1"),
                patch("/api/sources/1/status"),
                delete("/api/sources/1"),
                delete("/api/targets/1"),
                put("/api/subscriptions"));
        for (MockHttpServletRequestBuilder mutation : mutations) {
            // no CSRF token at all -> 403 CSRF_REJECTED (even with a valid session)
            mockMvc.perform(mutation.session(admin.session())
                            .contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
            // forged token (header does not match the cookie/session token) -> 403
            mockMvc.perform(mutation.session(admin.session())
                            .cookie(admin.csrf().cookie())
                            .header("X-XSRF-TOKEN", "forged-token-value")
                            .contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
        }
    }

    @Test
    void csrfEndpointIssuesCookieOnInitialGetAndReturnsOnlyMaskedToken() throws Exception {
        Csrf csrf = fetchCsrf();
        // cookie carries the raw token; the JSON body only the masked variant
        assertThat(csrf.maskedToken()).isNotEqualTo(csrf.rawToken());
        assertThat(csrf.cookie().isHttpOnly()).isFalse();
        // a plain GET (e.g. actuator health) must also issue the XSRF-TOKEN cookie
        MvcResult plainGet = mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(plainGet.getResponse().getCookie("XSRF-TOKEN")).isNotNull();
    }

    @Test
    void loginRotatesSessionIdAndCsrfTokenAndOldPairIsRejected() throws Exception {
        Csrf preLogin = fetchCsrf();
        MockHttpSession preSession = new MockHttpSession();
        String oldSessionId = preSession.getId();

        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .session(preSession)
                        .cookie(preLogin.cookie())
                        .header("X-XSRF-TOKEN", preLogin.rawToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("username", ADMIN_USER, "password", ADMIN_PASS))))
                .andExpect(status().isOk())
                .andReturn();

        // session id rotated (changeSessionId)
        MockHttpSession session = (MockHttpSession) result.getRequest().getSession(false);
        assertThat(session).isNotNull();
        assertThat(session.getId()).isNotEqualTo(oldSessionId);

        // CSRF token rotated: login response issues a NEW XSRF-TOKEN cookie
        Cookie rotated = result.getResponse().getCookie("XSRF-TOKEN");
        assertThat(rotated).isNotNull();
        assertThat(rotated.getValue()).isNotEqualTo(preLogin.rawToken());

        // the PRE-login cookie+header pair must now be rejected with 403
        mockMvc.perform(post("/api/auth/logout")
                        .session(session)
                        .cookie(preLogin.cookie())
                        .header("X-XSRF-TOKEN", preLogin.rawToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));

        // the rotated pair works
        mockMvc.perform(post("/api/auth/logout")
                        .session(session)
                        .cookie(rotated)
                        .header("X-XSRF-TOKEN", rotated.getValue()))
                .andExpect(status().isNoContent());
    }

    @Test
    void malformedBodyAndValidationErrorsNeverLeakSecretsInResponseOrLogs() throws Exception {
        Logger handlerLogger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        Level originalLevel = handlerLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        handlerLogger.addAppender(appender);
        handlerLogger.setLevel(Level.DEBUG); // capture even the debug-level safe log lines
        try {
            LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
            String secretMarker = "super-secret-marker-123";
            String validationMarker = "tiny-marker-456";

            // malformed JSON containing a secret fragment
            String broken = "{\"label\":\"x\",\"kidsnotePassword\":\"" + secretMarker + "\"";
            MvcResult malformed = mockMvc.perform(withAuth(post("/api/sources"), admin)
                            .contentType(MediaType.APPLICATION_JSON).content(broken))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("MALFORMED_BODY"))
                    .andReturn();
            assertThat(body(malformed)).doesNotContain(secretMarker);

            // bean-validation failure carrying a secret value
            MvcResult invalid = mockMvc.perform(withAuth(post("/api/auth/signup"), admin)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("username", "ab", "password", validationMarker, "inviteCode", "x"))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andReturn();
            String invalidBody = body(invalid);
            // only the failing FIELD NAMES are reported; the rejected secret value never appears
            assertThat(invalidBody).doesNotContain(validationMarker).contains("username");

            // the application log must not contain the secrets either
            List<String> logged = new ArrayList<>();
            for (ILoggingEvent event : appender.list) {
                logged.add(event.getFormattedMessage());
            }
            assertThat(logged).isNotEmpty();
            for (String line : logged) {
                assertThat(line).doesNotContain(secretMarker, validationMarker);
            }
        } finally {
            handlerLogger.detachAppender(appender);
            handlerLogger.setLevel(originalLevel);
        }
    }

    @Test
    void adminBootstrapInviteSignupAndConflictFlows() throws Exception {
        User admin = userRepository.findByUsername(ADMIN_USER).orElseThrow();
        assertThat(admin.role()).isEqualTo(UserRole.ADMIN);

        LoginSession adminSession = login(ADMIN_USER, ADMIN_PASS);
        mockMvc.perform(withSession(get("/api/auth/me"), adminSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(ADMIN_USER))
                .andExpect(jsonPath("$.role").value("ADMIN"))
                .andExpect(jsonPath("$.hasAlertWebhook").value(false));

        String code = issueInviteCode(adminSession, 72);
        assertThat(code).isNotBlank();

        // the list endpoint masks the stored code
        MvcResult list = mockMvc.perform(withSession(get("/api/admin/invite-codes"), adminSession))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(body(list)).doesNotContain(code);

        // valid code -> 201
        signup("user1", "password-1", code, 201);
        assertThat(userRepository.findByUsername("user1")).isPresent();

        // same code reused -> 400, no half-created user (atomic rollback)
        signup("user2", "password-2", code, 400);
        assertThat(userRepository.findByUsername("user2")).isEmpty();

        // expired code -> 400
        inviteCodeRepository.insert(new InviteCode("expired-code-xyz", admin.userId(), null,
                Instant.now().minus(1, ChronoUnit.HOURS), null));
        signup("user3", "password-3", "expired-code-xyz", 400);
        assertThat(userRepository.findByUsername("user3")).isEmpty();

        // invalid code + EXISTING username -> still 400 (no username enumeration via codes)
        signup("user1", "password-9", "bogus-code-zzz", 400);

        // duplicate username with a FRESH valid code -> 409 AND the fresh code stays unconsumed
        String freshCode = issueInviteCode(adminSession, 24);
        signup("user1", "password-9", freshCode, 409);
        assertThat(inviteCodeRepository.findByCode(freshCode).orElseThrow().usedBy())
                .as("invite code must stay unconsumed when signup rolls back").isNull();

        LoginSession userSession = login("user1", "password-1");
        mockMvc.perform(withSession(get("/api/auth/me"), userSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("USER"));
    }

    @Test
    void inviteCodeExpiryBoundariesAreValidatedAndDefaultIs72Hours() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        for (int bad : new int[] {0, -1, 721}) {
            mockMvc.perform(withAuth(post("/api/admin/invite-codes"), admin)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("expiresInHours", bad))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        // omitted body -> default 72h
        MvcResult result = mockMvc.perform(withAuth(post("/api/admin/invite-codes"), admin))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").isString())
                .andReturn();
        Instant expiresAt = Instant.parse(objectMapper.readTree(body(result)).get("expiresAt").asText());
        Instant now = Instant.now();
        assertThat(expiresAt).isAfter(now.plus(71, ChronoUnit.HOURS)).isBefore(now.plus(73, ChronoUnit.HOURS));
    }

    @Test
    void meReportsOnlyHasAlertWebhookAndNeverTheUrl() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        String code = issueInviteCode(admin, 24);
        signup("webhookuser", "password-1", code, 201);
        User webhookUser = userRepository.findByUsername("webhookuser").orElseThrow();
        userRepository.updateAlertWebhookUrl(webhookUser.userId(), "https://hooks.example.test/secret-hook-token-abc123");

        LoginSession user = login("webhookuser", "password-1");
        MvcResult me = mockMvc.perform(withSession(get("/api/auth/me"), user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasAlertWebhook").value(true))
                .andReturn();
        assertThat(body(me))
                .doesNotContain("secret-hook-token-abc123")
                .doesNotContain("hooks.example.test")
                .doesNotContain("alert_webhook_url");
    }

    @Test
    void wrongPasswordGivesStatic401() throws Exception {
        Csrf csrf = fetchCsrf();
        mockMvc.perform(post("/api/auth/login")
                        .cookie(csrf.cookie())
                        .header("X-XSRF-TOKEN", csrf.rawToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("username", ADMIN_USER, "password", "wrong-password"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_FAILED"))
                .andExpect(jsonPath("$.message").value("Invalid username or password"));
    }

    @Test
    void adminBatchTriggerIsAsync202With409OnConflictAndStatusEndpoint() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        LoginSession user = loginAsPlainUser();

        // USER -> 403 on both batch endpoints
        mockMvc.perform(withAuth(post("/api/admin/batch/run"), user))
                .andExpect(status().isForbidden());
        mockMvc.perform(withSession(get("/api/admin/batch/status"), user))
                .andExpect(status().isForbidden());

        // first trigger -> 202 Accepted (async, request thread returns immediately)
        // (body-less POST -> the controller calls triggerManualRunAsync(null))
        when(backupBatchService.triggerManualRunAsync(org.mockito.ArgumentMatchers.isNull())).thenReturn(true);
        mockMvc.perform(withAuth(post("/api/admin/batch/run"), admin))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("STARTED"));

        // already running -> 409
        when(backupBatchService.triggerManualRunAsync(org.mockito.ArgumentMatchers.isNull())).thenReturn(false);
        mockMvc.perform(withAuth(post("/api/admin/batch/run"), admin))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BATCH_ALREADY_RUNNING"));

        // status: running, no summary yet
        when(backupBatchService.status()).thenReturn(new BackupBatchService.BatchStatus(true, null));
        mockMvc.perform(withSession(get("/api/admin/batch/status"), admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.running").value(true))
                .andExpect(jsonPath("$.lastSummary").value(nullValue()));

        // status: idle with the last summary
        BatchRunSummary summary = new BatchRunSummary(true,
                Instant.parse("2026-06-01T00:00:00Z"), Instant.parse("2026-06-01T00:01:00Z"),
                new CollectionSummary(1, 2, 0), new DeliverySummary(3, 2, 1, 0), new CleanupSummary(0, 0));
        when(backupBatchService.status()).thenReturn(new BackupBatchService.BatchStatus(false, summary));
        mockMvc.perform(withSession(get("/api/admin/batch/status"), admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.running").value(false))
                .andExpect(jsonPath("$.lastSummary.executed").value(true))
                .andExpect(jsonPath("$.lastSummary.collection.photosCollected").value(2))
                .andExpect(jsonPath("$.lastSummary.delivery.succeeded").value(2));
    }

    @Test
    void logoutInvalidatesSessionAndOldSessionGets401() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        mockMvc.perform(withSession(get("/api/auth/me"), admin))
                .andExpect(status().isOk());

        MvcResult logout = mockMvc.perform(withAuth(post("/api/auth/logout"), admin))
                .andExpect(status().isNoContent())
                .andReturn();

        assertThat(admin.session().isInvalid()).isTrue();
        assertThat(logout.getResponse().getCookie("JSESSIONID")).isNotNull();
        assertThat(logout.getResponse().getCookie("JSESSIONID").getMaxAge()).isZero();

        MvcResult after = mockMvc.perform(withSession(get("/api/auth/me"), admin))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andReturn();
        assertThat(after.getResponse().getHeader("Location")).isNull();
    }

    // ---------- helpers ----------

    private LoginSession loginAsPlainUser() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        String code = issueInviteCode(admin, 48);
        signup("plainuser", "password-1", code, 201);
        return login("plainuser", "password-1");
    }

    private String issueInviteCode(LoginSession admin, int expiresInHours) throws Exception {
        MvcResult result = mockMvc.perform(withAuth(post("/api/admin/invite-codes"), admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("expiresInHours", expiresInHours))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").isString())
                .andReturn();
        return objectMapper.readTree(body(result)).get("code").asText();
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
