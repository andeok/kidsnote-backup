package com.kidsnote.backup.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
 * Unit tests for {@link HttpOneDriveApiClient} against a LOCAL {@link HttpServer}
 * stub — zero external network calls (login.microsoftonline.com /
 * graph.microsoft.com are never touched): OAuth refresh (form body, secret
 * omission, error mapping, secret non-leakage), simple PUT upload (<= 4 MiB,
 * RFC 3986 path encoding, unsafe-path rejection without any request), upload
 * session (> 4 MiB) with chunked PUTs (Content-Range, NO Authorization header,
 * SSRF guard on the upload URL) and the 401/403/507/429/5xx mapping.
 */
class HttpOneDriveApiClientTest {

    private static final String CLIENT_ID = "od-client-id-123";
    private static final String CLIENT_SECRET = "od-client-secret-456";
    private static final String REFRESH_TOKEN = "od-refresh-token-789";
    private static final String ACCESS_TOKEN = "AT-SECRET-AAA";

    @TempDir
    Path tempDir;

    private HttpServer server;
    private ExecutorService executor;
    private String base;
    private BackupProperties properties;
    private HttpOneDriveApiClient client;

    private final AtomicInteger tokenHits = new AtomicInteger();
    private final AtomicInteger contentHits = new AtomicInteger();
    private final AtomicInteger sessionHits = new AtomicInteger();
    private final AtomicInteger chunkHits = new AtomicInteger();
    private final AtomicReference<String> lastTokenBody = new AtomicReference<>();
    private final AtomicReference<String> lastTokenContentType = new AtomicReference<>();
    private final AtomicReference<String> lastContentAuth = new AtomicReference<>();
    private final AtomicReference<String> lastContentContentType = new AtomicReference<>();
    private final AtomicReference<byte[]> lastContentBody = new AtomicReference<>();
    private final AtomicReference<String> lastContentRawPath = new AtomicReference<>();
    private final AtomicReference<String> lastSessionBody = new AtomicReference<>();
    private final AtomicReference<String> lastSessionAuth = new AtomicReference<>();
    private final List<String> chunkRanges = new ArrayList<>();
    private final List<String> chunkAuths = new ArrayList<>();
    private final List<String> chunkContentTypes = new ArrayList<>();
    private final List<byte[]> chunkBodies = new ArrayList<>();

    // stub controls
    private volatile int stubTokenStatus = 200;
    private volatile String stubTokenBody =
            "{\"access_token\":\"" + ACCESS_TOKEN + "\",\"token_type\":\"Bearer\",\"expires_in\":3600,"
                    + "\"refresh_token\":\"RT-ROTATED-1\"}";
    private volatile int stubContentStatus = 201;
    private volatile int stubSessionStatus = 200;
    private volatile String stubSessionUploadUrl = null; // null -> local stub URL
    private volatile int[] stubChunkStatuses = {202, 201};

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        base = "http://127.0.0.1:" + server.getAddress().getPort();

        server.createContext("/token", exchange -> {
            tokenHits.incrementAndGet();
            lastTokenBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            lastTokenContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            respond(exchange, stubTokenStatus, "application/json", stubTokenBody.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/v1.0/", exchange -> {
            String rawPath = exchange.getRequestURI().getRawPath();
            if (rawPath.endsWith(":/content") && "PUT".equalsIgnoreCase(exchange.getRequestMethod())) {
                contentHits.incrementAndGet();
                lastContentRawPath.set(rawPath);
                lastContentAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                lastContentContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                lastContentBody.set(exchange.getRequestBody().readAllBytes());
                respond(exchange, stubContentStatus, "application/json", "{\"id\":\"item-1\"}".getBytes(StandardCharsets.UTF_8));
            } else if (rawPath.endsWith(":/createUploadSession") && "POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sessionHits.incrementAndGet();
                lastSessionAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                lastSessionBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String uploadUrl = stubSessionUploadUrl != null ? stubSessionUploadUrl : base + "/upload-session/abc";
                String body = "{\"uploadUrl\":\"" + uploadUrl + "\"}";
                respond(exchange, stubSessionStatus, "application/json", body.getBytes(StandardCharsets.UTF_8));
            } else {
                respond(exchange, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.createContext("/upload-session/", exchange -> {
            int index = chunkHits.getAndIncrement();
            chunkRanges.add(exchange.getRequestHeaders().getFirst("Content-Range"));
            chunkAuths.add(exchange.getRequestHeaders().getFirst("Authorization"));
            chunkContentTypes.add(exchange.getRequestHeaders().getFirst("Content-Type"));
            chunkBodies.add(exchange.getRequestBody().readAllBytes());
            int status = index < stubChunkStatuses.length ? stubChunkStatuses[index] : 201;
            respond(exchange, status, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
        });
        server.start();

        properties = new BackupProperties();
        properties.setOnedriveOauthTokenUrl(base + "/token");
        properties.setOnedriveGraphBaseUrl(base + "/v1.0");
        properties.setAllowLocalUrls(true); // local HttpServer stub
        client = new HttpOneDriveApiClient(
                new HttpClientConfig().cdnDownloadHttpClient(), properties, new ObjectMapper(),
                HttpOneDriveApiClient.SIMPLE_UPLOAD_MAX_BYTES, HttpOneDriveApiClient.UPLOAD_CHUNK_BYTES);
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

    private HttpOneDriveApiClient smallClient(long threshold, long chunkBytes) {
        return new HttpOneDriveApiClient(
                new HttpClientConfig().cdnDownloadHttpClient(), properties, new ObjectMapper(),
                threshold, chunkBytes);
    }

    // ---------- OAuth refresh ----------

    @Test
    void refreshAccessTokenPostsFormUrlEncodedBodyAndParsesTokenSet() {
        OneDriveToken token = client.refreshAccessToken(CLIENT_ID, CLIENT_SECRET, REFRESH_TOKEN);

        assertEquals(1, tokenHits.get());
        assertEquals(ACCESS_TOKEN, token.accessToken());
        assertEquals("RT-ROTATED-1", token.rotatedRefreshToken());
        assertTrue(token.expiresAt().isAfter(Instant.now().plusSeconds(3500)),
                "expiresAt must be computed from expires_in=3600");
        // form-urlencoded body (URLEncoder: space -> '+')
        String body = lastTokenBody.get();
        assertTrue(body.contains("grant_type=refresh_token"), body);
        assertTrue(body.contains("scope=Files.ReadWrite+offline_access"), body);
        assertTrue(body.contains("client_id=" + CLIENT_ID), body);
        assertTrue(body.contains("refresh_token=" + REFRESH_TOKEN), body);
        assertTrue(body.contains("client_secret=" + CLIENT_SECRET), body);
        assertTrue(lastTokenContentType.get().startsWith("application/x-www-form-urlencoded"),
                lastTokenContentType.get());
    }

    @Test
    void refreshAccessTokenOmitsClientSecretWhenBlank() {
        client.refreshAccessToken(CLIENT_ID, "   ", REFRESH_TOKEN);
        assertFalse(lastTokenBody.get().contains("client_secret"),
                "a blank client secret must not be sent (public client)");

        client.refreshAccessToken(CLIENT_ID, null, REFRESH_TOKEN);
        assertFalse(lastTokenBody.get().contains("client_secret"));
    }

    @Test
    void refreshAccessTokenWithoutRotatedRefreshTokenReturnsNull() {
        stubTokenBody = "{\"access_token\":\"" + ACCESS_TOKEN + "\",\"expires_in\":60}";
        OneDriveToken token = client.refreshAccessToken(CLIENT_ID, CLIENT_SECRET, REFRESH_TOKEN);
        assertNull(token.rotatedRefreshToken());
    }

    @Test
    void refreshTokenErrorsMapToCategoriesAndNeverLeakSecrets() {
        for (int status : new int[] {400, 401, 403}) {
            stubTokenStatus = status;
            stubTokenBody = "{\"error\":\"invalid_grant\"}";
            DeliveryException e = assertThrows(DeliveryException.class,
                    () -> client.refreshAccessToken(CLIENT_ID, CLIENT_SECRET, REFRESH_TOKEN), "status " + status);
            assertEquals(ErrorCategory.AUTH_FAILED, e.category(), "status " + status);
            assertSecretFree(e);
        }
        for (int status : new int[] {429, 500, 503}) {
            stubTokenStatus = status;
            stubTokenBody = "{}";
            DeliveryException e = assertThrows(DeliveryException.class,
                    () -> client.refreshAccessToken(CLIENT_ID, CLIENT_SECRET, REFRESH_TOKEN), "status " + status);
            assertEquals(ErrorCategory.RETRYABLE, e.category(), "status " + status);
            assertSecretFree(e);
        }
    }

    @Test
    void networkErrorOnRefreshIsRetryableAndSecretFree() throws IOException {
        int deadPort = server.getAddress().getPort();
        server.stop(0); // nothing listens anymore
        BackupProperties deadProps = new BackupProperties();
        deadProps.setOnedriveOauthTokenUrl("http://127.0.0.1:" + deadPort + "/token");
        deadProps.setOnedriveGraphBaseUrl(base + "/v1.0");
        deadProps.setAllowLocalUrls(true);
        HttpOneDriveApiClient deadClient = new HttpOneDriveApiClient(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build(),
                deadProps, new ObjectMapper());
        DeliveryException e = assertThrows(DeliveryException.class,
                () -> deadClient.refreshAccessToken(CLIENT_ID, CLIENT_SECRET, REFRESH_TOKEN));
        assertEquals(ErrorCategory.RETRYABLE, e.category());
        assertSecretFree(e);
    }

    @Test
    void oneDriveTokenToStringMasksEveryToken() {
        OneDriveToken token = new OneDriveToken("AT-ULTRA-SECRET", Instant.parse("2030-01-01T00:00:00Z"),
                "RT-ULTRA-SECRET");
        String rendered = token.toString();
        assertFalse(rendered.contains("AT-ULTRA-SECRET"), rendered);
        assertFalse(rendered.contains("RT-ULTRA-SECRET"), rendered);
        assertTrue(rendered.contains("accessToken=***"), rendered);
        assertTrue(rendered.contains("rotatedRefreshToken=***"), rendered);
    }

    // ---------- simple upload (<= 4 MiB) ----------

    @Test
    void smallFileUsesSingleStreamingPutWithBearerAndOctetStream() throws IOException {
        Path file = tempDir.resolve("photo.jpg");
        byte[] content = "jpeg-bytes-0123456789".getBytes(StandardCharsets.UTF_8);
        Files.write(file, content);

        client.uploadFile(ACCESS_TOKEN, "Kidsnote/2026-05", "photo.jpg", file);

        assertEquals(1, contentHits.get(), "small file must use exactly one PUT .../content");
        assertEquals(0, sessionHits.get(), "no upload session for a small file");
        assertEquals(0, chunkHits.get());
        assertEquals("/v1.0/me/drive/root:/Kidsnote/2026-05/photo.jpg:/content", lastContentRawPath.get());
        assertEquals("Bearer " + ACCESS_TOKEN, lastContentAuth.get());
        assertEquals("application/octet-stream", lastContentContentType.get());
        assertEquals(content.length, lastContentBody.get().length, "the whole file must be streamed");
        assertTrue(new String(lastContentBody.get(), StandardCharsets.UTF_8).contains("jpeg-bytes-0123456789"));
    }

    @Test
    void videoFilesAreUploadedWithVideoContentTypeWhilePhotosKeepOctetStream() throws IOException {
        // simple PUT path (<= 4 MiB): .mp4 / .mov get a video/* Content-Type
        Path mp4 = tempDir.resolve("clip.mp4");
        Files.write(mp4, "fake-mp4-bytes".getBytes(StandardCharsets.UTF_8));
        client.uploadFile(ACCESS_TOKEN, "Kidsnote/2026-05", "clip.mp4", mp4);
        assertEquals(1, contentHits.get());
        assertEquals("video/mp4", lastContentContentType.get(), ".mp4 -> video/mp4");
        assertEquals("Bearer " + ACCESS_TOKEN, lastContentAuth.get());

        Path mov = tempDir.resolve("clip.mov");
        Files.write(mov, new byte[] {1});
        client.uploadFile(ACCESS_TOKEN, "Kidsnote/2026-05", "clip.mov", mov);
        assertEquals("video/quicktime", lastContentContentType.get(), ".mov -> video/quicktime");

        Path jpg = tempDir.resolve("photo.jpg");
        Files.write(jpg, new byte[] {1});
        client.uploadFile(ACCESS_TOKEN, "Kidsnote/2026-05", "photo.jpg", jpg);
        assertEquals("application/octet-stream", lastContentContentType.get(),
                "non-video files keep the octet-stream default");

        // upload-session path (> threshold): chunk PUTs carry the video type too
        HttpOneDriveApiClient small = smallClient(4, 10);
        int contentHitsBefore = contentHits.get();
        int sessionHitsBefore = sessionHits.get();
        chunkHits.set(0);
        chunkContentTypes.clear();
        chunkRanges.clear();
        stubChunkStatuses = new int[] {202, 202, 201}; // 25 bytes in 10-byte chunks = 3 chunks
        Path bigVideo = tempDir.resolve("big-video.m4v");
        Files.write(bigVideo, new byte[25]);
        small.uploadFile(ACCESS_TOKEN, "Kidsnote/2026-06", "big-video.m4v", bigVideo);
        assertEquals(contentHitsBefore, contentHits.get(), "session path must not use the simple PUT");
        assertEquals(sessionHitsBefore + 1, sessionHits.get());
        assertEquals(3, chunkHits.get());
        assertTrue(chunkContentTypes.stream().allMatch("video/mp4"::equals),
                ".m4v chunk PUTs must carry video/mp4: " + chunkContentTypes);
    }

    @Test
    void exactlyFourMiBStillUsesTheSimplePut() throws IOException {
        assertEquals(4_194_304L, HttpOneDriveApiClient.SIMPLE_UPLOAD_MAX_BYTES);
        Path file = tempDir.resolve("exact.jpg");
        Files.write(file, new byte[(int) HttpOneDriveApiClient.SIMPLE_UPLOAD_MAX_BYTES]);
        client.uploadFile(ACCESS_TOKEN, "Kidsnote", "exact.jpg", file);
        assertEquals(1, contentHits.get());
        assertEquals(0, sessionHits.get(), "4 MiB exactly is still a simple upload");
    }

    @Test
    void remotePathIsRfc3986Encoded() throws IOException {
        Path file = tempDir.resolve("p.jpg");
        Files.write(file, new byte[] {1});

        client.uploadFile(ACCESS_TOKEN, "My Folder/하위 폴더", "내 사진.jpg", file);

        String raw = lastContentRawPath.get();
        assertTrue(raw.startsWith("/v1.0/me/drive/root:/My%20Folder/"), raw);
        assertFalse(raw.contains("+"), "space must be %20, not '+' (RFC 3986 path encoding): " + raw);
        assertTrue(raw.contains("%ED%95%98%EC%9C%84"), "non-ASCII must be percent-encoded: " + raw);
        assertTrue(raw.endsWith(":/content"), raw);
    }

    @Test
    void unsafeRemotePathsAreRejectedBeforeAnyRequestIsSent() throws IOException {
        Path file = tempDir.resolve("p.jpg");
        Files.write(file, new byte[] {1});

        String[] evilFolders = {"../etc", "a/../b", "..", ".", "a\\b", "a\nb", "/abs", "a\0b", ""};
        for (String evil : evilFolders) {
            DeliveryException e = assertThrows(DeliveryException.class,
                    () -> client.uploadFile(ACCESS_TOKEN, evil, "p.jpg", file), "folder=" + evil);
            assertEquals(ErrorCategory.RETRYABLE, e.category());
            assertFalse(e.getMessage().contains(evil) && evil.contains("\0"), "no echo of raw input");
        }
        String[] evilNames = {"../p.jpg", "a/b.jpg", "a\\b.jpg", "a\nb.jpg", "", "..", "."};
        for (String evil : evilNames) {
            assertThrows(DeliveryException.class,
                    () -> client.uploadFile(ACCESS_TOKEN, "Kidsnote", evil, file), "name=" + evil);
        }
        assertEquals(0, contentHits.get(), "not a single request may be sent for unsafe paths");
        assertEquals(0, sessionHits.get());
        assertEquals(0, chunkHits.get());
    }

    // ---------- upload session (> 4 MiB) ----------

    @Test
    void largeFileUsesUploadSessionWithChunkedPutsAndNoAuthorizationHeader() throws IOException {
        assertEquals(3_276_800L, HttpOneDriveApiClient.UPLOAD_CHUNK_BYTES, "320 KiB * 10");
        // small injected threshold/chunk so the test needs no multi-MiB file
        HttpOneDriveApiClient small = smallClient(4, 10);
        Path file = tempDir.resolve("big.bin");
        byte[] content = new byte[25];
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ('a' + i);
        }
        Files.write(file, content);
        stubChunkStatuses = new int[] {202, 202, 201};

        small.uploadFile(ACCESS_TOKEN, "Kidsnote/2026-06", "big.bin", file);

        // 1) upload session created with conflictBehavior=replace and the bearer token
        assertEquals(1, sessionHits.get());
        assertEquals(0, contentHits.get(), "large file must NOT use the simple PUT");
        assertEquals("Bearer " + ACCESS_TOKEN, lastSessionAuth.get());
        assertTrue(lastSessionBody.get().contains("\"@microsoft.graph.conflictBehavior\":\"replace\""),
                lastSessionBody.get());
        assertTrue(lastContentRawPath.get() == null); // untouched

        // 2) three chunks with Content-Range and NO Authorization header (Graph spec)
        assertEquals(3, chunkHits.get());
        assertEquals(List.of("bytes 0-9/25", "bytes 10-19/25", "bytes 20-24/25"), chunkRanges);
        for (String auth : chunkAuths) {
            assertNull(auth, "chunk PUTs must NOT carry an Authorization header");
        }
        assertEquals(10, chunkBodies.get(0).length);
        assertEquals(10, chunkBodies.get(1).length);
        assertEquals(5, chunkBodies.get(2).length);
        assertEquals('a', chunkBodies.get(0)[0]);
        assertEquals('k', chunkBodies.get(1)[0]); // 'a'+10
        assertEquals('u', chunkBodies.get(2)[0]); // 'a'+20
    }

    @Test
    void realFourMiBBoundaryUsesSessionWithRealChunkSize() throws IOException {
        Path file = tempDir.resolve("over.jpg");
        Files.write(file, new byte[(int) HttpOneDriveApiClient.SIMPLE_UPLOAD_MAX_BYTES + 1]); // 4,194,305
        stubChunkStatuses = new int[] {202, 201};

        client.uploadFile(ACCESS_TOKEN, "Kidsnote", "over.jpg", file);

        assertEquals(0, contentHits.get());
        assertEquals(1, sessionHits.get());
        assertEquals(2, chunkHits.get(), "4,194,305 bytes in 3,276,800-byte chunks = 2 chunks");
        assertEquals("bytes 0-3276799/4194305", chunkRanges.get(0));
        assertEquals("bytes 3276800-4194304/4194305", chunkRanges.get(1));
    }

    @Test
    void malformedUploadUrlRaisesStaticMessageAndNeverLeaksTheRawUrl() throws IOException {
        HttpOneDriveApiClient small = smallClient(1, 10);
        Path big = tempDir.resolve("big.bin");
        Files.write(big, new byte[10]);

        // a signed URL with a space is rejected by URI.create — its exception
        // text embeds the raw URL, which must NOT leak (M-1)
        stubSessionUploadUrl = "http://exa mple.com/upload?sig=SECRET-SIG-999";
        int chunksBefore = chunkHits.get();
        DeliveryException e = assertThrows(DeliveryException.class,
                () -> small.uploadFile(ACCESS_TOKEN, "Kidsnote", "big.bin", big));
        assertEquals(ErrorCategory.RETRYABLE, e.category());
        assertTrue(e.getMessage().contains("invalid upload URL"), e.getMessage());
        assertFalse(e.getMessage().contains("SECRET-SIG-999"), "raw upload URL must never leak: " + e.getMessage());
        assertFalse(e.getMessage().contains("exa mple.com"), e.getMessage());
        assertEquals(chunksBefore, chunkHits.get(), "no chunk request may be sent for a malformed upload URL");

        // a blank upload URL is rejected by the blank check with a static message too
        stubSessionUploadUrl = "   ";
        DeliveryException blank = assertThrows(DeliveryException.class,
                () -> small.uploadFile(ACCESS_TOKEN, "Kidsnote", "big.bin", big));
        assertEquals(ErrorCategory.RETRYABLE, blank.category());
        assertTrue(blank.getMessage().contains("no upload URL"), blank.getMessage());
        assertEquals(chunksBefore, chunkHits.get());
    }

    @Test
    void lastChunkAnswering202WithoutFinalAckThrowsRetryable() throws IOException {
        HttpOneDriveApiClient small = smallClient(1, 10);
        Path big = tempDir.resolve("big.bin");
        Files.write(big, new byte[10]); // exactly one chunk
        // M-2: the ONLY chunk answers 202 (more expected) but the loop ends -> not completed
        chunkHits.set(0);
        stubChunkStatuses = new int[] {202};

        DeliveryException e = assertThrows(DeliveryException.class,
                () -> small.uploadFile(ACCESS_TOKEN, "Kidsnote", "big.bin", big));
        assertEquals(ErrorCategory.RETRYABLE, e.category());
        assertTrue(e.getMessage().contains("did not complete"), e.getMessage());
        assertEquals(1, chunkHits.get());
        assertFalse(e.getMessage().contains(ACCESS_TOKEN));
    }

    @Test
    void uploadSessionUrlIsGuardedAgainstSsrf() throws IOException {
        properties.setAllowLocalUrls(false); // production default
        HttpOneDriveApiClient guarded = new HttpOneDriveApiClient(
                new HttpClientConfig().cdnDownloadHttpClient(), properties, new ObjectMapper(), 4, 10);
        stubSessionUploadUrl = "http://169.254.169.254/upload?x=1";
        Path file = tempDir.resolve("big.bin");
        Files.write(file, new byte[10]);

        int chunksBefore = chunkHits.get();
        DeliveryException e = assertThrows(DeliveryException.class,
                () -> guarded.uploadFile(ACCESS_TOKEN, "Kidsnote", "big.bin", file));
        assertEquals(ErrorCategory.RETRYABLE, e.category());
        assertFalse(e.getMessage().contains("169.254.169.254"), "blocked upload URL must not be echoed");
        assertEquals(chunksBefore, chunkHits.get(), "no request may be sent to the blocked upload URL");
        assertFalse(e.getMessage().contains(ACCESS_TOKEN));
    }

    // ---------- upload error mapping ----------

    @Test
    void uploadErrorsMapToCategoriesAndNeverLeakSecrets() throws IOException {
        Path file = tempDir.resolve("p.jpg");
        Files.write(file, new byte[] {1, 2, 3});

        // simple PUT endpoint failures
        for (int status : new int[] {401, 403}) {
            stubContentStatus = status;
            DeliveryException e = assertThrows(DeliveryException.class,
                    () -> client.uploadFile(ACCESS_TOKEN, "Kidsnote", "p.jpg", file), "status " + status);
            assertEquals(ErrorCategory.AUTH_FAILED, e.category(), "status " + status);
            assertFalse(e.getMessage().contains(ACCESS_TOKEN));
        }
        stubContentStatus = 507;
        DeliveryException quota = assertThrows(DeliveryException.class,
                () -> client.uploadFile(ACCESS_TOKEN, "Kidsnote", "p.jpg", file));
        assertEquals(ErrorCategory.QUOTA_FULL, quota.category());
        assertFalse(quota.getMessage().contains(ACCESS_TOKEN));
        for (int status : new int[] {429, 500, 503}) {
            stubContentStatus = status;
            DeliveryException e = assertThrows(DeliveryException.class,
                    () -> client.uploadFile(ACCESS_TOKEN, "Kidsnote", "p.jpg", file), "status " + status);
            assertEquals(ErrorCategory.RETRYABLE, e.category(), "status " + status);
        }
        stubContentStatus = 201;

        // upload-session endpoint failures (large file path)
        HttpOneDriveApiClient small = smallClient(1, 10);
        Path big = tempDir.resolve("big.bin");
        Files.write(big, new byte[10]);
        stubSessionStatus = 401;
        DeliveryException sessionAuth = assertThrows(DeliveryException.class,
                () -> small.uploadFile(ACCESS_TOKEN, "Kidsnote", "big.bin", big));
        assertEquals(ErrorCategory.AUTH_FAILED, sessionAuth.category());
        assertFalse(sessionAuth.getMessage().contains(ACCESS_TOKEN));
        stubSessionStatus = 200;

        // chunk endpoint failures (reset the chunk counter so the stub status array index restarts at 0)
        chunkHits.set(0);
        stubChunkStatuses = new int[] {507};
        DeliveryException chunkQuota = assertThrows(DeliveryException.class,
                () -> small.uploadFile(ACCESS_TOKEN, "Kidsnote", "big.bin", big));
        assertEquals(ErrorCategory.QUOTA_FULL, chunkQuota.category());
        chunkHits.set(0);
        stubChunkStatuses = new int[] {429};
        DeliveryException chunkRetry = assertThrows(DeliveryException.class,
                () -> small.uploadFile(ACCESS_TOKEN, "Kidsnote", "big.bin", big));
        assertEquals(ErrorCategory.RETRYABLE, chunkRetry.category());
        assertNotNull(chunkRetry.getMessage());
    }

    private void assertSecretFree(DeliveryException e) {
        assertFalse(e.getMessage().contains(CLIENT_ID), e.getMessage());
        assertFalse(e.getMessage().contains(CLIENT_SECRET), e.getMessage());
        assertFalse(e.getMessage().contains(REFRESH_TOKEN), e.getMessage());
        assertFalse(e.getMessage().contains(ACCESS_TOKEN), e.getMessage());
    }
}
