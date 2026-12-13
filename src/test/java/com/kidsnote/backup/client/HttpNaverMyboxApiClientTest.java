package com.kidsnote.backup.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.kidsnote.backup.channel.DeliveryException;
import com.kidsnote.backup.channel.ErrorCategory;
import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.config.HttpClientConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link HttpNaverMyboxApiClient} against a LOCAL
 * {@link HttpServer} stub (zero external network calls): monthly folder
 * lookup/create + per-target caching (C-2), the two-step upload (uploadUrl +
 * multipart Filedata), 404 cache invalidation, SSRF guard on the upload URL
 * (H-6), and the AUTH_FAILED / QUOTA_FULL / RETRYABLE error mapping with PAT
 * non-leakage.
 */
class HttpNaverMyboxApiClientTest {

    private static final String PAT = "PAT-SECRET-XYZ-123";

    @TempDir
    Path tempDir;

    private HttpServer server;
    private ExecutorService executor;
    private String base;
    private HttpNaverMyboxApiClient client;
    private BackupProperties properties;

    private final AtomicInteger listHits = new AtomicInteger();
    private final AtomicInteger createHits = new AtomicInteger();
    private final AtomicInteger issueHits = new AtomicInteger();
    private final AtomicInteger uploadHits = new AtomicInteger();
    private final AtomicReference<String> lastAuthHeader = new AtomicReference<>();
    private final AtomicReference<String> lastUploadContentType = new AtomicReference<>();
    private final AtomicReference<byte[]> lastUploadBody = new AtomicReference<>();
    private final AtomicReference<String> lastCreateBody = new AtomicReference<>();

    // stub controls
    private volatile int stubListStatus = 200;
    private volatile String stubListBody = "{\"folders\":[]}";
    private volatile int stubCreateStatus = 200;
    private volatile boolean stubCreateIncrements = false;
    private volatile int stubIssueStatus = 200;
    private volatile String stubIssueBody = null; // null -> default upload_url to local stub
    private volatile int stubUploadStatus = 201;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        base = "http://127.0.0.1:" + server.getAddress().getPort();

        server.createContext("/v1/drive/folders", exchange -> {
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                listHits.incrementAndGet();
                respond(exchange, stubListStatus, "application/json", stubListBody.getBytes(StandardCharsets.UTF_8));
            } else {
                createHits.incrementAndGet();
                lastCreateBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String folderId = stubCreateIncrements ? "f-created-" + createHits.get() : "f-new";
                respond(exchange, stubCreateStatus, "application/json",
                        ("{\"folder_id\":\"" + folderId + "\"}").getBytes(StandardCharsets.UTF_8));
            }
        });
        server.createContext("/v1/drive/files", exchange -> {
            issueHits.incrementAndGet();
            lastAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String body = stubIssueBody != null ? stubIssueBody : "{\"upload_url\":\"" + base + "/upload/token-1\"}";
            respond(exchange, stubIssueStatus, "application/json", body.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/upload/", exchange -> {
            uploadHits.incrementAndGet();
            lastUploadContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            lastUploadBody.set(exchange.getRequestBody().readAllBytes());
            respond(exchange, stubUploadStatus, "application/json", "{\"result\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        });
        server.start();

        properties = new BackupProperties();
        properties.setNaverMyboxBaseUrl(base);
        properties.setAllowLocalUrls(true); // local HttpServer stub
        client = new HttpNaverMyboxApiClient(
                new HttpClientConfig().externalApiHttpClient(), properties, new ObjectMapper());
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
    void ensureMonthlyFolderFindsExistingFolderAndCachesItPerTarget() {
        stubListBody = "{\"folders\":[{\"folder_id\":\"f-2026-05\",\"name\":\"2026-05\"},"
                + "{\"folder_id\":\"f-other\",\"name\":\"2026-04\"}]}";

        String folderId = client.ensureMonthlyFolder(1L, PAT, "root-1", "2026-05");
        assertEquals("f-2026-05", folderId);
        assertEquals("Bearer " + PAT, lastAuthHeader.get());

        // second call for the SAME target is served from the cache (no HTTP)
        String again = client.ensureMonthlyFolder(1L, PAT, "root-1", "2026-05");
        assertEquals("f-2026-05", again);
        assertEquals(1, listHits.get(), "monthly folder must be cached after the first lookup");
    }

    @Test
    void p0_2_twoTargetsSharingRootFolderNeverShareCachedFolder() {
        // C-2 / P0-2: the cache key includes targetId, so target 2 must NOT get
        // target 1's cached folder — it performs its own create call.
        stubListBody = "{\"folders\":[]}"; // nothing exists yet
        stubCreateIncrements = true;       // each create returns a distinct id

        String target1Folder = client.ensureMonthlyFolder(1L, PAT, "root", "2026-05");
        String target2Folder = client.ensureMonthlyFolder(2L, PAT, "root", "2026-05");

        assertNotEquals(target1Folder, target2Folder,
                "same rootFolderId + yearMonth but different targetId must yield different folders");
        assertEquals(2, createHits.get(), "each target creates (and caches) its own folder");
        assertEquals(2, listHits.get());

        // and each target's second call is cached independently
        assertEquals(target1Folder, client.ensureMonthlyFolder(1L, PAT, "root", "2026-05"));
        assertEquals(target2Folder, client.ensureMonthlyFolder(2L, PAT, "root", "2026-05"));
        assertEquals(2, listHits.get());
        assertEquals(2, createHits.get());
    }

    @Test
    void clearCacheForcesRefetch() {
        stubListBody = "{\"folders\":[{\"folder_id\":\"f-2026-05\",\"name\":\"2026-05\"}]}";
        client.ensureMonthlyFolder(1L, PAT, "root-1", "2026-05");
        assertEquals(1, listHits.get());
        client.clearCache();
        client.ensureMonthlyFolder(1L, PAT, "root-1", "2026-05");
        assertEquals(2, listHits.get(), "clearCache() must force a fresh lookup");
    }

    @Test
    void upload404InvalidatesTheCachedMonthlyFolder() throws IOException {
        stubListBody = "{\"folders\":[]}";
        String folderId = client.ensureMonthlyFolder(9L, PAT, "root-9", "2026-06");
        assertEquals(1, listHits.get());
        // cached: no new HTTP
        client.ensureMonthlyFolder(9L, PAT, "root-9", "2026-06");
        assertEquals(1, listHits.get());

        Path file = tempDir.resolve("p.jpg");
        Files.write(file, new byte[] {1, 2, 3});
        stubUploadStatus = 404; // folder vanished server-side
        assertThrows(DeliveryException.class, () -> client.uploadFile(PAT, folderId, file, "p.jpg"));

        // after the 404 invalidation the next ensureMonthlyFolder hits the API again
        client.ensureMonthlyFolder(9L, PAT, "root-9", "2026-06");
        assertEquals(2, listHits.get(), "404 on upload must invalidate the cached folder key");
    }

    @Test
    void ensureMonthlyFolderCreatesFolderWhenMissing() {
        stubListBody = "{\"folders\":[]}";

        String folderId = client.ensureMonthlyFolder(1L, PAT, "root-1", "2026-05");
        assertEquals("f-new", folderId);
        assertEquals(1, listHits.get());
        assertEquals(1, createHits.get());
        assertTrue(lastCreateBody.get().contains("\"name\":\"2026-05\""));
        assertTrue(lastCreateBody.get().contains("\"parent_id\":\"root-1\""));
        assertFalse(lastCreateBody.get().contains(PAT), "PAT must never appear in request bodies we log");
    }

    @Test
    void uploadFileIssuesUploadUrlThenUploadsMultipartFiledata() throws IOException {
        Path file = tempDir.resolve("photo.jpg");
        byte[] content = "jpeg-content-abcdef".getBytes(StandardCharsets.UTF_8);
        Files.write(file, content);

        client.uploadFile(PAT, "f-2026-05", file, "photo.jpg");

        assertEquals(1, issueHits.get(), "one uploadUrl must be issued via POST /v1/drive/files");
        assertEquals(1, uploadHits.get(), "one multipart upload to the one-time uploadUrl");
        assertTrue(lastUploadContentType.get().startsWith("multipart/form-data; boundary="),
                "upload must be multipart/form-data");
        String body = new String(lastUploadBody.get(), StandardCharsets.UTF_8);
        assertTrue(body.contains("name=\"Filedata\""), "the multipart field must be Filedata (SPEC.md 5.2)");
        assertTrue(body.contains("filename=\"photo.jpg\""));
        assertTrue(body.contains("jpeg-content-abcdef"), "the file bytes must be in the multipart body");
        assertTrue(body.trim().endsWith("--"), "multipart body must be closed with the boundary");
    }

    @Test
    void videoUploadUsesVideoPartContentTypeInMultipart() throws IOException {
        Path mp4 = tempDir.resolve("clip.mp4");
        byte[] content = "mp4-video-bytes".getBytes(StandardCharsets.UTF_8);
        Files.write(mp4, content);

        client.uploadFile(PAT, "f-2026-05", mp4, "clip.mp4");

        assertEquals(1, uploadHits.get());
        assertTrue(lastUploadContentType.get().startsWith("multipart/form-data; boundary="));
        String body = new String(lastUploadBody.get(), StandardCharsets.UTF_8);
        assertTrue(body.contains("filename=\"clip.mp4\""));
        assertTrue(body.contains("Content-Type: video/mp4"),
                "the Filedata part of a .mp4 video must carry video/mp4, not octet-stream");
        assertTrue(body.contains("mp4-video-bytes"));

        // a photo keeps the octet-stream part type
        Path jpg = tempDir.resolve("photo.jpg");
        Files.write(jpg, new byte[] {1});
        client.uploadFile(PAT, "f-2026-05", jpg, "photo.jpg");
        String body2 = new String(lastUploadBody.get(), StandardCharsets.UTF_8);
        assertTrue(body2.contains("Content-Type: application/octet-stream"),
                "non-video files keep the octet-stream part type");
    }

    @Test
    void uploadUrlIsGuardedAgainstSsrf() throws IOException {
        Path file = tempDir.resolve("p.jpg");
        Files.write(file, new byte[] {1});
        // API returns an upload_url pointing at the metadata service
        stubIssueBody = "{\"upload_url\":\"http://169.254.169.254/upload\"}";

        properties.setAllowLocalUrls(false); // production default
        HttpNaverMyboxApiClient guarded = new HttpNaverMyboxApiClient(
                new HttpClientConfig().externalApiHttpClient(), properties, new ObjectMapper());
        // note: the base URL itself is local, but only the upload URL is guarded here
        int uploadsBefore = uploadHits.get();
        DeliveryException e = assertThrows(DeliveryException.class,
                () -> guarded.uploadFile(PAT, "f", file, "p.jpg"));
        assertEquals(ErrorCategory.RETRYABLE, e.category());
        assertFalse(e.getMessage().contains("169.254.169.254"), "blocked upload URL must not be echoed");
        assertEquals(uploadsBefore, uploadHits.get(), "no request must be sent to the blocked upload URL");
    }

    @Test
    void errorMappingAuthQuotaRetryableAndPatNeverLeaks() throws IOException {
        Path file = tempDir.resolve("p.jpg");
        Files.write(file, new byte[] {1, 2, 3});

        // folder-list endpoint failures: 401 / 403 -> AUTH_FAILED
        for (int status : new int[] {401, 403}) {
            stubListStatus = status;
            stubListBody = "{}";
            DeliveryException e = assertThrows(DeliveryException.class,
                    () -> client.ensureMonthlyFolder(7L, PAT, "root-x", "2030-01"),
                    "status " + status);
            assertEquals(ErrorCategory.AUTH_FAILED, e.category());
            assertFalse(e.getMessage().contains(PAT));
        }
        // 507 -> QUOTA_FULL
        stubListStatus = 507;
        DeliveryException quota = assertThrows(DeliveryException.class,
                () -> client.ensureMonthlyFolder(7L, PAT, "root-x", "2030-01"));
        assertEquals(ErrorCategory.QUOTA_FULL, quota.category());
        assertFalse(quota.getMessage().contains(PAT));
        // quota-full indicated by the response body as well
        stubListStatus = 400;
        stubListBody = "{\"error\":\"quota exceeded\"}";
        DeliveryException quotaBody = assertThrows(DeliveryException.class,
                () -> client.ensureMonthlyFolder(7L, PAT, "root-x", "2030-01"));
        assertEquals(ErrorCategory.QUOTA_FULL, quotaBody.category());
        assertFalse(quotaBody.getMessage().contains(PAT));
        // 429 / 5xx -> RETRYABLE
        for (int status : new int[] {429, 500, 503}) {
            stubListStatus = status;
            stubListBody = "{}";
            DeliveryException e = assertThrows(DeliveryException.class,
                    () -> client.ensureMonthlyFolder(7L, PAT, "root-x", "2030-01"));
            assertEquals(ErrorCategory.RETRYABLE, e.category(), "status " + status);
            assertFalse(e.getMessage().contains(PAT));
        }
        stubListStatus = 200;
        // upload endpoint failures map the same way
        stubIssueStatus = 401;
        DeliveryException uploadAuth = assertThrows(DeliveryException.class,
                () -> client.uploadFile(PAT, "f", file, "p.jpg"));
        assertEquals(ErrorCategory.AUTH_FAILED, uploadAuth.category());
        assertFalse(uploadAuth.getMessage().contains(PAT));
        stubIssueStatus = 200;
        stubUploadStatus = 507;
        DeliveryException uploadQuota = assertThrows(DeliveryException.class,
                () -> client.uploadFile(PAT, "f", file, "p.jpg"));
        assertEquals(ErrorCategory.QUOTA_FULL, uploadQuota.category());
        assertFalse(uploadQuota.getMessage().contains(PAT));
    }

    @Test
    void networkErrorIsRetryableAndPatFree() throws IOException {
        int deadPort = server.getAddress().getPort();
        server.stop(0); // nothing listens on this port anymore
        BackupProperties deadProps = new BackupProperties();
        deadProps.setNaverMyboxBaseUrl("http://127.0.0.1:" + deadPort);
        deadProps.setAllowLocalUrls(true);
        HttpNaverMyboxApiClient deadClient = new HttpNaverMyboxApiClient(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build(),
                deadProps, new ObjectMapper());
        DeliveryException e = assertThrows(DeliveryException.class,
                () -> deadClient.ensureMonthlyFolder(1L, PAT, "root", "2026-05"));
        assertEquals(ErrorCategory.RETRYABLE, e.category());
        assertFalse(e.getMessage().contains(PAT));
    }
}
