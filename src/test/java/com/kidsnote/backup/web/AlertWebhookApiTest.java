package com.kidsnote.backup.web;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;

import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Web integration tests for {@code /api/me/alert-webhook/**}: 401 without a
 * session, 403 without CSRF on mutations, and the full
 * save → status (no plaintext) → test dispatch → clear flow against a LOCAL
 * {@link HttpServer} stub (allow-local-urls enabled for this context only, so
 * zero external network is touched). The DB must hold only AES-256-GCM
 * ciphertext and responses/exceptions must never echo the token-bearing URL.
 */
class AlertWebhookApiTest extends WebIntegrationTestSupport {

    private static final String TOKEN = "111222333/API-SECRET-TOKEN-zzz";

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private CryptoService cryptoService;

    /** Local webhook stub only: allow http://127.0.0.1 in THIS test context. */
    @DynamicPropertySource
    static void allowLocalStub(DynamicPropertyRegistry registry) {
        registry.add("app.backup.allow-local-urls", () -> "true");
    }

    private HttpServer server;
    private String hookUrl;
    private final AtomicInteger hits = new AtomicInteger();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private volatile int stubStatus = 200;

    @BeforeEach
    void setUpUsersAndStub() throws IOException {
        jdbcTemplate.update("DELETE FROM delivery_jobs");
        jdbcTemplate.update("DELETE FROM subscriptions");
        jdbcTemplate.update("DELETE FROM collected_photos");
        jdbcTemplate.update("DELETE FROM delivery_targets");
        jdbcTemplate.update("DELETE FROM kidsnote_sources");
        jdbcTemplate.update("DELETE FROM invite_codes");
        jdbcTemplate.update("DELETE FROM users");
        userRepository.insert(new User(0, "hook-a", passwordEncoder.encode("pass-a-123"), UserRole.USER, null, null));
        userRepository.insert(new User(0, "hook-b", passwordEncoder.encode("pass-b-123"), UserRole.USER, null, null));

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, stubStatus);
        });
        server.start();
        hookUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/webhooks/" + TOKEN;
    }

    @AfterEach
    void stopStub() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, int status) throws IOException {
        byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, payload.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(payload);
        }
    }

    // ---------- auth / CSRF ----------

    @Test
    void unauthenticatedRequestsGet401() throws Exception {
        // GET without a session -> 401
        mockMvc.perform(get("/api/me/alert-webhook")).andExpect(status().isUnauthorized());
        // mutations without a CSRF token are rejected by the CSRF filter first (403)
        mockMvc.perform(put("/api/me/alert-webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(jsonMap("webhookUrl", hookUrl))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
        // ... but with a VALID CSRF token and still no session -> 401
        Csrf csrf = fetchCsrf();
        mockMvc.perform(put("/api/me/alert-webhook")
                        .cookie(csrf.cookie())
                        .header("X-XSRF-TOKEN", csrf.rawToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(jsonMap("webhookUrl", hookUrl))))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/me/alert-webhook/test")
                        .cookie(csrf.cookie())
                        .header("X-XSRF-TOKEN", csrf.rawToken()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void mutationWithoutCsrfTokenGets403() throws Exception {
        LoginSession a = login("hook-a", "pass-a-123");
        mockMvc.perform(put("/api/me/alert-webhook")
                        .session(a.session())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(jsonMap("webhookUrl", hookUrl))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
    }

    // ---------- full flow ----------

    @Test
    void saveStatusTestDispatchAndClearFlowNeverExposesTheUrl() throws Exception {
        LoginSession a = login("hook-a", "pass-a-123");

        // initially not configured
        mockMvc.perform(withSession(get("/api/me/alert-webhook"), a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(false))
                .andExpect(jsonPath("$.provider").doesNotExist());

        // save the local stub webhook
        MvcResult saved = mockMvc.perform(withAuth(put("/api/me/alert-webhook"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(jsonMap("webhookUrl", hookUrl))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.provider").value("GENERIC"))
                .andReturn();
        assertThat(body(saved)).doesNotContain(hookUrl).doesNotContain(TOKEN);

        // DB holds only AES-256-GCM ciphertext that round-trips to the plaintext
        String stored = userRepository.findByUsername("hook-a").orElseThrow().alertWebhookUrl();
        assertThat(stored).isNotNull().startsWith("v1:").doesNotContain(TOKEN);
        assertThat(CryptoContexts.decrypt(cryptoService, stored)).isEqualTo(hookUrl);

        // status endpoint exposes only configured + provider
        MvcResult statusResult = mockMvc.perform(withSession(get("/api/me/alert-webhook"), a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.provider").value("GENERIC"))
                .andReturn();
        assertThat(body(statusResult)).doesNotContain(TOKEN);

        // test dispatch reaches the stub exactly once with a JSON body
        MvcResult testResult = mockMvc.perform(withAuth(post("/api/me/alert-webhook/test"), a))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SENT"))
                .andExpect(jsonPath("$.provider").value("GENERIC"))
                .andReturn();
        assertThat(body(testResult)).doesNotContain(TOKEN);
        assertThat(hits.get()).isEqualTo(1);
        assertThat(bodies.get(0)).contains("테스트 알림").doesNotContain(TOKEN);

        // clear with an empty value
        mockMvc.perform(withAuth(put("/api/me/alert-webhook"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(jsonMap("webhookUrl", ""))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(false))
                .andExpect(jsonPath("$.provider").doesNotExist());
        assertThat(userRepository.findByUsername("hook-a").orElseThrow().alertWebhookUrl()).isNull();

        // after clearing, the test endpoint reports NOT_CONFIGURED
        mockMvc.perform(withAuth(post("/api/me/alert-webhook/test"), a))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ALERT_WEBHOOK_NOT_CONFIGURED"));
    }

    @Test
    void invalidUrlsAreRejected400WithoutEchoingTheInput() throws Exception {
        LoginSession a = login("hook-a", "pass-a-123");

        for (String evil : List.of("not a url ::", "ftp://example.com/hook", "://missing-scheme")) {
            MvcResult result = mockMvc.perform(withAuth(put("/api/me/alert-webhook"), a)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(jsonMap("webhookUrl", evil))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_WEBHOOK_URL"))
                    .andReturn();
            assertThat(body(result)).doesNotContain(evil);
        }
        // nothing stored
        assertThat(userRepository.findByUsername("hook-a").orElseThrow().alertWebhookUrl()).isNull();
        assertThat(hits.get()).isZero();
    }

    @Test
    void failedDispatchMapsTo502WithoutLeakingTheUrl() throws Exception {
        LoginSession a = login("hook-a", "pass-a-123");
        mockMvc.perform(withAuth(put("/api/me/alert-webhook"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(jsonMap("webhookUrl", hookUrl))))
                .andExpect(status().isOk());

        stubStatus = 500;
        MvcResult result = mockMvc.perform(withAuth(post("/api/me/alert-webhook/test"), a))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("ALERT_WEBHOOK_FAILED"))
                .andReturn();
        assertThat(body(result)).doesNotContain(TOKEN).doesNotContain(hookUrl);
    }

    @Test
    void statusIsScopedToTheAuthenticatedUser() throws Exception {
        LoginSession a = login("hook-a", "pass-a-123");
        LoginSession b = login("hook-b", "pass-b-123");

        mockMvc.perform(withAuth(put("/api/me/alert-webhook"), a)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(jsonMap("webhookUrl", hookUrl))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(true));

        // user B sees only their own (empty) status
        mockMvc.perform(withSession(get("/api/me/alert-webhook"), b))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(false))
                .andExpect(jsonPath("$.provider").doesNotExist());
    }
}
