package com.kidsnote.backup.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.config.HttpClientConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link HttpKidsnoteApiClient} against a LOCAL
 * {@link HttpServer} stub (zero external network calls):
 * Redirect.NEVER session-expiry detection, 401/403/HTML handling, JSON
 * parsing, cookie-free + stateless CDN downloads (C-1: no shared cookie jar),
 * SSRF guard + download size cap (H-6), and credential non-leakage.
 */
class HttpKidsnoteApiClientTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private ExecutorService executor;
    private String base;
    private HttpKidsnoteApiClient client;
    private BackupProperties properties;

    private final AtomicInteger apiHits = new AtomicInteger();
    private final AtomicInteger redirectTargetHits = new AtomicInteger();
    private final AtomicInteger cdnHits = new AtomicInteger();
    private final AtomicReference<String> lastCdnCookieHeader = new AtomicReference<>("<unset>");
    private final AtomicReference<String> lastReportsCookieHeader = new AtomicReference<>();
    private final AtomicReference<String> lastLoginBody = new AtomicReference<>();
    private final AtomicReference<String> lastLoginSetCookie = new AtomicReference<>();

    // stub controls (reset per test)
    private volatile int stubReportsStatus = 200;
    private volatile String stubReportsBody = "{\"reports\":[]}";
    private volatile boolean stubReportsRedirect = false;
    private volatile boolean stubReportsHtml = false;
    private volatile int stubCdnStatus = 200;
    private volatile int stubLoginStatus = 200;
    private volatile String stubLoginContentType = "application/json";
    private volatile String stubLoginBody = "{}";
    private volatile String stubLoginSetCookieHeader = null;

    private static final byte[] CDN_BYTES = "fake-jpeg-bytes-0123456789".getBytes(StandardCharsets.UTF_8);

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        base = "http://127.0.0.1:" + server.getAddress().getPort();

        server.createContext("/api/v2/reports", exchange -> {
            apiHits.incrementAndGet();
            lastReportsCookieHeader.set(exchange.getRequestHeaders().getFirst("Cookie"));
            if (stubReportsRedirect) {
                exchange.getResponseHeaders().set("Location", "/redirected");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            String contentType = stubReportsHtml ? "text/html; charset=UTF-8" : "application/json";
            respond(exchange, stubReportsStatus, contentType, stubReportsBody.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/redirected", exchange -> {
            redirectTargetHits.incrementAndGet();
            respond(exchange, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/cdn/", exchange -> {
            cdnHits.incrementAndGet();
            lastCdnCookieHeader.set(exchange.getRequestHeaders().getFirst("Cookie"));
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/redirect")) {
                exchange.getResponseHeaders().set("Location", "/cdn/img-1.jpg");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if (path.endsWith("/redirect-blocked")) {
                // a redirect hop to a non-http(s) scheme must be rejected by the hop guard
                exchange.getResponseHeaders().set("Location", "ftp://169.254.169.254/x");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            if (stubCdnStatus == 200) {
                respond(exchange, 200, "application/octet-stream", CDN_BYTES);
            } else {
                respond(exchange, stubCdnStatus, "text/plain", "err".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.createContext("/api/v2/login", exchange -> {
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastLoginBody.set(requestBody);
            if (stubLoginSetCookieHeader != null) {
                exchange.getResponseHeaders().set("Set-Cookie", stubLoginSetCookieHeader);
            }
            lastLoginSetCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            respond(exchange, stubLoginStatus, stubLoginContentType, stubLoginBody.getBytes(StandardCharsets.UTF_8));
        });
        server.start();

        properties = new BackupProperties();
        properties.setKidsnoteBaseUrl(base);
        properties.setAllowLocalUrls(true); // local HttpServer stub
        client = newClient(new HttpClientConfig().kidsnoteApiHttpClient(), new HttpClientConfig().cdnDownloadHttpClient());
    }

    private HttpKidsnoteApiClient newClient(HttpClient apiClient, HttpClient cdnClient) {
        return new HttpKidsnoteApiClient(apiClient, cdnClient, properties, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        executor.shutdownNow();
    }

    private static void respond(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    @Test
    void redirect302IsNotFollowedAndRaisesSessionExpiredImmediately() {
        stubReportsRedirect = true;
        SessionExpiredException e = assertThrows(SessionExpiredException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-SECRET-B"));
        assertEquals(1, apiHits.get(), "Redirect.NEVER must not follow the 302");
        assertEquals(0, redirectTargetHits.get(), "the redirect target must never be requested");
        assertFalse(e.getMessage().contains("sess-SECRET-A"));
        assertFalse(e.getMessage().contains("child-SECRET-B"));
    }

    @Test
    void unauthorizedAndForbiddenRaiseSessionExpired() {
        for (int status : new int[] {401, 403}) {
            apiHits.set(0);
            stubReportsStatus = status;
            assertThrows(SessionExpiredException.class,
                    () -> client.fetchReportImages("sess-SECRET-A", "child-SECRET-B"),
                    "status " + status + " must raise SessionExpiredException");
            assertEquals(1, apiHits.get());
        }
    }

    @Test
    void htmlResponseRaisesSessionExpired() {
        // reports endpoint with HTML content type
        stubReportsHtml = true;
        stubReportsBody = "<html></html>";
        assertThrows(SessionExpiredException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-SECRET-B"));

        // login endpoint with HTML content type
        stubLoginStatus = 200;
        stubLoginContentType = "text/html; charset=UTF-8";
        stubLoginBody = "<html>login page</html>";
        assertThrows(SessionExpiredException.class, () -> client.login("u", "p"));
    }

    @Test
    void parsesReportImagesFromJson() {
        stubReportsBody = """
                {"reports":[{"report_id":"r-1","created_at":"2026-05-20T15:30:00+09:00",
                  "images":[
                    {"image_id":"img-1","url":"http://127.0.0.1:1/cdn/a.jpg","original_file_name":"DSC_0001.jpg"},
                    {"image_id":"img-2","url":"http://127.0.0.1:1/cdn/b.jpg","original_file_name":"DSC_0002.jpg"}
                  ]},
                 {"report_id":"r-2","created_at":"2026-05-19T09:00:00+09:00","images":[]}]}
                """;
        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-SECRET-B");
        assertEquals(2, images.size());
        KidsnoteReportImage first = images.get(0);
        assertEquals("r-1", first.reportId());
        assertEquals("img-1", first.imageId());
        assertEquals(URI.create("http://127.0.0.1:1/cdn/a.jpg"), first.imageUrl());
        assertEquals(Instant.parse("2026-05-20T06:30:00Z"), first.takenAt());
        assertEquals("DSC_0001.jpg", first.originalFileName());
        assertFalse(first.toString().contains("cdn/a.jpg"), "toString must mask the signed image URL");
        // the session cookie is attached explicitly per request (stateless client)
        assertEquals("sessionid=sess-SECRET-A", lastReportsCookieHeader.get());
    }

    @Test
    void cdnDownloadNeverSendsCookieHeaderAndPublishesAtomically() throws IOException {
        Path destination = tempDir.resolve("download.jpg");
        client.downloadImage(URI.create(base + "/cdn/img-1.jpg"), destination);

        assertEquals(1, cdnHits.get());
        assertNull(lastCdnCookieHeader.get(),
                "the CDN download request must NOT carry any Cookie header (sessionid isolation)");
        org.junit.jupiter.api.Assertions.assertArrayEquals(CDN_BYTES, Files.readAllBytes(destination));
        assertFalse(Files.exists(tempDir.resolve("download.jpg.part")), ".part file must be moved away");
    }

    @Test
    void cdnDownloadFollowsManualRedirectHopWithoutCookie() throws IOException {
        Path destination = tempDir.resolve("download.jpg");
        client.downloadImage(URI.create(base + "/cdn/redirect"), destination);
        assertEquals(2, cdnHits.get(), "one 302 + one final 200, followed manually (max 3 hops)");
        assertNull(lastCdnCookieHeader.get(), "no Cookie header even across the redirect hop");
        org.junit.jupiter.api.Assertions.assertArrayEquals(CDN_BYTES, Files.readAllBytes(destination));
    }

    @Test
    void cdnDownloadFailureThrowsAndLeavesNoPartFile() {
        stubCdnStatus = 500;
        Path destination = tempDir.resolve("download.jpg");
        KidsnoteApiException e = assertThrows(KidsnoteApiException.class,
                () -> client.downloadImage(URI.create(base + "/cdn/img-1.jpg"), destination));
        assertFalse(e.getMessage().contains("/cdn/img-1.jpg"), "URL must not leak into the exception");
        assertFalse(Files.exists(destination));
        assertFalse(Files.exists(tempDir.resolve("download.jpg.part")));
    }

    @Test
    void ssrfUrlsAreBlockedWhenLocalUrlsNotAllowed() {
        properties.setAllowLocalUrls(false); // production default
        HttpKidsnoteApiClient guarded = newClient(
                new HttpClientConfig().kidsnoteApiHttpClient(), new HttpClientConfig().cdnDownloadHttpClient());
        int hitsBefore = cdnHits.get();

        KidsnoteApiException e1 = assertThrows(KidsnoteApiException.class,
                () -> guarded.downloadImage(URI.create("http://169.254.169.254/latest/meta-data"),
                        tempDir.resolve("a.jpg")));
        assertFalse(e1.getMessage().contains("169.254.169.254"), "blocked URL must not be echoed");
        assertThrows(KidsnoteApiException.class,
                () -> guarded.downloadImage(URI.create(base + "/cdn/img-1.jpg"), tempDir.resolve("b.jpg")),
                "plain http to loopback must be blocked when allowLocalUrls=false");
        assertThrows(KidsnoteApiException.class,
                () -> guarded.downloadImage(URI.create("ftp://example.com/x.jpg"), tempDir.resolve("c.jpg")));
        assertEquals(hitsBefore, cdnHits.get(), "no request must reach the server for blocked URLs");
        assertFalse(Files.exists(tempDir.resolve("a.jpg.part")));
    }

    @Test
    void redirectHopToDisallowedUrlIsRejectedByTheHopGuard() {
        // H-6: every manual redirect hop passes UrlSafety. The stub redirects to
        // an ftp:// URL, which is rejected even when local urls are allowed.
        int hitsBefore = cdnHits.get();
        Path destination = tempDir.resolve("d.jpg");
        KidsnoteApiException e = assertThrows(KidsnoteApiException.class,
                () -> client.downloadImage(URI.create(base + "/cdn/redirect-blocked"), destination));
        assertFalse(e.getMessage().contains("169.254.169.254"), "redirect target must not be echoed");
        assertEquals(hitsBefore + 1, cdnHits.get(), "only the first hop reaches the server");
        assertFalse(Files.exists(destination));
        assertFalse(Files.exists(tempDir.resolve("d.jpg.part")));
    }

    @Test
    void downloadLargerThanMaxBytesIsAbortedAndPartRemoved() {
        properties.setMaxDownloadBytes(8); // CDN_BYTES is 25 bytes
        HttpKidsnoteApiClient capped = newClient(
                new HttpClientConfig().kidsnoteApiHttpClient(), new HttpClientConfig().cdnDownloadHttpClient());
        Path destination = tempDir.resolve("big.jpg");
        KidsnoteApiException e = assertThrows(KidsnoteApiException.class,
                () -> capped.downloadImage(URI.create(base + "/cdn/img-1.jpg"), destination));
        assertTrue(e.getMessage().contains("size limit"));
        assertFalse(Files.exists(destination));
        assertFalse(Files.exists(tempDir.resolve("big.jpg.part")), ".part must be deleted on abort");
    }

    @Test
    void loginParsesSessionAndNeverLeaksCredentialsOrSessionId() {
        stubLoginStatus = 200;
        stubLoginContentType = "application/json";
        stubLoginBody = "{\"session_id\":\"sess-SECRET-1\",\"child_id\":\"child-9\"}";

        KidsnoteSession session = client.login("user@example.com", "pw-SECRET-2");
        assertEquals("sess-SECRET-1", session.sessionId());
        assertEquals("child-9", session.childId());
        assertTrue(lastLoginBody.get().contains("user%40example.com"), "credentials must be sent once, form-encoded");
        assertFalse(session.toString().contains("sess-SECRET-1"), "toString must mask the session id");
        assertFalse(session.toString().contains("child-9"), "toString must mask the child id");

        // failure path: 401 must not leak username/password/session
        stubLoginStatus = 401;
        SessionExpiredException e = assertThrows(SessionExpiredException.class,
                () -> client.login("user@example.com", "pw-SECRET-2"));
        assertFalse(e.getMessage().contains("user@example.com"));
        assertFalse(e.getMessage().contains("pw-SECRET-2"));
        assertFalse(e.getMessage().contains("sess-SECRET-1"));

        // 5xx is a protocol error, not a session expiry (M-11)
        stubLoginStatus = 503;
        KidsnoteApiException serverError = assertThrows(KidsnoteApiException.class,
                () -> client.login("user@example.com", "pw-SECRET-2"));
        assertFalse(serverError.getMessage().contains("pw-SECRET-2"));

        // null/blank credentials rejected without echoing input (M-11)
        assertThrows(IllegalArgumentException.class, () -> client.login(null, "x"));
        assertThrows(IllegalArgumentException.class, () -> client.login("u", " "));
        assertThrows(IllegalArgumentException.class, () -> client.login("u", null));
    }

    @Test
    void loginParsesSessionIdFromSetCookieHeaderOnly() {
        // C-1: the sessionid arrives via Set-Cookie; it is parsed from the
        // response headers and NOT stored in any cookie jar.
        stubLoginStatus = 200;
        stubLoginContentType = "application/json";
        stubLoginBody = "{\"child_id\":\"child-7\"}";
        stubLoginSetCookieHeader = "sessionid=USER_A_SECRET; Path=/; HttpOnly";

        KidsnoteSession session = client.login("userA", "pwA");
        assertEquals("USER_A_SECRET", session.sessionId());
        assertEquals("child-7", session.childId());
    }

    @Test
    void p0_1_statelessClientNeverLeaksOneUsersSessionCookieIntoAnotherRequest() {
        // C-1 / P0-1: use the REAL HttpClientConfig beans (no CookieManager).
        HttpClient realApiClient = new HttpClientConfig().kidsnoteApiHttpClient();
        HttpClient realCdnClient = new HttpClientConfig().cdnDownloadHttpClient();
        HttpKidsnoteApiClient realClient = newClient(realApiClient, realCdnClient);

        // User A logs in; the stub sets sessionid=USER_A_SECRET via Set-Cookie.
        stubLoginStatus = 200;
        stubLoginBody = "{\"child_id\":\"child-A\"}";
        stubLoginSetCookieHeader = "sessionid=USER_A_SECRET; Path=/";
        KidsnoteSession sessionA = realClient.login("userA", "pwA");
        assertEquals("USER_A_SECRET", sessionA.sessionId());

        // User B fetches reports with its own explicit session cookie.
        stubReportsBody = "{\"reports\":[]}";
        realClient.fetchReportImages("USER_B", "child-B");

        String cookieHeader = lastReportsCookieHeader.get();
        assertEquals("sessionid=USER_B", cookieHeader,
                "only the per-request explicit Cookie header may be sent — no cookie jar may add USER_A");
        assertFalse(cookieHeader.contains("USER_A_SECRET"),
                "user A's sessionid must never leak into user B's request (stateless client, C-1)");
    }
}
