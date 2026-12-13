package com.kidsnote.backup.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link HttpKidsnoteApiClient} against a LOCAL
 * {@link HttpServer} stub that mirrors the live kidsnote web API endpoints
 * ({@code /api/web/login}, {@code /api/v1/me/info}, {@code /api/v1/children/},
 * {@code /api/v1_2/children/{id}/reports/}, {@code /api/v1_2/children/{id}/albums/}).
 * Zero external network calls.
 *
 * <p>Covered: JSON login + {@code Set-Cookie: sessionid} extraction, child-id
 * resolution via me/info (+ children/ fallback), 400/redirect/401/403/HTML
 * session-expiry mapping, reports+albums collection with DRF pagination and
 * the max-pages cap, foreign-origin {@code next} blocking (cookie never sent
 * off-origin), albums-404 tolerance, child-id path-traversal rejection,
 * Redirect.NEVER, cookie-free + stateless CDN downloads (C-1), SSRF guard +
 * download size cap (H-6), and credential/session non-leakage.</p>
 */
class HttpKidsnoteApiClientTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private ExecutorService executor;
    private String base;
    private HttpKidsnoteApiClient client;
    private BackupProperties properties;

    // ---- hit counters / request capture ----
    private final AtomicInteger loginHits = new AtomicInteger();
    private final AtomicInteger meInfoHits = new AtomicInteger();
    private final AtomicInteger childrenHits = new AtomicInteger();
    private final AtomicInteger reportsHits = new AtomicInteger();
    private final AtomicInteger albumsHits = new AtomicInteger();
    private final AtomicInteger redirectTargetHits = new AtomicInteger();
    private final AtomicInteger cdnHits = new AtomicInteger();
    private final AtomicReference<String> lastLoginBody = new AtomicReference<>();
    private final AtomicReference<String> lastLoginContentType = new AtomicReference<>();
    private final AtomicReference<String> lastLoginAccept = new AtomicReference<>();
    private final AtomicReference<String> lastLoginRequestCookie = new AtomicReference<>("<unset>");
    private final AtomicReference<String> lastMeInfoCookie = new AtomicReference<>();
    private final AtomicReference<String> lastChildrenCookie = new AtomicReference<>();
    private final AtomicReference<String> lastReportsCookie = new AtomicReference<>();
    private final AtomicReference<String> lastAlbumsCookie = new AtomicReference<>();
    private final AtomicReference<String> lastReportsPath = new AtomicReference<>();
    private final List<String> reportsPageCookies = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> lastCdnCookieHeader = new AtomicReference<>("<unset>");

    // ---- stub controls (reset per test) ----
    private volatile int stubLoginStatus = 200;
    private volatile String stubLoginContentType = "application/json";
    private volatile String stubLoginBody = "{}";
    private volatile List<String> stubLoginSetCookieHeaders =
            List.of("sessionid=sess-SECRET-A; Path=/; HttpOnly");
    private volatile int stubMeInfoStatus = 200;
    private volatile String stubMeInfoContentType = "application/json";
    private volatile String stubMeInfoBody = "{\"children\":[{\"id\": 1001}]}";
    private volatile boolean stubMeInfoRedirect = false;
    private volatile int stubChildrenStatus = 200;
    private volatile String stubChildrenContentType = "application/json";
    private volatile String stubChildrenBody = "{\"results\":[]}";
    private volatile Integer reportsForceStatus = null; // e.g. 302/401/403/500 overrides page bodies
    private volatile boolean reportsRedirect = false;
    private volatile boolean reportsHtml = false;
    private volatile Integer albumsForceStatus = null;
    private volatile boolean albumsRedirect = false;
    private volatile boolean albumsHtml = false;
    /** rawQuery -> 200-body for the reports feed ("page_size=20" is page 1). */
    private final Map<String, String> reportsBodiesByQuery = new ConcurrentHashMap<>();
    private final Map<String, String> albumsBodiesByQuery = new ConcurrentHashMap<>();
    private volatile String reportsDefaultBody = "{\"results\":[],\"next\":null}";
    private volatile String albumsDefaultBody = "{\"results\":[],\"next\":null}";
    private volatile int stubCdnStatus = 200;

    private static final String PAGE1_QUERY = "page_size=20";
    private static final byte[] CDN_BYTES = "fake-jpeg-bytes-0123456789".getBytes(StandardCharsets.UTF_8);

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        base = "http://127.0.0.1:" + server.getAddress().getPort();

        server.createContext("/api/web/login", exchange -> {
            loginHits.incrementAndGet();
            lastLoginBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastLoginContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            lastLoginAccept.set(exchange.getRequestHeaders().getFirst("Accept"));
            lastLoginRequestCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            for (String setCookie : stubLoginSetCookieHeaders) {
                exchange.getResponseHeaders().add("Set-Cookie", setCookie);
            }
            if (stubLoginStatus >= 300 && stubLoginStatus < 400) {
                // Low-3: a real 3xx must carry a Location header so that
                // redirectTargetHits == 0 actually proves the client did not follow it.
                exchange.getResponseHeaders().set("Location", "/redirected");
            }
            respond(exchange, stubLoginStatus, stubLoginContentType, stubLoginBody.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/api/v1/me/info", exchange -> {
            meInfoHits.incrementAndGet();
            lastMeInfoCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            if (stubMeInfoRedirect) {
                exchange.getResponseHeaders().set("Location", "/redirected");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
                return;
            }
            respond(exchange, stubMeInfoStatus, stubMeInfoContentType, stubMeInfoBody.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/api/v1/children/", exchange -> {
            childrenHits.incrementAndGet();
            lastChildrenCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            respond(exchange, stubChildrenStatus, stubChildrenContentType, stubChildrenBody.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/api/v1_2/children/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String cookie = exchange.getRequestHeaders().getFirst("Cookie");
            if (path.contains("/reports/")) {
                reportsHits.incrementAndGet();
                lastReportsCookie.set(cookie);
                lastReportsPath.set(path);
                reportsPageCookies.add(cookie);
                handleFeed(exchange, reportsForceStatus, reportsRedirect, reportsHtml,
                        reportsBodiesByQuery, reportsDefaultBody);
            } else if (path.contains("/albums/")) {
                albumsHits.incrementAndGet();
                lastAlbumsCookie.set(cookie);
                handleFeed(exchange, albumsForceStatus, albumsRedirect, albumsHtml,
                        albumsBodiesByQuery, albumsDefaultBody);
            } else {
                respond(exchange, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            }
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

    private static void handleFeed(HttpExchange exchange, Integer forceStatus, boolean redirect, boolean html,
            Map<String, String> bodiesByQuery, String defaultBody) throws IOException {
        if (redirect) {
            exchange.getResponseHeaders().set("Location", "/redirected");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
        }
        if (forceStatus != null) {
            respond(exchange, forceStatus, html ? "text/html; charset=UTF-8" : "application/json",
                    "{}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String query = exchange.getRequestURI().getRawQuery();
        String body = bodiesByQuery.getOrDefault(query == null ? "" : query, defaultBody);
        respond(exchange, 200, html ? "text/html; charset=UTF-8" : "application/json",
                body.getBytes(StandardCharsets.UTF_8));
    }

    // ---------- login + child id resolution ----------

    @Test
    void loginSendsJsonBodyAndResolvesChildIdFromMeInfoChildrenArray() throws Exception {
        stubMeInfoBody = "{\"children\":[{\"id\": 1001, \"name\":\"kid\"}]}";

        KidsnoteSession session = client.login("user@example.com", "pw-SECRET-2");

        assertEquals("sess-SECRET-A", session.sessionId(), "sessionid must come from the Set-Cookie header");
        assertEquals("1001", session.childId(), "numeric children[0].id must be read via asText()");
        // request shape: JSON body with both credentials, JSON headers, no cookie on login
        JsonNode sent = new ObjectMapper().readTree(lastLoginBody.get());
        assertEquals("user@example.com", sent.get("username").asText());
        assertEquals("pw-SECRET-2", sent.get("password").asText());
        assertEquals("application/json", lastLoginContentType.get());
        assertEquals("application/json", lastLoginAccept.get());
        assertNull(lastLoginRequestCookie.get(), "the login request itself must not carry a Cookie header");
        // child id was resolved via me/info with the session cookie
        assertEquals(1, loginHits.get());
        assertEquals(1, meInfoHits.get());
        assertEquals(0, childrenHits.get(), "children/ fallback must not be called when me/info has children");
        assertEquals("sessionid=sess-SECRET-A", lastMeInfoCookie.get());
        // masking
        assertFalse(session.toString().contains("sess-SECRET-A"));
        assertFalse(session.toString().contains("1001"));
    }

    @Test
    void loginFallsBackToChildrenResultsWhenMeInfoHasNoChildren() {
        stubMeInfoBody = "{\"user\":{\"id\":5}}"; // no children field
        stubChildrenBody = "{\"results\":[{\"id\":\"child-77\"}]}";

        KidsnoteSession session = client.login("u", "p");

        assertEquals("child-77", session.childId());
        assertEquals(1, meInfoHits.get());
        assertEquals(1, childrenHits.get());
        assertEquals("sessionid=sess-SECRET-A", lastChildrenCookie.get());
    }

    @Test
    void loginFallsBackToChildrenRootArrayWhenMeInfoChildrenIsEmpty() {
        stubMeInfoBody = "{\"children\":[]}";
        stubChildrenBody = "[{\"id\": 42}]";

        KidsnoteSession session = client.login("u", "p");

        assertEquals("42", session.childId(), "root-array form of /api/v1/children/ must be supported");
        assertEquals(1, childrenHits.get());
    }

    @Test
    void loginUsesChildIdFallbacksInMeInfo() {
        stubMeInfoBody = "{\"children\":[{\"enrollment\":{\"child_id\":\"c-enroll\"}}]}";
        assertEquals("c-enroll", client.login("u", "p").childId(), "enrollment.child_id fallback");

        stubMeInfoBody = "{\"child_id\":\"c-root\"}";
        assertEquals("c-root", client.login("u", "p").childId(), "root child_id fallback");
    }

    @Test
    void loginParsesSessionIdFromJsonBodyWhenNoSetCookie() {
        stubLoginSetCookieHeaders = List.of();
        stubLoginBody = "{\"session_id\":\"sess-json-1\"}";
        stubMeInfoBody = "{\"children\":[{\"id\":7}]}";

        KidsnoteSession session = client.login("u", "p");

        assertEquals("sess-json-1", session.sessionId(), "JSON session_id is the fallback");
        assertEquals("7", session.childId());
        assertEquals("sessionid=sess-json-1", lastMeInfoCookie.get());
    }

    @Test
    void loginWithoutAnySessionMaterialFails() {
        stubLoginSetCookieHeaders = List.of();
        stubLoginBody = "{}";
        KidsnoteApiException e = assertThrows(KidsnoteApiException.class, () -> client.login("u", "p"));
        assertEquals("Kidsnote login response is missing session material", e.getMessage(),
                "static message only — no credentials echoed");
        assertEquals(0, meInfoHits.get(), "no child-id lookup without a session");
    }

    @Test
    void loginWhenAccountHasNoLinkedChildThrows() {
        stubMeInfoBody = "{}";
        stubChildrenBody = "{\"results\":[]}";
        KidsnoteApiException e = assertThrows(KidsnoteApiException.class, () -> client.login("u", "p"));
        assertEquals("Kidsnote account has no linked child", e.getMessage());

        stubChildrenBody = "[]";
        assertThrows(KidsnoteApiException.class, () -> client.login("u", "p"));
    }

    @Test
    void loginBadCredentials400RaisesSessionExpiredWithoutLeakingCredentials() {
        stubLoginStatus = 400;
        stubLoginBody = "{\"err_code\":\"invalid_login\"}";

        SessionExpiredException e = assertThrows(SessionExpiredException.class,
                () -> client.login("user@example.com", "pw-SECRET-2"));
        assertFalse(e.getMessage().contains("user@example.com"));
        assertFalse(e.getMessage().contains("pw-SECRET-2"));
        assertEquals(1, loginHits.get());
        assertEquals(0, meInfoHits.get(), "no child-id lookup after a failed login");
    }

    @Test
    void loginAuthFailureStatusesRaiseSessionExpiredAndAreNeverFollowed() {
        for (int status : new int[] {301, 302, 303, 307, 308, 400, 401, 403}) {
            loginHits.set(0);
            redirectTargetHits.set(0);
            stubLoginStatus = status;
            assertThrows(SessionExpiredException.class, () -> client.login("u", "p"),
                    "login status " + status + " must raise SessionExpiredException");
            assertEquals(1, loginHits.get());
            assertEquals(0, redirectTargetHits.get(), "Redirect.NEVER: redirect target must not be requested");
        }
        // HTML login page also means the session/auth flow is gone
        stubLoginStatus = 200;
        stubLoginContentType = "text/html; charset=UTF-8";
        stubLoginBody = "<html>login page</html>";
        assertThrows(SessionExpiredException.class, () -> client.login("u", "p"));
        // 5xx is a protocol error, not a session expiry
        stubLoginStatus = 503;
        stubLoginContentType = "application/json";
        KidsnoteApiException serverError = assertThrows(KidsnoteApiException.class, () -> client.login("u", "p"));
        assertFalse(serverError.getMessage().contains("pw-SECRET-2"));
    }

    @Test
    void meInfoRedirectAndChildrenUnauthorizedRaiseSessionExpiredDuringLogin() {
        stubMeInfoRedirect = true;
        assertThrows(SessionExpiredException.class, () -> client.login("u", "p"));
        assertEquals(1, loginHits.get());
        assertEquals(1, meInfoHits.get());
        assertEquals(0, redirectTargetHits.get(), "me/info redirect must not be followed");

        stubMeInfoRedirect = false;
        stubMeInfoBody = "{}"; // forces the children/ fallback
        stubChildrenStatus = 401;
        assertThrows(SessionExpiredException.class, () -> client.login("u", "p"));
        assertEquals(1, childrenHits.get());
    }

    @Test
    void blankCredentialsAreRejectedWithoutEchoingInput() {
        assertThrows(IllegalArgumentException.class, () -> client.login(null, "x"));
        assertThrows(IllegalArgumentException.class, () -> client.login("u", " "));
        assertThrows(IllegalArgumentException.class, () -> client.login("u", null));
        assertEquals(0, loginHits.get(), "no request may be sent for blank credentials");
    }

    // ---------- loginWithChildren (multi-child linking) ----------

    @Test
    void loginWithChildrenReturnsAllChildrenFromMeInfoWithNamesCentersAndClasses() {
        stubMeInfoBody = """
                {"children":[
                  {"id":"child-a","name":"첫째","enrollment":{"center_name":"햇살어린이집","class_name":"햇님반"}},
                  {"id":2002,"name":"둘째","enrollment":[{"center_name":"달빛어린이집","belong_to_class_name":"달반"}]},
                  {"child_id":"child-c","name":"셋째","center_name":"루트원","class_name":"루트반"}
                ]}""";

        KidsnoteLoginChildren result = client.loginWithChildren("u", "p-SECRET");

        assertEquals("sess-SECRET-A", result.sessionId());
        assertEquals(3, result.children().size());
        KidsnoteChildInfo a = result.children().get(0);
        assertEquals("child-a", a.childId());
        assertEquals("첫째", a.name());
        assertEquals("햇살어린이집", a.centerName(), "enrollment object center_name");
        assertEquals("햇님반", a.className(), "enrollment object class_name");
        KidsnoteChildInfo b = result.children().get(1);
        assertEquals("2002", b.childId(), "numeric id read via asText()");
        assertEquals("둘째", b.name());
        assertEquals("달빛어린이집", b.centerName(), "enrollment array first element center_name");
        assertEquals("달반", b.className(), "belong_to_class_name fallback");
        KidsnoteChildInfo c = result.children().get(2);
        assertEquals("child-c", c.childId(), "child_id fallback");
        assertEquals("루트원", c.centerName(), "root center_name fallback");
        assertEquals("루트반", c.className(), "root class_name fallback");
        assertEquals(0, childrenHits.get(), "children/ fallback must not run when me/info has children");
        // masking (AGENTS.md 1.1)
        assertFalse(result.toString().contains("sess-SECRET-A"), "sessionId must be masked");
        assertFalse(result.toString().contains("child-a"), "childId must be masked inside the list");
        assertFalse(a.toString().contains("child-a"), "childId must be masked");
        assertTrue(a.toString().contains("childId=***"));
        assertTrue(result.toString().contains("sessionId=***"));
    }

    @Test
    void loginWithChildrenFallsBackToChildrenRootArrayAndResultsAndDedupesAndSkipsInvalidIds() {
        // me/info without children -> /api/v1/children/ root array
        stubMeInfoBody = "{}";
        stubChildrenBody = """
                [{"id":"kid-1","name":"일남"},
                 {"id":"kid-1","name":"중복"},
                 {"id":"../evil","name":"bad"},
                 {"child_id":"kid-2","name":"이녀","enrollment":[{"child_id":"kid-2","center_name":"원2","class_name":"반2"}]},
                 {"name":"no-id"}]""";

        KidsnoteLoginChildren result = client.loginWithChildren("u", "p");

        assertEquals(2, result.children().size(), "dedupe + invalid-id skip + no-id skip");
        assertEquals("kid-1", result.children().get(0).childId());
        assertEquals("일남", result.children().get(0).name(), "first occurrence wins");
        assertEquals("kid-2", result.children().get(1).childId());
        assertEquals("원2", result.children().get(1).centerName());
        assertEquals("반2", result.children().get(1).className());
        assertEquals(1, childrenHits.get());
        for (KidsnoteChildInfo child : result.children()) {
            assertFalse(child.toString().contains(child.childId()));
        }

        // results-array form
        stubChildrenBody = "{\"results\":[{\"id\":\"r-1\"},{\"id\":\"r-2\",\"name\":\"둘\"}]}";
        KidsnoteLoginChildren result2 = client.loginWithChildren("u", "p");
        assertEquals(List.of("r-1", "r-2"),
                result2.children().stream().map(KidsnoteChildInfo::childId).toList());
        assertEquals("", result2.children().get(0).name(), "missing name defaults to empty string");
        assertNull(result2.children().get(0).centerName());
        assertNull(result2.children().get(0).className());
    }

    @Test
    void loginWithChildrenThrowsWhenAccountHasNoLinkedChild() {
        stubMeInfoBody = "{}";
        stubChildrenBody = "{\"results\":[]}";
        KidsnoteApiException e = assertThrows(KidsnoteApiException.class,
                () -> client.loginWithChildren("u", "p"));
        assertEquals("Kidsnote account has no linked child", e.getMessage());

        stubMeInfoBody = "{\"children\":[]}";
        stubChildrenBody = "[]";
        assertThrows(KidsnoteApiException.class, () -> client.loginWithChildren("u", "p"));
    }

    @Test
    void loginDelegatesToLoginWithChildrenAndReturnsFirstChild() {
        stubMeInfoBody = """
                {"children":[{"id":"first-1","name":"첫째"},{"id":"second-2","name":"둘째"}]}""";
        KidsnoteSession session = client.login("u", "p");
        assertEquals("sess-SECRET-A", session.sessionId());
        assertEquals("first-1", session.childId(), "login() must return the first child of loginWithChildren");
        assertEquals(1, meInfoHits.get(), "exactly one me/info call — no double login");
        assertEquals(1, loginHits.get());
    }

    // ---------- reports + albums collection ----------

    @Test
    void fetchReportImagesCombinesReportsAndAlbumsWithPrefixesAndAttachedImages() {
        reportsBodiesByQuery.put(PAGE1_QUERY, """
                {"results":[
                  {"id":101,"created":"2026-05-20T15:30:00+09:00","attached_images":[
                    {"id":9001,"original":"http://127.0.0.1:1/cdn/a.jpg?sig=SECRET","original_file_name":"DSC_0001.jpg"},
                    {"id":"9002","large":"http://127.0.0.1:1/cdn/b.jpg"},
                    {"id":9003,"url":"http://127.0.0.1:1/cdn/c.jpg"},
                    {"id":9004,"original":"http://127.0.0.1:1/cdn/d.jpg"},
                    {"id":"","original":"http://127.0.0.1:1/cdn/skip-blank-id.jpg"},
                    {"id":9005,"original":"ht tp://invalid uri with spaces"}
                  ]},
                  {"id":"102","created_at":"2026-05-19T09:00:00Z","attached_images":[
                    {"id":9006,"original":"http://127.0.0.1:1/cdn/e.jpg"}
                  ]}
                ],"next":null}
                """);
        albumsBodiesByQuery.put(PAGE1_QUERY, """
                {"results":[
                  {"id":201,"created":"2026-05-18T10:00:00+09:00","attached_images":[
                    {"id":9101,"original":"http://127.0.0.1:1/cdn/album1.jpg","original_file_name":"ALBUM.jpg"}
                  ]}
                ],"next":null}
                """);

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");

        assertEquals(6, images.size(), "5 report images + 1 album image (blank id / invalid URI skipped)");

        KidsnoteReportImage first = images.get(0);
        assertEquals("report:101", first.reportId());
        assertEquals("report_9001", first.imageId(), "numeric id via asText(), namespaced with report_ (M-1)");
        assertEquals(URI.create("http://127.0.0.1:1/cdn/a.jpg?sig=SECRET"), first.imageUrl());
        assertEquals(java.time.Instant.parse("2026-05-20T06:30:00Z"), first.takenAt());
        assertEquals("DSC_0001.jpg", first.originalFileName());
        assertFalse(first.toString().contains("sig=SECRET"), "toString must mask the signed image URL");
        assertTrue(first.imageId().matches("^[A-Za-z0-9_-]+$"), "image id must stay filesystem-safe");

        assertEquals("report:101", images.get(1).reportId());
        assertEquals("report_9002", images.get(1).imageId(), "string id via asText(), namespaced");
        assertEquals(URI.create("http://127.0.0.1:1/cdn/b.jpg"), images.get(1).imageUrl(), "large fallback");
        assertEquals("b.jpg", images.get(1).originalFileName(), "file name falls back to the URL path segment");

        assertEquals(URI.create("http://127.0.0.1:1/cdn/c.jpg"), images.get(2).imageUrl(), "url fallback");
        assertEquals("c.jpg", images.get(2).originalFileName());
        assertEquals("d.jpg", images.get(3).originalFileName());

        assertEquals("report:102", images.get(4).reportId(), "string report id");
        assertEquals(java.time.Instant.parse("2026-05-19T09:00:00Z"), images.get(4).takenAt(), "created_at fallback");

        assertEquals("album:201", images.get(5).reportId(), "album prefix");
        assertEquals("album_9101", images.get(5).imageId(), "album image id namespaced with album_ (M-1)");
        assertEquals("ALBUM.jpg", images.get(5).originalFileName());

        // both feeds were queried on the encoded child path with the explicit session cookie
        assertEquals("/api/v1_2/children/child-1/reports/", lastReportsPath.get());
        assertEquals("sessionid=sess-SECRET-A", lastReportsCookie.get());
        assertEquals("sessionid=sess-SECRET-A", lastAlbumsCookie.get());
        assertEquals(1, reportsHits.get());
        assertEquals(1, albumsHits.get());
    }

    @Test
    void paginationFollowsNextWithinMaxPagesAndSendsCookieOnEveryPage() {
        properties.setKidsnoteMaxPagesPerFeed(3);
        client = newClient(new HttpClientConfig().kidsnoteApiHttpClient(), new HttpClientConfig().cdnDownloadHttpClient());
        String page2 = base + "/api/v1_2/children/child-1/reports/?page=2&page_size=20";
        String page3Relative = "/api/v1_2/children/child-1/reports/?page=3&page_size=20"; // path-absolute next
        String page4 = base + "/api/v1_2/children/child-1/reports/?page=4&page_size=20";
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[{\"id\":1,\"attached_images\":[{\"id\":11,\"original\":\"http://127.0.0.1:1/cdn/p1.jpg\"}]}],"
                        + "\"next\":\"" + page2 + "\"}");
        reportsBodiesByQuery.put("page=2&page_size=20",
                "{\"results\":[{\"id\":2,\"attached_images\":[{\"id\":12,\"original\":\"http://127.0.0.1:1/cdn/p2.jpg\"}]}],"
                        + "\"next\":\"" + page3Relative + "\"}");
        reportsBodiesByQuery.put("page=3&page_size=20",
                "{\"results\":[{\"id\":3,\"attached_images\":[{\"id\":13,\"original\":\"http://127.0.0.1:1/cdn/p3.jpg\"}]}],"
                        + "\"next\":\"" + page4 + "\"}");
        reportsBodiesByQuery.put("page=4&page_size=20",
                "{\"results\":[{\"id\":4,\"attached_images\":[{\"id\":14,\"original\":\"http://127.0.0.1:1/cdn/p4.jpg\"}]}],"
                        + "\"next\":null}");

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");

        assertEquals(3, reportsHits.get(), "maxPages=3: pages 1-3 fetched, page 4 must NOT be requested");
        assertEquals(3, images.size());
        assertEquals("report:1", images.get(0).reportId());
        assertEquals("report:2", images.get(1).reportId());
        assertEquals("report:3", images.get(2).reportId());
        assertTrue(reportsPageCookies.stream().allMatch("sessionid=sess-SECRET-A"::equals),
                "every paginated page must carry the explicit session cookie");
        assertEquals(3, reportsPageCookies.size());

        // tighten the cap: maxPages=2 stops after page 2 even though page 2 has a next
        properties.setKidsnoteMaxPagesPerFeed(2);
        client = newClient(new HttpClientConfig().kidsnoteApiHttpClient(), new HttpClientConfig().cdnDownloadHttpClient());
        reportsHits.set(0);
        reportsPageCookies.clear();
        images = client.fetchReportImages("sess-SECRET-A", "child-1");
        assertEquals(2, reportsHits.get(), "maxPages=2 cap must be respected");
        assertEquals(2, images.size());
    }

    @Test
    void paginationToForeignOriginIsBlockedBeforeAnyRequestAndCookieIsNeverSent() {
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[{\"id\":1,\"attached_images\":[]}],\"next\":\"https://evil.example/steal?page=2\"}");

        int hitsBefore = reportsHits.get();
        KidsnoteApiException e = assertThrows(KidsnoteApiException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-1"));

        assertEquals("Kidsnote pagination URL points outside the configured host", e.getMessage());
        assertFalse(e.getMessage().contains("evil.example"), "the foreign URL must not be echoed");
        assertFalse(e.getMessage().contains("sess-SECRET-A"), "the session id must not be echoed");
        assertEquals(hitsBefore + 1, reportsHits.get(),
                "only page 1 was fetched; the off-origin next URL was never requested (no cookie leaked)");

        // same host but different port is also a different origin
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[],\"next\":\"http://127.0.0.1:1/api/v1_2/children/child-1/reports/?page=2\"}");
        reportsHits.set(0);
        assertThrows(KidsnoteApiException.class, () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertEquals(1, reportsHits.get());

        // scheme mismatch (https vs the http base) is blocked as well
        int port = server.getAddress().getPort();
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[],\"next\":\"https://127.0.0.1:" + port + "/api/v1_2/children/child-1/reports/?page=2\"}");
        reportsHits.set(0);
        assertThrows(KidsnoteApiException.class, () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertEquals(1, reportsHits.get());
    }

    @Test
    void albums404IsToleratedButAlbums401_403_302AndHtmlRaiseSessionExpired() {
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[{\"id\":1,\"attached_images\":[{\"id\":11,\"original\":\"http://127.0.0.1:1/cdn/p1.jpg\"}]}],\"next\":null}");

        // 404 on albums -> empty album list, report results returned normally
        albumsForceStatus = 404;
        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");
        assertEquals(1, images.size());
        assertEquals("report:1", images.get(0).reportId());
        assertEquals(1, albumsHits.get());

        // 401 / 403 on albums -> SessionExpiredException (never swallowed as empty)
        for (int status : new int[] {401, 403}) {
            albumsForceStatus = status;
            SessionExpiredException e = assertThrows(SessionExpiredException.class,
                    () -> client.fetchReportImages("sess-SECRET-A", "child-1"),
                    "albums status " + status + " must raise SessionExpiredException");
            assertFalse(e.getMessage().contains("sess-SECRET-A"));
        }

        // 302 on albums -> SessionExpiredException and the redirect target is never hit
        albumsForceStatus = null;
        albumsRedirect = true;
        redirectTargetHits.set(0);
        assertThrows(SessionExpiredException.class, () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertEquals(0, redirectTargetHits.get(), "Redirect.NEVER must not follow the albums 302");

        // 200 with text/html on albums -> SessionExpiredException
        albumsRedirect = false;
        albumsHtml = true;
        assertThrows(SessionExpiredException.class, () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
    }

    @Test
    void sameRawImageIdInReportsAndAlbumsGetsDistinctFilesystemSafeNamespaces() {
        // M-1: identical raw image ids in the two feeds must not collide in
        // the DB UNIQUE(source_id, image_id) key.
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[{\"id\":1,\"attached_images\":[{\"id\":9001,\"original\":\"http://127.0.0.1:1/cdn/r.jpg\"}]}],\"next\":null}");
        albumsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[{\"id\":2,\"attached_images\":[{\"id\":9001,\"original\":\"http://127.0.0.1:1/cdn/a.jpg\"}]}],\"next\":null}");

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");

        assertEquals(2, images.size());
        assertEquals("report_9001", images.get(0).imageId());
        assertEquals("album_9001", images.get(1).imageId());
        assertNotEquals(images.get(0).imageId(), images.get(1).imageId());
        assertTrue(images.get(0).imageId().matches("^[A-Za-z0-9_-]+$"));
        assertTrue(images.get(1).imageId().matches("^[A-Za-z0-9_-]+$"));
    }

    @Test
    void queryOnlyRelativeNextKeepsTheFeedPath() {
        // M-3: next = "?page=2&page_size=20" is resolved against the CURRENT
        // page URL, so the /reports/ path is preserved.
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[{\"id\":1,\"attached_images\":[{\"id\":11,\"original\":\"http://127.0.0.1:1/cdn/p1.jpg\"}]}],"
                        + "\"next\":\"?page=2&page_size=20\"}");
        reportsBodiesByQuery.put("page=2&page_size=20",
                "{\"results\":[{\"id\":2,\"attached_images\":[{\"id\":12,\"original\":\"http://127.0.0.1:1/cdn/p2.jpg\"}]}],\"next\":null}");

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");

        assertEquals(2, reportsHits.get(), "the query-only relative next must be followed");
        assertEquals("/api/v1_2/children/child-1/reports/", lastReportsPath.get(),
                "page 2 must keep the reports feed path");
        assertEquals(2, images.size());
        assertEquals("report_11", images.get(0).imageId());
        assertEquals("report_12", images.get(1).imageId());
    }

    @Test
    void protocolRelativeAndUserinfoNextUrlsAreBlockedBeforeAnyRequest() {
        // protocol-relative //evil.example/x inherits the scheme but changes the host
        reportsBodiesByQuery.put(PAGE1_QUERY, "{\"results\":[],\"next\":\"//evil.example/x\"}");
        int hitsBefore = reportsHits.get();
        KidsnoteApiException e1 = assertThrows(KidsnoteApiException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertEquals("Kidsnote pagination URL points outside the configured host", e1.getMessage());
        assertFalse(e1.getMessage().contains("evil.example"));
        assertEquals(hitsBefore + 1, reportsHits.get(), "the protocol-relative URL was never requested");

        // userinfo must be rejected even when host/port would match (M-3)
        int port = server.getAddress().getPort();
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[],\"next\":\"http://evil@127.0.0.1:" + port + "/api/v1_2/children/child-1/reports/?page=2\"}");
        reportsHits.set(0);
        KidsnoteApiException e2 = assertThrows(KidsnoteApiException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertFalse(e2.getMessage().contains("evil@"));
        assertEquals(1, reportsHits.get(), "a userinfo-bearing next URL must never be requested");
    }

    @Test
    void sameOriginGuardNormalizesDefaultPortAndCaseAndRejectsForeignOrigins() {
        // direct guard test (package-private) with a non-local base — no network involved
        BackupProperties prodProps = new BackupProperties();
        prodProps.setKidsnoteBaseUrl("https://www.kidsnote.com");
        prodProps.setAllowLocalUrls(false);
        HttpKidsnoteApiClient prodClient = new HttpKidsnoteApiClient(
                new HttpClientConfig().kidsnoteApiHttpClient(), new HttpClientConfig().cdnDownloadHttpClient(),
                prodProps, new ObjectMapper());

        // allowed: same origin, explicit default port, upper-case scheme/host
        prodClient.requireSameOriginAsBase(URI.create("https://www.kidsnote.com/api/x"));
        prodClient.requireSameOriginAsBase(URI.create("https://www.kidsnote.com:443/api/x"));
        prodClient.requireSameOriginAsBase(URI.create("HTTPS://WWW.KIDSNOTE.COM/api/x"));

        // blocked: non-default port, scheme downgrade, userinfo, null host, look-alike host
        assertThrows(KidsnoteApiException.class,
                () -> prodClient.requireSameOriginAsBase(URI.create("https://www.kidsnote.com:8443/api/x")));
        assertThrows(KidsnoteApiException.class,
                () -> prodClient.requireSameOriginAsBase(URI.create("http://www.kidsnote.com/api/x")));
        assertThrows(KidsnoteApiException.class,
                () -> prodClient.requireSameOriginAsBase(URI.create("https://user@www.kidsnote.com/api/x")));
        assertThrows(KidsnoteApiException.class,
                () -> prodClient.requireSameOriginAsBase(URI.create("https://www.kidsnote.com.evil.com/api/x")));
        assertThrows(KidsnoteApiException.class,
                () -> prodClient.requireSameOriginAsBase(URI.create("https:///api/x"))); // null host
    }

    @Test
    void maxPagesPerFeedZeroOrNegativeIsClampedToOnePage() {
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[{\"id\":1,\"attached_images\":[]}],\"next\":\"?page=2&page_size=20\"}");
        for (int badMax : new int[] {0, -1}) {
            properties.setKidsnoteMaxPagesPerFeed(badMax);
            client = newClient(new HttpClientConfig().kidsnoteApiHttpClient(), new HttpClientConfig().cdnDownloadHttpClient());
            reportsHits.set(0);
            client.fetchReportImages("sess-SECRET-A", "child-1");
            assertEquals(1, reportsHits.get(),
                    "kidsnoteMaxPagesPerFeed=" + badMax + " must clamp to exactly one page (next never followed)");
        }
    }

    @Test
    void loginParsesSessionIdFromMultipleSetCookieHeadersUsingFirstPairOnly() {
        // Low-2: csrftoken first, then an EMPTY sessionid (Max-Age=0 deletion),
        // then the real one — the first cookie-pair of each header decides.
        stubLoginSetCookieHeaders = List.of(
                "csrftoken=abc; Path=/",
                "sessionid=; Max-Age=0",
                "sessionid=real-sess; Path=/; HttpOnly");
        KidsnoteSession session = client.login("u", "p");
        assertEquals("real-sess", session.sessionId());

        // quoted value is unquoted; attributes after ';' are never mistaken for the value
        stubLoginSetCookieHeaders = List.of("sessionid=\"quoted-sess\"; Path=/");
        assertEquals("quoted-sess", client.login("u", "p").sessionId());

        // only attributes / other cookies -> no session material
        stubLoginSetCookieHeaders = List.of("csrftoken=abc; Path=/", "other=x; HttpOnly");
        stubLoginBody = "{}";
        assertThrows(KidsnoteApiException.class, () -> client.login("u", "p"));
    }

    @Test
    void loginRejectsMalformedChildIdFromMeInfoAndFallsBackOnBlankEnrollment() {
        // M-2: a path-traversal child id coming back from me/info must be
        // rejected at login time so it can never be persisted in the DB.
        stubMeInfoBody = "{\"children\":[{\"id\":\"../evil\"}]}";
        KidsnoteApiException e = assertThrows(KidsnoteApiException.class, () -> client.login("u", "p"));
        assertEquals("Kidsnote child id is invalid", e.getMessage());
        assertFalse(e.getMessage().contains("../evil"), "the bad child id must not be echoed");

        // Low-1: blank enrollment.child_id yields null -> children/ fallback runs
        stubMeInfoBody = "{\"children\":[{\"enrollment\":{\"child_id\":\"  \"}}]}";
        stubChildrenBody = "{\"results\":[{\"id\":\"ok-1\"}]}";
        assertEquals("ok-1", client.login("u", "p").childId());
        assertEquals(1, childrenHits.get());
    }

    @Test
    void feedSessionExpiryAndServerErrors() {
        // 302 on reports -> SessionExpiredException, redirect never followed
        reportsRedirect = true;
        redirectTargetHits.set(0);
        SessionExpiredException e = assertThrows(SessionExpiredException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertEquals(1, reportsHits.get());
        assertEquals(0, redirectTargetHits.get());
        assertFalse(e.getMessage().contains("sess-SECRET-A"));
        assertFalse(e.getMessage().contains("child-1"));

        // 401/403 on reports -> SessionExpiredException
        for (int status : new int[] {401, 403}) {
            reportsRedirect = false;
            reportsForceStatus = status;
            reportsHits.set(0);
            assertThrows(SessionExpiredException.class,
                    () -> client.fetchReportImages("sess-SECRET-A", "child-1"),
                    "reports status " + status + " must raise SessionExpiredException");
            assertEquals(1, reportsHits.get());
        }

        // 200 with text/html on reports -> SessionExpiredException
        reportsForceStatus = null;
        reportsHtml = true;
        assertThrows(SessionExpiredException.class, () -> client.fetchReportImages("sess-SECRET-A", "child-1"));

        // 5xx on reports -> KidsnoteApiException (protocol error, not session expiry)
        reportsHtml = false;
        reportsForceStatus = 500;
        KidsnoteApiException serverError = assertThrows(KidsnoteApiException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertFalse(serverError.getMessage().contains("sess-SECRET-A"));
    }

    @Test
    void childIdWhitelistRejectsTraversalDotsAndControlCharsWithoutAnyRequest() {
        // M-2: whitelist ^[A-Za-z0-9_-]+$ — lone dots, separators, markers,
        // whitespace and control characters are all rejected.
        String[] badIds = {"../admin", "a/b", "a\\b", "a?b", "a#b", "..", ".", " ", "a b",
                "a\rb", "a\nb", "a\r\nb", "a\0b", null};
        for (String bad : badIds) {
            int before = reportsHits.get() + albumsHits.get();
            KidsnoteApiException e = assertThrows(KidsnoteApiException.class,
                    () -> client.fetchReportImages("sess-SECRET-A", bad),
                    "childId " + bad + " must be rejected");
            assertEquals("Kidsnote child id is invalid", e.getMessage(), "static message, no echo of the value");
            assertEquals(before, reportsHits.get() + albumsHits.get(), "no request may be sent for an invalid child id");
        }
    }

    // ---------- CDN download (unchanged security posture) ----------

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

    // ---------- statelessness / cross-user cookie isolation (C-1 / P0-1) ----------

    @Test
    void p0_1_statelessClientNeverLeaksOneUsersSessionCookieIntoAnotherRequest() {
        // C-1 / P0-1: use the REAL HttpClientConfig beans (no CookieManager).
        HttpClient realApiClient = new HttpClientConfig().kidsnoteApiHttpClient();
        HttpClient realCdnClient = new HttpClientConfig().cdnDownloadHttpClient();
        HttpKidsnoteApiClient realClient = newClient(realApiClient, realCdnClient);

        // User A logs in; the stub sets sessionid=USER_A_SECRET via Set-Cookie.
        stubLoginSetCookieHeaders = List.of("sessionid=USER_A_SECRET; Path=/");
        stubMeInfoBody = "{\"children\":[{\"id\":\"child-A\"}]}";
        KidsnoteSession sessionA = realClient.login("userA", "pwA");
        assertEquals("USER_A_SECRET", sessionA.sessionId());
        assertEquals("child-A", sessionA.childId());

        // User B fetches feeds with its own explicit session cookie.
        realClient.fetchReportImages("USER_B", "child-B");

        assertEquals("sessionid=USER_B", lastReportsCookie.get(),
                "only the per-request explicit Cookie header may be sent");
        assertEquals("sessionid=USER_B", lastAlbumsCookie.get());
        assertFalse(lastReportsCookie.get().contains("USER_A_SECRET"),
                "user A's sessionid must never leak into user B's request (stateless client, C-1)");
        assertFalse(lastAlbumsCookie.get().contains("USER_A_SECRET"));
        // the login request itself never carried a Cookie header either
        assertNull(lastLoginRequestCookie.get());
    }

    // ---------- sinceInclusive backfill: filtering + early pagination stop + backfill cap ----------

    private static final java.time.Instant SINCE = java.time.Instant.parse("2026-05-01T00:00:00Z");

    private void stubThreeReportPages() {
        String page2 = base + "/api/v1_2/children/child-1/reports/?page=2&page_size=20";
        String page3 = base + "/api/v1_2/children/child-1/reports/?page=3&page_size=20";
        // page 1: one entry after `since`, one exactly AT `since` (inclusive -> kept),
        // one before (excluded), one undated (kept); next -> page 2
        reportsBodiesByQuery.put(PAGE1_QUERY, """
                {"results":[
                  {"id":1,"created":"2026-05-20T15:30:00+09:00","attached_images":[
                    {"id":11,"original":"http://127.0.0.1:1/cdn/p1-new.jpg"}]},
                  {"id":2,"created":"2026-04-20T10:00:00+09:00","attached_images":[
                    {"id":12,"original":"http://127.0.0.1:1/cdn/p1-old.jpg"}]},
                  {"id":3,"attached_images":[
                    {"id":13,"original":"http://127.0.0.1:1/cdn/p1-undated.jpg"}]},
                  {"id":8,"created":"2026-05-01T09:00:00+09:00","attached_images":[
                    {"id":18,"original":"http://127.0.0.1:1/cdn/p1-at-since.jpg"}]}
                ],"next":"%s"}
                """.formatted(page2));
        // page 2: every DATED entry is before `since` (plus one undated) -> early stop, page 3 never fetched
        reportsBodiesByQuery.put("page=2&page_size=20", """
                {"results":[
                  {"id":4,"created":"2026-04-10T00:00:00Z","attached_images":[
                    {"id":14,"original":"http://127.0.0.1:1/cdn/p2-old1.jpg"}]},
                  {"id":5,"created":"2026-04-01T00:00:00Z","attached_images":[
                    {"id":15,"original":"http://127.0.0.1:1/cdn/p2-old2.jpg"}]},
                  {"id":6,"attached_images":[
                    {"id":16,"original":"http://127.0.0.1:1/cdn/p2-undated.jpg"}]}
                ],"next":"%s"}
                """.formatted(page3));
        // page 3: must NEVER be requested during a backfill (it even has a newer entry)
        reportsBodiesByQuery.put("page=3&page_size=20", """
                {"results":[
                  {"id":7,"created":"2026-05-25T00:00:00Z","attached_images":[
                    {"id":17,"original":"http://127.0.0.1:1/cdn/p3-newer.jpg"}]}
                ],"next":null}
                """);
    }

    @Test
    void sinceInclusiveExcludesOlderEntriesAndStopsPaginationEarlyOnAllOldPage() {
        stubThreeReportPages();

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1", SINCE);

        // page 1 (mixed) + page 2 (all dated entries older than SINCE) fetched; page 3 NOT requested
        assertEquals(2, reportsHits.get(), "early stop: the all-old page 2 must end pagination before page 3");
        assertEquals(1, albumsHits.get(), "albums feed still runs once");
        // collected: the new entry, the entry exactly AT SINCE (inclusive bound), and both
        // undated entries; the three pre-SINCE entries are excluded
        assertEquals(4, images.size());
        assertEquals("report_11", images.get(0).imageId());
        assertEquals(java.time.Instant.parse("2026-05-20T06:30:00Z"), images.get(0).takenAt(),
                "2026-05-20T15:30:00+09:00 == 2026-05-20T06:30:00Z, after SINCE -> kept");
        assertEquals("report_13", images.get(1).imageId(), "undated entries are kept (only dated pre-since entries are excluded)");
        assertEquals("report_18", images.get(2).imageId(), "an entry exactly AT sinceInclusive is kept (inclusive bound)");
        assertEquals(SINCE, images.get(2).takenAt());
        assertEquals("report_16", images.get(3).imageId());
        for (KidsnoteReportImage img : images) {
            assertFalse(img.imageId().equals("report_12") || img.imageId().equals("report_14") || img.imageId().equals("report_15"),
                    "entries taken before sinceInclusive must be excluded: " + img.imageId());
        }
        assertFalse(images.stream().anyMatch(img -> img.imageId().equals("report_17")),
                "page 3 was never requested, so its entry cannot appear");
    }

    @Test
    void twoArgFetchWithoutSinceKeepsLegacyBehaviorOnSamePages() {
        stubThreeReportPages();

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");

        // legacy: no filtering, no early stop; default cap kidsnoteMaxPagesPerFeed=3 -> pages 1-3
        assertEquals(3, reportsHits.get(), "without sinceInclusive the maxPagesPerFeed cap applies (no early stop)");
        assertEquals(8, images.size(), "all entries of pages 1-3 are collected, including pre-since ones");
        assertTrue(images.stream().anyMatch(img -> img.imageId().equals("report_12")), "old entry kept without since");
        assertTrue(images.stream().anyMatch(img -> img.imageId().equals("report_17")), "page 3 reached under the legacy cap");
    }

    @Test
    void backfillMaxPagesPerFeedCapsPaginationWhenSinceInclusiveGiven() {
        stubThreeReportPages();
        // make every page "new enough" so only the CAP can stop pagination:
        // page 3 has a dated entry after SINCE and no next, but we add page 4 via page 3's next instead.
        String page4 = base + "/api/v1_2/children/child-1/reports/?page=4&page_size=20";
        reportsBodiesByQuery.put("page=3&page_size=20", """
                {"results":[
                  {"id":7,"created":"2026-05-25T00:00:00Z","attached_images":[
                    {"id":17,"original":"http://127.0.0.1:1/cdn/p3.jpg"}]}
                ],"next":"%s"}
                """.formatted(page4));
        reportsBodiesByQuery.put("page=4&page_size=20", """
                {"results":[
                  {"id":8,"created":"2026-05-26T00:00:00Z","attached_images":[
                    {"id":18,"original":"http://127.0.0.1:1/cdn/p4.jpg"}]}
                ],"next":null}
                """);
        // page 2 now has a NEW dated entry too, so no early stop anywhere
        reportsBodiesByQuery.put("page=2&page_size=20", """
                {"results":[
                  {"id":4,"created":"2026-05-10T00:00:00Z","attached_images":[
                    {"id":14,"original":"http://127.0.0.1:1/cdn/p2-new.jpg"}]}
                ],"next":"%s"}
                """.formatted(base + "/api/v1_2/children/child-1/reports/?page=3&page_size=20"));

        properties.setKidsnoteMaxPagesPerFeed(3);
        properties.setKidsnoteBackfillMaxPagesPerFeed(2);
        client = newClient(new HttpClientConfig().kidsnoteApiHttpClient(), new HttpClientConfig().cdnDownloadHttpClient());

        // backfill (since != null) -> backfill cap 2 pages, even though 4 pages exist
        // page 1 yields report_11/report_13/report_18 (report_12 is pre-SINCE), page 2 yields report_14
        reportsHits.set(0);
        List<KidsnoteReportImage> backfill = client.fetchReportImages("sess-SECRET-A", "child-1", SINCE);
        assertEquals(2, reportsHits.get(), "backfillMaxPagesPerFeed=2 must cap the backfill at 2 pages (page 3/4 never requested)");
        assertEquals(4, backfill.size());

        // legacy (since == null) -> incremental cap 3 pages, no filtering
        reportsHits.set(0);
        List<KidsnoteReportImage> incremental = client.fetchReportImages("sess-SECRET-A", "child-1");
        assertEquals(3, reportsHits.get(), "kidsnoteMaxPagesPerFeed=3 must still cap the incremental run at 3 pages");
        assertEquals(6, incremental.size(), "pages 1-3 without filtering: 4 + 1 + 1 entries");

        // clamping: a zero/negative backfill cap becomes exactly one page
        for (int badCap : new int[] {0, -5}) {
            properties.setKidsnoteBackfillMaxPagesPerFeed(badCap);
            client = newClient(new HttpClientConfig().kidsnoteApiHttpClient(), new HttpClientConfig().cdnDownloadHttpClient());
            reportsHits.set(0);
            client.fetchReportImages("sess-SECRET-A", "child-1", SINCE);
            assertEquals(1, reportsHits.get(), "backfillMaxPagesPerFeed=" + badCap + " must clamp to one page");
        }
    }

    @Test
    void backfillMaxPagesPerFeedDefaultsToFifty() {
        assertEquals(50, new BackupProperties().getKidsnoteBackfillMaxPagesPerFeed(),
                "default backfill cap is 50 pages per feed (= 1,000 entries per feed at page_size 20)");
        assertEquals(3, new BackupProperties().getKidsnoteMaxPagesPerFeed(), "incremental cap unchanged");
    }

    // ---------- bare continuation tokens in `next` (live www.kidsnote.com shape) ----------

    @Test
    void bareStringAndNumericNextTokensAreAppendedAsPageParamToTheInitialUrl() {
        properties.setKidsnoteMaxPagesPerFeed(10); // 4 pages are stubbed below
        client = newClient(new HttpClientConfig().kidsnoteApiHttpClient(), new HttpClientConfig().cdnDownloadHttpClient());
        // page 1 -> next: "cursor_page_2" (bare opaque string token)
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[{\"id\":1,\"attached_images\":[{\"id\":11,\"original\":\"http://127.0.0.1:1/cdn/p1.jpg\"}]}],"
                        + "\"next\":\"cursor_page_2\"}");
        // resolved: initial + "&page=cursor_page_2" -> raw query "page_size=20&page=cursor_page_2"
        reportsBodiesByQuery.put("page_size=20&page=cursor_page_2",
                "{\"results\":[{\"id\":2,\"attached_images\":[{\"id\":12,\"original\":\"http://127.0.0.1:1/cdn/p2.jpg\"}]}],"
                        + "\"next\":\"cD0y/x+y\"}"); // token needing URL encoding
        // URLEncoder encodes '/' and '+' -> raw query "page_size=20&page=cD0y%2Fx%2By"
        reportsBodiesByQuery.put("page_size=20&page=cD0y%2Fx%2By",
                "{\"results\":[{\"id\":3,\"attached_images\":[{\"id\":13,\"original\":\"http://127.0.0.1:1/cdn/p3.jpg\"}]}],"
                        + "\"next\":4}"); // bare NUMERIC token
        reportsBodiesByQuery.put("page_size=20&page=4",
                "{\"results\":[{\"id\":4,\"attached_images\":[{\"id\":14,\"original\":\"http://127.0.0.1:1/cdn/p4.jpg\"}]}],"
                        + "\"next\":null}");

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");

        assertEquals(4, reportsHits.get(),
                "bare string / encoded / numeric tokens must paginate via &page= on the INITIAL url");
        assertEquals(4, images.size());
        assertEquals("report_11", images.get(0).imageId());
        assertEquals("report_12", images.get(1).imageId());
        assertEquals("report_13", images.get(2).imageId());
        assertEquals("report_14", images.get(3).imageId());
        assertEquals("/api/v1_2/children/child-1/reports/", lastReportsPath.get(),
                "bare tokens must keep the feed path of the initial URL");
        assertTrue(reportsPageCookies.stream().allMatch("sessionid=sess-SECRET-A"::equals),
                "every bare-token page must carry the explicit session cookie");
    }

    @Test
    void repeatedNextTokenStopsPaginationInsteadOfLoopingForever() {
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[{\"id\":1,\"attached_images\":[{\"id\":11,\"original\":\"http://127.0.0.1:1/cdn/p1.jpg\"}]}],"
                        + "\"next\":\"same-token\"}");
        // page 2 returns the SAME bare token -> resolves to the SAME url -> must stop
        reportsBodiesByQuery.put("page_size=20&page=same-token",
                "{\"results\":[{\"id\":2,\"attached_images\":[{\"id\":12,\"original\":\"http://127.0.0.1:1/cdn/p2.jpg\"}]}],"
                        + "\"next\":\"same-token\"}");

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");

        assertEquals(2, reportsHits.get(), "the duplicate page URL must not be requested again (no infinite loop)");
        assertEquals(2, images.size());
        assertEquals("report_11", images.get(0).imageId());
        assertEquals("report_12", images.get(1).imageId());
    }

    @Test
    void dateWrittenAndHighImageUrlFallbacksAreParsed() {
        reportsBodiesByQuery.put(PAGE1_QUERY, """
                {"results":[
                  {"id":5,"date_written":"2026-04-01","attached_images":[
                    {"id":51,"high":"http://127.0.0.1:1/cdn/high.jpg"}
                  ]}
                ],"next":null}
                """);

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");

        assertEquals(1, images.size());
        KidsnoteReportImage img = images.get(0);
        assertEquals("report:5", img.reportId());
        assertEquals(URI.create("http://127.0.0.1:1/cdn/high.jpg"), img.imageUrl(), "high image-url fallback");
        assertEquals("high.jpg", img.originalFileName(), "file name falls back to the URL path segment");
        // 2026-04-01 at start of day in Asia/Seoul == 2026-03-31T15:00:00Z
        assertEquals(java.time.Instant.parse("2026-03-31T15:00:00Z"), img.takenAt(),
                "date_written (bare yyyy-MM-dd) must parse as start-of-day Asia/Seoul");
    }

    @Test
    void bareNextTokenWithControlCharactersOrWhitespaceIsRejectedAsMalformed() {
        // JSON escape \r decodes to a real CR inside the token
        reportsBodiesByQuery.put(PAGE1_QUERY, "{\"results\":[],\"next\":\"bad\\rtoken\"}");
        KidsnoteApiException e1 = assertThrows(KidsnoteApiException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertEquals("Kidsnote pagination URL is malformed", e1.getMessage());

        reportsBodiesByQuery.put(PAGE1_QUERY, "{\"results\":[],\"next\":\"bad token\"}");
        KidsnoteApiException e2 = assertThrows(KidsnoteApiException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertEquals("Kidsnote pagination URL is malformed", e2.getMessage());
        assertFalse(e2.getMessage().contains("bad token"), "the token must not be echoed");

        reportsBodiesByQuery.put(PAGE1_QUERY, "{\"results\":[],\"next\":\"bad\\u0000token\"}");
        KidsnoteApiException e3 = assertThrows(KidsnoteApiException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertEquals("Kidsnote pagination URL is malformed", e3.getMessage());

        reportsBodiesByQuery.put(PAGE1_QUERY, "{\"results\":[],\"next\":\"bad\\ntoken\"}");
        assertThrows(KidsnoteApiException.class, () -> client.fetchReportImages("sess-SECRET-A", "child-1"));

        // Leading/trailing control characters must also be rejected (not stripped by trim)
        reportsBodiesByQuery.put(PAGE1_QUERY, "{\"results\":[],\"next\":\"\\r\\n2\\r\\n\"}");
        KidsnoteApiException e4 = assertThrows(KidsnoteApiException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertEquals("Kidsnote pagination URL is malformed", e4.getMessage());
    }

    @Test
    void schemePrefixedNextValuesAreRejectedWhileIsoTimestampBareTokenWorks() {
        for (String badNext : new String[] { "javascript:alert(1)", "foo:bar", "http:evil.com" }) {
            reportsBodiesByQuery.clear();
            reportsHits.set(0);
            reportsBodiesByQuery.put(PAGE1_QUERY, "{\"results\":[],\"next\":\"" + badNext + "\"}");
            assertThrows(KidsnoteApiException.class,
                    () -> client.fetchReportImages("sess-SECRET-A", "child-1"),
                    "scheme-prefixed next must be rejected: " + badNext);
            assertEquals(1, reportsHits.get(), "scheme-prefixed next must never be requested: " + badNext);
        }

        // ISO timestamp bare token starts with a digit -> not a URI scheme, encoded into &page=
        reportsBodiesByQuery.clear();
        reportsHits.set(0);
        reportsBodiesByQuery.put(PAGE1_QUERY,
                "{\"results\":[{\"id\":1,\"created\":\"\",\"date_written\":\"2026-04-01\","
                        + "\"attached_images\":[{\"id\":11,\"original\":\"http://127.0.0.1:1/cdn/t1.jpg\"}]}],"
                        + "\"next\":\"2026-04-01T12:00:00\"}");
        reportsBodiesByQuery.put("page_size=20&page=2026-04-01T12%3A00%3A00",
                "{\"results\":[{\"id\":2,\"created\":\"2026-04-01T11:00:00+09:00\","
                        + "\"attached_images\":[{\"id\":12,\"original\":\"http://127.0.0.1:1/cdn/t2.jpg\"}]}],"
                        + "\"next\":null}");
        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");
        assertEquals(2, reportsHits.get());
        assertEquals(2, images.size());
        assertEquals(java.time.Instant.parse("2026-03-31T15:00:00Z"), images.get(0).takenAt(),
                "blank created must fall back to date_written");
    }

    @Test
    void non200FeedStatusMessageCarriesOnlyTheStaticFeedLabelAndStatus() {
        reportsForceStatus = 500;
        KidsnoteApiException e = assertThrows(KidsnoteApiException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertEquals("Kidsnote reports feed returned HTTP 500", e.getMessage());
        assertFalse(e.getMessage().contains("child-1"), "child id must not leak");
        assertFalse(e.getMessage().contains("sess-SECRET-A"), "session id must not leak");

        reportsForceStatus = null; // reports back to normal
        albumsForceStatus = 503;
        KidsnoteApiException e2 = assertThrows(KidsnoteApiException.class,
                () -> client.fetchReportImages("sess-SECRET-A", "child-1"));
        assertEquals("Kidsnote albums feed returned HTTP 503", e2.getMessage());
    }

    // ---------- kidsnote video backup (attached_video / attached_videos) ----------

    @Test
    void videoBackupDefaultsAreEnabledAndDownloadCapIs200MiB() {
        BackupProperties defaults = new BackupProperties();
        assertTrue(defaults.isKidsnoteIncludeVideos(), "videos are collected by default");
        assertEquals(200L * 1024L * 1024L, defaults.getMaxDownloadBytes());
        assertEquals(209715200L, defaults.getMaxDownloadBytes(),
                "default download cap is 200 MiB = 209715200 bytes (covers videos)");
    }

    @Test
    void singleAttachedVideoIsCollectedWithVideoNamespaceAlongsideImages() {
        reportsBodiesByQuery.put(PAGE1_QUERY, """
                {"results":[
                  {"id":301,"created":"2026-05-20T15:30:00+09:00",
                   "attached_images":[{"id":9001,"original":"http://127.0.0.1:1/cdn/pic.jpg","original_file_name":"PIC.jpg"}],
                   "attached_video":{"id":7001,"original":"http://127.0.0.1:1/cdn/orig.mp4?sig=SECRET","high":"http://127.0.0.1:1/cdn/high.mp4","original_file_name":"clip.mp4"}},
                  {"id":302,"created":"2026-05-19T10:00:00+09:00",
                   "attached_video":{"id":"7002","high":"http://127.0.0.1:1/cdn/vid-high2.mov","url":"http://127.0.0.1:1/cdn/vid-url2.mov"}},
                  {"id":303,"created":"2026-05-18T09:00:00Z",
                   "attached_video":{"id":7003,"url":"http://127.0.0.1:1/cdn/only-url"}}
                ],"next":null}
                """);
        albumsBodiesByQuery.put(PAGE1_QUERY, """
                {"results":[
                  {"id":401,"created":"2026-05-17T10:00:00+09:00",
                   "attached_video":{"id":8001,"low":"http://127.0.0.1:1/cdn/album-vid"}}
                ],"next":null}
                """);

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");

        assertEquals(5, images.size(), "1 report image + 3 report videos + 1 album video");

        // the photo of item 301 is still collected first
        assertEquals("report_9001", images.get(0).imageId());
        assertEquals("PIC.jpg", images.get(0).originalFileName());

        KidsnoteReportImage v1 = images.get(1);
        assertEquals("report:301", v1.reportId());
        assertEquals("report_vid_7001", v1.imageId(), "video namespace report_vid_ — never collides with report_");
        assertEquals(URI.create("http://127.0.0.1:1/cdn/orig.mp4?sig=SECRET"), v1.imageUrl(),
                "URL priority: original beats high");
        assertEquals("clip.mp4", v1.originalFileName(), "original_file_name wins as file name");
        assertEquals(java.time.Instant.parse("2026-05-20T06:30:00Z"), v1.takenAt());
        assertFalse(v1.toString().contains("sig=SECRET"), "the signed video URL must be masked in toString()");
        assertTrue(v1.imageId().matches("^[A-Za-z0-9_-]+$"), "video id must stay filesystem-safe");

        KidsnoteReportImage v2 = images.get(2);
        assertEquals("report_vid_7002", v2.imageId(), "string video id via asText()");
        assertEquals(URI.create("http://127.0.0.1:1/cdn/vid-high2.mov"), v2.imageUrl(), "high beats url");
        assertEquals("vid-high2.mov", v2.originalFileName(), "file name falls back to the URL path segment");

        KidsnoteReportImage v3 = images.get(3);
        assertEquals("report_vid_7003", v3.imageId());
        assertEquals(URI.create("http://127.0.0.1:1/cdn/only-url"), v3.imageUrl(), "url is the third fallback");
        assertEquals("only-url.mp4", v3.originalFileName(), "a name without any extension gets .mp4 appended");

        KidsnoteReportImage av = images.get(4);
        assertEquals("album:401", av.reportId());
        assertEquals("album_vid_8001", av.imageId(), "album video namespace album_vid_");
        assertEquals(URI.create("http://127.0.0.1:1/cdn/album-vid"), av.imageUrl(), "low is the last URL fallback");
        assertEquals("album-vid.mp4", av.originalFileName(), "extensionless URL segment gets .mp4 appended");
    }

    @Test
    void attachedVideosArrayIsCollectedAndDuplicateIdsWithSingleVideoAreDeduped() {
        reportsBodiesByQuery.put(PAGE1_QUERY, """
                {"results":[
                  {"id":310,"created":"2026-05-20T15:30:00+09:00",
                   "attached_video":{"id":7100,"original":"http://127.0.0.1:1/cdn/dup.mp4"},
                   "attached_videos":[
                     {"id":7100,"original":"http://127.0.0.1:1/cdn/dup.mp4"},
                     {"id":7101,"original":"http://127.0.0.1:1/cdn/v2.mp4","original_file_name":"second.MOV"},
                     {"id":"","original":"http://127.0.0.1:1/cdn/blank-id.mp4"},
                     {"id":7102,"original":"ht tp://invalid uri"},
                     {"original":"http://127.0.0.1:1/cdn/no-id.mp4"},
                     "not-an-object"
                   ]}
                ],"next":null}
                """);

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");

        assertEquals(2, images.size(),
                "blank id / invalid URI / missing id / non-object entries are skipped; the duplicate id is collected once");
        assertEquals("report_vid_7100", images.get(0).imageId());
        assertEquals("report_vid_7101", images.get(1).imageId());
        assertEquals("second.MOV", images.get(1).originalFileName());
        assertEquals(1, images.stream().filter(i -> i.imageId().equals("report_vid_7100")).count(),
                "attached_video + attached_videos carrying the same id must yield exactly one entry");
    }

    @Test
    void kidsnoteIncludeVideosFalseCollectsOnlyPhotos() {
        properties.setKidsnoteIncludeVideos(false);
        client = newClient(new HttpClientConfig().kidsnoteApiHttpClient(), new HttpClientConfig().cdnDownloadHttpClient());
        reportsBodiesByQuery.put(PAGE1_QUERY, """
                {"results":[
                  {"id":320,"created":"2026-05-20T15:30:00+09:00",
                   "attached_images":[{"id":9301,"original":"http://127.0.0.1:1/cdn/p.jpg"}],
                   "attached_video":{"id":7301,"original":"http://127.0.0.1:1/cdn/v.mp4"},
                   "attached_videos":[{"id":7302,"original":"http://127.0.0.1:1/cdn/v2.mp4"}]}
                ],"next":null}
                """);
        albumsBodiesByQuery.put(PAGE1_QUERY, """
                {"results":[
                  {"id":420,"created":"2026-05-19T10:00:00+09:00",
                   "attached_video":{"id":8301,"original":"http://127.0.0.1:1/cdn/av.mp4"}}
                ],"next":null}
                """);

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1");

        assertEquals(1, images.size(), "only the photo is collected when kidsnoteIncludeVideos=false");
        assertEquals("report_9301", images.get(0).imageId());
        assertTrue(images.stream().noneMatch(i -> i.imageId().contains("_vid_")),
                "no video-namespaced entry may appear");
    }

    @Test
    void sinceInclusiveFilterAppliesToVideoEntriesAsWell() {
        reportsBodiesByQuery.put(PAGE1_QUERY, """
                {"results":[
                  {"id":330,"created":"2026-05-20T15:30:00+09:00",
                   "attached_video":{"id":7401,"original":"http://127.0.0.1:1/cdn/new.mp4"}},
                  {"id":331,"created":"2026-04-20T10:00:00+09:00",
                   "attached_images":[{"id":9401,"original":"http://127.0.0.1:1/cdn/old.jpg"}],
                   "attached_video":{"id":7402,"original":"http://127.0.0.1:1/cdn/old.mp4"}},
                  {"id":332,"created":"2026-05-01T09:00:00+09:00",
                   "attached_video":{"id":7403,"original":"http://127.0.0.1:1/cdn/at-since.mp4"}}
                ],"next":null}
                """);

        List<KidsnoteReportImage> images = client.fetchReportImages("sess-SECRET-A", "child-1", SINCE);

        assertEquals(2, images.size(),
                "the pre-since item loses BOTH its video and its image; the at-since video is kept (inclusive bound)");
        assertEquals("report_vid_7401", images.get(0).imageId());
        assertEquals("report_vid_7403", images.get(1).imageId());
        assertEquals(SINCE, images.get(1).takenAt(), "2026-05-01T09:00:00+09:00 == SINCE exactly -> kept");
        assertTrue(images.stream().noneMatch(
                        i -> i.imageId().equals("report_vid_7402") || i.imageId().equals("report_9401")),
                "entries taken before sinceInclusive must be excluded (videos included)");
    }
}
