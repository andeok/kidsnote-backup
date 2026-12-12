package com.kidsnote.backup.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.Cookie;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.http.MediaType;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Shared fixture for the Phase 4 web/security integration tests:
 * full application context ({@code @SpringBootTest}) + MockMvc WITH the
 * Spring Security filter chain (auto-applied by spring-boot-security-test),
 * an in-memory SQLite database (single shared connection), the batch
 * scheduling disabled, a test-only crypto master key and temp staging/outbox
 * directories. No external network is touched by any test.
 *
 * <p>CSRF flow (official SPA pattern): the {@code XSRF-TOKEN} cookie carries
 * the RAW token; the SPA echoes it in the {@code X-XSRF-TOKEN} header. The
 * {@code GET /api/auth/csrf} JSON body carries the XOR-masked token (never the
 * raw one). After login the token is rotated, so {@link #login} returns the
 * POST-rotation cookie.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
public abstract class WebIntegrationTestSupport {

    /** Test-only 32-byte key (Base64 of "0123456789abcdef0123456789abcdef"). Not a production key. */
    static final String TEST_MASTER_KEY = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    private static final Path TEMP_DIR = createTempDir();

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void webTestProperties(DynamicPropertyRegistry registry) {
        registry.add("app.sqlite.path", () -> ":memory:");
        registry.add("app.crypto.master-key", () -> TEST_MASTER_KEY);
        registry.add("app.backup.scheduling-enabled", () -> "false");
        registry.add("app.backup.staging-dir", () -> TEMP_DIR.resolve("staging").toString());
        registry.add("app.backup.outbox-base-dir", () -> TEMP_DIR.resolve("outbox").toString());
    }

    private static Path createTempDir() {
        try {
            Path dir = Files.createTempDirectory("kidsnote-web-test");
            Files.createDirectories(dir.resolve("staging"));
            Files.createDirectories(dir.resolve("outbox"));
            return dir;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create temp dir for web tests", e);
        }
    }

    // ---------- CSRF / session helpers (SPA flow: XSRF-TOKEN cookie + X-XSRF-TOKEN header) ----------

    /**
     * @param cookie     the {@code XSRF-TOKEN} response cookie (raw token inside)
     * @param rawToken   the raw token value to echo in {@code X-XSRF-TOKEN}
     * @param maskedToken the XOR-masked token from the {@code /api/auth/csrf} JSON body
     */
    protected record Csrf(Cookie cookie, String rawToken, String maskedToken) {
    }

    protected record LoginSession(MockHttpSession session, Csrf csrf) {
    }

    /** GET /api/auth/csrf: forces the XSRF-TOKEN cookie issue; JSON body carries the masked token. */
    protected Csrf fetchCsrf() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/auth/csrf"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookie = result.getResponse().getCookie("XSRF-TOKEN");
        assertThat(cookie).as("XSRF-TOKEN cookie must be issued on the initial GET").isNotNull();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        String masked = body.get("token").asText();
        assertThat(masked).isNotBlank();
        // The JSON body must NOT carry the raw (cookie) token — only the masked variant.
        assertThat(masked).isNotEqualTo(cookie.getValue());
        return new Csrf(cookie, cookie.getValue(), masked);
    }

    /** POST /api/auth/login with a valid CSRF token; returns the session + the POST-login (rotated) CSRF cookie. */
    protected LoginSession login(String username, String password) throws Exception {
        Csrf preLogin = fetchCsrf();
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .cookie(preLogin.cookie())
                        .header("X-XSRF-TOKEN", preLogin.rawToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("username", username, "password", password))))
                .andExpect(status().isOk())
                .andReturn();
        MockHttpSession session = (MockHttpSession) result.getRequest().getSession(false);
        if (session == null) {
            throw new IllegalStateException("Login did not create a session");
        }
        // Login rotates the CSRF token (M-2): prefer the cookie issued by the login response.
        Cookie rotated = result.getResponse().getCookie("XSRF-TOKEN");
        Csrf effective = rotated != null && !rotated.getValue().isBlank()
                ? new Csrf(rotated, rotated.getValue(), preLogin.maskedToken())
                : preLogin;
        return new LoginSession(session, effective);
    }

    /** Adds session + CSRF cookie/header to a state-changing request. */
    protected MockHttpServletRequestBuilder withAuth(MockHttpServletRequestBuilder builder, LoginSession login) {
        return builder
                .session(login.session())
                .cookie(login.csrf().cookie())
                .header("X-XSRF-TOKEN", login.csrf().rawToken());
    }

    /** Adds session only to a read request. */
    protected MockHttpServletRequestBuilder withSession(MockHttpServletRequestBuilder builder, LoginSession login) {
        return builder.session(login.session());
    }

    protected String json(Map<String, Object> map) throws Exception {
        return objectMapper.writeValueAsString(map);
    }

    protected Map<String, Object> jsonMap(String key, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(key, value);
        return map;
    }

    protected String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }
}
