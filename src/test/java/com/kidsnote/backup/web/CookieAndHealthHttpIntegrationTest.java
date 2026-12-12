package com.kidsnote.backup.web;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P0-3 / P1-3 over REAL HTTP (RANDOM_PORT, embedded Tomcat): verifies the actual
 * Set-Cookie attributes of {@code XSRF-TOKEN} (HttpOnly=false, SameSite=Lax,
 * Secure only behind {@code X-Forwarded-Proto: https}) and {@code JSESSIONID}
 * (HttpOnly=true, SameSite=Lax, Secure when https), that plain GETs also issue
 * the XSRF-TOKEN cookie, that the health body is bare {@code {"status":"UP"}},
 * and that login rotates the CSRF token so the pre-login pair is rejected.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CookieAndHealthHttpIntegrationTest {

    private static final String TEST_MASTER_KEY = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    private static final Path TEMP_DIR = createTempDir();

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper objectMapper;

    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("app.sqlite.path", () -> ":memory:");
        registry.add("app.crypto.master-key", () -> TEST_MASTER_KEY);
        registry.add("app.backup.scheduling-enabled", () -> "false");
        registry.add("app.backup.staging-dir", () -> TEMP_DIR.resolve("staging").toString());
        registry.add("app.backup.outbox-base-dir", () -> TEMP_DIR.resolve("outbox").toString());
        registry.add("app.bootstrap-admin.username", () -> "bootadmin");
        registry.add("app.bootstrap-admin.password", () -> "boot-admin-pass-123");
    }

    private static Path createTempDir() {
        try {
            Path dir = Files.createTempDirectory("kidsnote-http-test");
            Files.createDirectories(dir.resolve("staging"));
            Files.createDirectories(dir.resolve("outbox"));
            return dir;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void healthReturnsBareUpJson() throws Exception {
        HttpResponse<String> response = get("/actuator/health", List.of(), false);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"")
                .doesNotContain("components").doesNotContain("details");
    }

    @Test
    void xsrfCookieAttributesAndPlainGetIssuesCookie() throws Exception {
        // plain HTTP: SameSite=Lax, NOT HttpOnly, NOT Secure
        HttpResponse<String> csrf = get("/api/auth/csrf", List.of(), false);
        assertThat(csrf.statusCode()).isEqualTo(200);
        String setCookie = setCookie(csrf, "XSRF-TOKEN");
        assertThat(setCookie).isNotNull();
        assertThat(setCookie).containsIgnoringCase("SameSite=Lax");
        assertThat(setCookie).doesNotContain("HttpOnly");
        assertThat(setCookie).doesNotContain("Secure");

        // JSON body carries the masked token, never the raw cookie value
        String rawToken = cookieValue(setCookie);
        JsonNode body = objectMapper.readTree(csrf.body());
        assertThat(body.get("token").asText()).isNotEqualTo(rawToken);
        assertThat(body.get("headerName").asText()).isEqualTo("X-XSRF-TOKEN");

        // behind X-Forwarded-Proto: https the cookie becomes Secure
        HttpResponse<String> secure = get("/api/auth/csrf", List.of(), true);
        assertThat(setCookie(secure, "XSRF-TOKEN")).contains("Secure");

        // a plain GET (health) also issues the XSRF-TOKEN cookie (CsrfCookieFilter)
        HttpResponse<String> plainGet = get("/actuator/health", List.of(), false);
        assertThat(setCookie(plainGet, "XSRF-TOKEN")).isNotNull();
    }

    @Test
    void loginIssuesSessionCookieAttributesAndRotatesCsrfSoOldPairIsRejected() throws Exception {
        // 1) fetch CSRF cookie
        HttpResponse<String> csrf = get("/api/auth/csrf", List.of(), false);
        String xsrfCookie = setCookie(csrf, "XSRF-TOKEN");
        String oldRaw = cookieValue(xsrfCookie);

        // 2) login (plain http): JSESSIONID must be HttpOnly + SameSite=Lax + Secure
        //    (server.servlet.session.cookie.secure=true — the app is only served via HTTPS)
        HttpResponse<String> login = post("/api/auth/login",
                "XSRF-TOKEN=" + oldRaw, oldRaw,
                "{\"username\":\"bootadmin\",\"password\":\"boot-admin-pass-123\"}", false);
        assertThat(login.statusCode()).isEqualTo(200);
        String sessionCookie = setCookie(login, "JSESSIONID");
        assertThat(sessionCookie).isNotNull();
        assertThat(sessionCookie).contains("HttpOnly").containsIgnoringCase("SameSite=Lax").contains("Secure");

        // CSRF token rotated at login
        String rotatedXsrf = setCookie(login, "XSRF-TOKEN");
        assertThat(rotatedXsrf).isNotNull();
        assertThat(cookieValue(rotatedXsrf)).isNotEqualTo(oldRaw);

        // 3) login behind X-Forwarded-Proto: https -> session cookie Secure too
        HttpResponse<String> csrf2 = get("/api/auth/csrf", List.of(), true);
        String xsrf2 = setCookie(csrf2, "XSRF-TOKEN");
        HttpResponse<String> login2 = post("/api/auth/login",
                "XSRF-TOKEN=" + cookieValue(xsrf2), cookieValue(xsrf2),
                "{\"username\":\"bootadmin\",\"password\":\"boot-admin-pass-123\"}", true);
        assertThat(login2.statusCode()).isEqualTo(200);
        assertThat(setCookie(login2, "JSESSIONID")).contains("Secure");
        assertThat(setCookie(login2, "XSRF-TOKEN")).contains("Secure");

        // 4) the PRE-login XSRF pair must be rejected after login (403 CSRF_REJECTED)
        HttpResponse<String> replay = post("/api/auth/logout",
                cookiePair(sessionCookie) + "; XSRF-TOKEN=" + oldRaw, oldRaw, "", false);
        assertThat(replay.statusCode()).isEqualTo(403);
        assertThat(replay.body()).contains("CSRF_REJECTED");

        // 5) the rotated pair works -> 204
        HttpResponse<String> logout = post("/api/auth/logout",
                cookiePair(sessionCookie) + "; XSRF-TOKEN=" + cookieValue(rotatedXsrf), cookieValue(rotatedXsrf), "", false);
        assertThat(logout.statusCode()).isEqualTo(204);
    }

    // ---------- raw HTTP helpers ----------

    private HttpResponse<String> get(String path, List<String> extraHeaders, boolean forwardedHttps)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).GET();
        for (String header : extraHeaders) {
            int idx = header.indexOf(':');
            builder.header(header.substring(0, idx), header.substring(idx + 1).trim());
        }
        if (forwardedHttps) {
            builder.header("X-Forwarded-Proto", "https");
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String cookieHeader, String xsrfHeader, String body,
            boolean forwardedHttps) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        if (!cookieHeader.isBlank()) {
            builder.header("Cookie", cookieHeader);
        }
        if (!xsrfHeader.isBlank()) {
            builder.header("X-XSRF-TOKEN", xsrfHeader);
        }
        if (forwardedHttps) {
            builder.header("X-Forwarded-Proto", "https");
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static String setCookie(HttpResponse<String> response, String name) {
        for (String header : response.headers().allValues("set-cookie")) {
            if (header.startsWith(name + "=")) {
                return header;
            }
        }
        return null;
    }

    private static String cookieValue(String setCookieHeader) {
        return cookiePair(setCookieHeader).substring(setCookieHeader.indexOf('=') + 1);
    }

    private static String cookiePair(String setCookieHeader) {
        return setCookieHeader.split(";", 2)[0];
    }
}
