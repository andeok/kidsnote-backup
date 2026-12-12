package com.kidsnote.backup.web;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;

import tools.jackson.databind.JsonNode;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for {@code POST /api/admin/batch/run} with the optional
 * {@code sinceDate} body: a valid {@code YYYY-MM-DD} date (KST start of day)
 * answers 202, a malformed date answers 400 {@code INVALID_SINCE_DATE} with a
 * static Korean message, and a missing/blank body keeps the legacy behavior
 * (202, incremental run). The batch itself runs async on a background thread
 * with zero ACTIVE sources in the test DB, so no external network is touched.
 * In-memory DB, scheduling off, own bootstrap admin (isolated context).
 */
class AdminBatchSinceDateApiTest extends WebIntegrationTestSupport {

    private static final String ADMIN_USER = "batchadmin";
    private static final String ADMIN_PASS = "batch-admin-pass-123";

    @DynamicPropertySource
    static void bootstrapAdminProperties(DynamicPropertyRegistry registry) {
        registry.add("app.bootstrap-admin.username", () -> ADMIN_USER);
        registry.add("app.bootstrap-admin.password", () -> ADMIN_PASS);
    }

    /** Waits until no batch is running (the async trigger answers 409 while one is). */
    private void awaitBatchIdle(LoginSession admin) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            MvcResult result = mockMvc.perform(withSession(get("/api/admin/batch/status"), admin))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode node = objectMapper.readTree(body(result));
            if (!node.get("running").asBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new IllegalStateException("batch did not become idle in time");
    }

    @Test
    void postWithoutBodyReturns202LegacyIncremental() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        awaitBatchIdle(admin);
        mockMvc.perform(withAuth(post("/api/admin/batch/run"), admin))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("STARTED"));
        awaitBatchIdle(admin);
    }

    @Test
    void postWithValidSinceDateReturns202() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        awaitBatchIdle(admin);
        mockMvc.perform(withAuth(post("/api/admin/batch/run"), admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("sinceDate", "2026-04-01"))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("STARTED"));
        awaitBatchIdle(admin);
    }

    @Test
    void postWithBlankSinceDateReturns202LegacyIncremental() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        awaitBatchIdle(admin);
        for (String blank : new String[] {"", "   "}) {
            mockMvc.perform(withAuth(post("/api/admin/batch/run"), admin)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("sinceDate", blank))))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.status").value("STARTED"));
            awaitBatchIdle(admin);
        }
        // an empty JSON object behaves like a missing body
        mockMvc.perform(withAuth(post("/api/admin/batch/run"), admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("STARTED"));
        awaitBatchIdle(admin);
    }

    @Test
    void postWithMalformedSinceDateReturns400InvalidSinceDate() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        awaitBatchIdle(admin);
        for (String bad : new String[] {"2026/04/01", "2026-4-1", "not-a-date", "2026-13-01"}) {
            mockMvc.perform(withAuth(post("/api/admin/batch/run"), admin)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("sinceDate", bad))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_SINCE_DATE"))
                    .andExpect(jsonPath("$.message").value("수집 시작일은 YYYY-MM-DD 형식이어야 합니다"))
                    .andExpect(result -> org.assertj.core.api.Assertions.assertThat(body(result)).doesNotContain(bad));
        }
    }

    @Test
    void postWithoutCsrfIsRejected() throws Exception {
        LoginSession admin = login(ADMIN_USER, ADMIN_PASS);
        mockMvc.perform(post("/api/admin/batch/run")
                        .session(admin.session())
                        .cookie(admin.csrf().cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("sinceDate", "2026-04-01"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
    }
}
