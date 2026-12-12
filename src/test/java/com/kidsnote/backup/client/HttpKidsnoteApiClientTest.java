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
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Unit tests for {@link HttpKidsnoteApiClient} against a LOCAL
 * {@link HttpServer} stub (zero external network calls):
 * Redirect.NEVER session-expiry detection, 401/403/HTML handling, JSON
 * parsing, cookie-free CDN downloads, and credential non-leakage.
 */
class HttpKidsnoteApiClientTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private ExecutorService executor;
    private String base;
    private HttpKidsnoteApiClient client;

    private final AtomicInteger apiHits = new AtomicInteger();
    private final AtomicInteger redirectTargetHits = new AtomicInteger();
    private final AtomicInteger cdnHits = new AtomicInteger();
    private final AtomicReference<String> lastCdnCookieHeader = new AtomicReference<>("<unset>");

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        base = "http://127.0.0.1:" + server.getAddress().getPort();

        server.createContext("/api/v2/reports", exchange -> {
            apiHits.incrementAndGet();
            respond(exchange, stubReportsStatus, "text/json", stubReportsBody.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/redirected", exchange -> {
            redirectTargetHits.incrementAndGet();
            respond(exchange, 200, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/cdn/", exchange -> {
            cdnHits.incrementAndGet();
            lastCdnCookieHeader.set(exchange.getRequestHeaders().getFirst("Cookie"));
            if (stubCdnStatus == 200) {
                respond(exchange, 200, "application/octet-stream", CDN_BYTES);
            } else {
                respond(exchange, stubCdnStatus, "text/plain", "err".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.createContext("/api/v2/login", exchange -> {
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastLoginBody.set(requestBody);
            respond(exchange, stubLoginStatus, stubLoginContentType, stubLoginBody.getBytes(StandardCharsets.UTF_8));
        });
        server.start();

        BackupProperties properties = new BackupProperties();
        properties.setKidsnoteBaseUrl(base);
        HttpClient apiClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        HttpClient cdnClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        client = new HttpKidsnoteApiClient(apiClient, cdnClient, properties);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        executor.shutdownNow();
    }

    // stub controls (reset per test)
    private volatile int stubReportsStatus = 200;
    private volatile String stubReportsBody = "{\"reports\":[]}";
    private volatile int stubCdnStatus = 200;
    private volatile int stubLoginStatus = 200;
    private volatile String stubLoginContentType = "application/json";
    private volatile String stubLoginBody = "{}";
    private final AtomicReference<String> lastLoginBody = new AtomicReference<>();

    private static final byte[] CDN_BYTES = "fake-jpeg-bytes-0123456789".getBytes(StandardCharsets.UTF_8);

    private static void respond(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        if (status == 302 || status == 301) {
            exchange.getResponseHeaders().set("Location", "/redirected");
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    @Test
    void redirect302IsNotFollowedAndRaisesSessionExpiredImmediately() {
        stubReportsStatus = 302;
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
        stubReportsStatus = 200;
        stubReportsBody = "<html><body>login</body></html>";
        // content type is fixed to text/json in the stub context, so use login path for the html case
        stubLoginStatus = 200;
        stubLoginContentType = "text/html; charset=UTF-8";
        stubLoginBody = "<html>login page</html>";
        assertThrows(SessionExpiredException.class, () -> client.login("u", "p"));

        // reports endpoint with HTML content type:
        server.removeContext("/api/v2/reports");
        server.createContext("/api/v2/reports", exchange -> {
            apiHits.incrementAndGet();
            respond(exchange, 200, "text/html; charset=UTF-8", "<html></html>".getBytes(StandardCharsets.UTF_8));
        });
        assertThrows(SessionExpiredException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-SECRET-B"));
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
    }
}
