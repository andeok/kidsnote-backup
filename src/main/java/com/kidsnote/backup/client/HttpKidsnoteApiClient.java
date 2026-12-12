package com.kidsnote.backup.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.util.BatchInterruptedException;
import com.kidsnote.backup.util.UrlSafety;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@link HttpClient}-based {@link KidsnoteApiClient} (AGENTS.md 2.2).
 *
 * <p>API calls use the injected {@code kidsnoteApiHttpClient}
 * ({@code Redirect.NEVER}, stateless — no cookie jar, review C-1); the
 * {@code sessionid} cookie is attached to API calls only via an explicit
 * per-request {@code Cookie} header. Image downloads use the injected
 * {@code cdnDownloadHttpClient} which also has NO cookie handler, so no
 * {@code Cookie} header is ever attached to CDN requests.</p>
 *
 * <p>SSRF + size guard (review H-6): every download URL (and every manual
 * redirect hop, max 3) is validated by {@link UrlSafety}; downloads larger
 * than {@code app.backup.max-download-bytes} are aborted and the
 * {@code .part} file is removed.</p>
 *
 * <p>SECURITY (AGENTS.md 1.1): sessionId/childId/image URLs never appear in
 * logs or exception messages — all failures raise exceptions with static,
 * non-sensitive text, and transport causes (which may embed request URIs)
 * are deliberately not propagated. {@link #login(String, String)} uses the
 * credentials only to build the single request body; they are never stored
 * in a field and go out of scope when the method returns. A {@code Set-Cookie}
 * {@code sessionid} in the login response is parsed directly from the response
 * headers and never persisted anywhere.</p>
 *
 * <p>Expected JSON contracts (stubbed in tests):
 * <ul>
 *   <li>login: {@code POST /api/v2/login} (form) -> 200 {@code {"session_id":..,"child_id":..}}
 *       and/or {@code Set-Cookie: sessionid=..}</li>
 *   <li>reports: {@code GET /api/v2/reports?child_id=..} -> 200
 *       {@code {"reports":[{"report_id":..,"created_at":..,"images":[{"image_id":..,"url":..,"original_file_name":..}]}]}}</li>
 * </ul></p>
 */
@Component
public class HttpKidsnoteApiClient implements KidsnoteApiClient {

    private static final Set<Integer> SESSION_EXPIRED_STATUSES = Set.of(301, 302, 303, 307, 308, 401, 403);
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);
    private static final int MAX_REDIRECT_HOPS = 3;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final String LOGIN_PATH = "/api/v2/login";
    private static final String REPORTS_PATH = "/api/v2/reports";

    private final HttpClient apiClient;
    private final HttpClient cdnClient;
    private final String baseUrl;
    private final ObjectMapper objectMapper;
    private final boolean allowLocalUrls;
    private final long maxDownloadBytes;

    public HttpKidsnoteApiClient(
            @Qualifier("kidsnoteApiHttpClient") HttpClient kidsnoteApiHttpClient,
            @Qualifier("cdnDownloadHttpClient") HttpClient cdnDownloadHttpClient,
            BackupProperties properties,
            ObjectMapper objectMapper) {
        this.apiClient = kidsnoteApiHttpClient;
        this.cdnClient = cdnDownloadHttpClient;
        String configured = properties.getKidsnoteBaseUrl();
        this.baseUrl = configured.endsWith("/")
                ? configured.substring(0, configured.length() - 1)
                : configured;
        this.objectMapper = objectMapper;
        this.allowLocalUrls = properties.isAllowLocalUrls();
        this.maxDownloadBytes = properties.getMaxDownloadBytes();
    }

    @Override
    public KidsnoteSession login(String username, String password) {
        // Zero-credential storage (AGENTS.md 1.1): username/password are
        // validated, used ONLY to build this single request body, and are
        // never stored in a field, log or exception. They become GC-eligible
        // as soon as this method returns.
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            // Message deliberately does not echo the input values (M-11).
            throw new IllegalArgumentException("Kidsnote login requires a non-blank username and password");
        }
        String form = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(baseUrl + LOGIN_PATH))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                    .build();
        } catch (IllegalArgumentException e) {
            throw new KidsnoteApiException("Kidsnote login request could not be built");
        }

        HttpResponse<String> response = sendApi(request);
        ensureSessionAlive(response);
        if (response.statusCode() != 200) {
            // 5xx and other non-200 statuses are transport/protocol failures,
            // not session expiries (M-11).
            throw new KidsnoteApiException("Kidsnote login failed with status " + response.statusCode());
        }
        JsonNode root = parseJson(response.body());
        String childId = textOrNull(root, "child_id");
        String sessionId = textOrNull(root, "session_id");
        if (sessionId == null || sessionId.isBlank()) {
            // C-1: parse the sessionid straight from the Set-Cookie response
            // headers; nothing is stored in any cookie jar.
            sessionId = parseSessionIdFromSetCookie(response.headers().allValues("Set-Cookie"));
        }
        if (sessionId == null || sessionId.isBlank() || childId == null || childId.isBlank()) {
            throw new KidsnoteApiException("Kidsnote login response is missing session material");
        }
        return new KidsnoteSession(sessionId, childId);
    }

    @Override
    public List<KidsnoteReportImage> fetchReportImages(String sessionId, String childId) {
        // sessionId/childId are secrets: they appear only in the request, never
        // in logs or exceptions. The stateless client attaches them solely via
        // this explicit Cookie header (C-1).
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(
                            baseUrl + REPORTS_PATH + "?child_id=" + URLEncoder.encode(childId, StandardCharsets.UTF_8)))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Cookie", "sessionid=" + sessionId)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
        } catch (IllegalArgumentException e) {
            throw new KidsnoteApiException("Kidsnote reports request could not be built");
        }

        HttpResponse<String> response = sendApi(request);
        ensureSessionAlive(response);
        if (response.statusCode() != 200) {
            throw new KidsnoteApiException("Kidsnote reports request returned an unexpected status");
        }

        JsonNode root = parseJson(response.body());
        List<KidsnoteReportImage> result = new ArrayList<>();
        JsonNode reports = root.path("reports");
        if (!reports.isArray()) {
            return result;
        }
        for (JsonNode report : reports) {
            String reportId = textOrNull(report, "report_id");
            Instant takenAt = parseInstant(textOrNull(report, "created_at"));
            JsonNode images = report.path("images");
            if (!images.isArray()) {
                continue;
            }
            for (JsonNode image : images) {
                String imageId = textOrNull(image, "image_id");
                String url = textOrNull(image, "url");
                if (imageId == null || imageId.isBlank() || url == null || url.isBlank()) {
                    continue; // skip malformed entries without echoing them
                }
                URI imageUrl;
                try {
                    imageUrl = URI.create(url);
                } catch (IllegalArgumentException e) {
                    continue; // never echo the signed URL
                }
                result.add(new KidsnoteReportImage(
                        reportId, imageId, imageUrl, takenAt, textOrNull(image, "original_file_name")));
            }
        }
        return result;
    }

    @Override
    public void downloadImage(URI imageUrl, Path destination) {
        // cdnDownloadHttpClient has NO CookieHandler and Redirect.NEVER: no
        // Cookie header (in particular no sessionid) can ever be attached
        // (AGENTS.md 2.2), and redirects are followed MANUALLY below so every
        // hop passes the SSRF guard (H-6) — a redirect can never bypass it.
        Path part = destination.resolveSibling(destination.getFileName() + ".part");
        try {
            URI current = imageUrl;
            for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
                requireAllowedUrl(current);
                HttpRequest request = HttpRequest.newBuilder(current)
                        .timeout(REQUEST_TIMEOUT)
                        .GET()
                        .build();
                HttpResponse<InputStream> response =
                        cdnClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                if (REDIRECT_STATUSES.contains(status)) {
                    String location = response.headers().firstValue("Location").orElse(null);
                    closeQuietly(response.body());
                    if (location == null || location.isBlank()) {
                        throw new KidsnoteApiException("Image download redirect is missing a Location header");
                    }
                    current = current.resolve(location);
                    continue;
                }
                if (status != 200) {
                    closeQuietly(response.body());
                    throw new KidsnoteApiException("Image download failed with status " + status);
                }
                Path parent = destination.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                try (InputStream in = response.body()) {
                    copyWithLimit(in, part, maxDownloadBytes);
                }
                // Atomic publish: only a complete download ever reaches the destination.
                Files.move(part, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            }
            throw new KidsnoteApiException("Image download exceeded the redirect limit");
        } catch (KidsnoteApiException | BatchInterruptedException e) {
            deleteQuietly(part);
            throw e;
        } catch (IOException e) {
            deleteQuietly(part);
            throw new KidsnoteApiException("Image download failed");
        } catch (InterruptedException e) {
            // H-5: never swallow an interrupt — restore the flag and abort the batch.
            Thread.currentThread().interrupt();
            deleteQuietly(part);
            throw new BatchInterruptedException();
        } catch (RuntimeException e) {
            deleteQuietly(part);
            throw e;
        }
    }

    // ---------- helpers (all messages static and non-sensitive) ----------

    private void requireAllowedUrl(URI uri) {
        try {
            UrlSafety.requireAllowed(uri, allowLocalUrls);
        } catch (IllegalArgumentException e) {
            throw new KidsnoteApiException(e.getMessage());
        }
    }

    private static void copyWithLimit(InputStream in, Path part, long maxBytes) throws IOException {
        long total = 0;
        try (OutputStream out = Files.newOutputStream(part,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                java.nio.file.StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new KidsnoteApiException("Image download exceeds the configured size limit");
                }
                out.write(buffer, 0, read);
            }
        }
    }

    private HttpResponse<String> sendApi(HttpRequest request) {
        try {
            return apiClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            // H-5: restore the flag and abort immediately.
            Thread.currentThread().interrupt();
            throw new BatchInterruptedException();
        } catch (IOException e) {
            // Do NOT propagate the cause: HttpClient IOExceptions can embed the request URI.
            throw new KidsnoteApiException("Kidsnote API request failed (network error)");
        }
    }

    /**
     * Session-expiry detector (SPEC.md 3.1): redirect statuses, 401/403, or an
     * HTML content type instead of JSON all mean the session is gone. Never
     * followed, never retried automatically.
     */
    private static void ensureSessionAlive(HttpResponse<String> response) {
        int status = response.statusCode();
        if (SESSION_EXPIRED_STATUSES.contains(status)) {
            throw new SessionExpiredException();
        }
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        if (contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
            throw new SessionExpiredException();
        }
    }

    /** Extracts the {@code sessionid} value from raw {@code Set-Cookie} header values without storing it anywhere. */
    private static String parseSessionIdFromSetCookie(List<String> setCookieHeaders) {
        if (setCookieHeaders == null) {
            return null;
        }
        for (String header : setCookieHeaders) {
            if (header == null) {
                continue;
            }
            for (String part : header.split(";")) {
                String trimmed = part.trim();
                if (trimmed.startsWith("sessionid=")) {
                    String value = trimmed.substring("sessionid=".length()).trim();
                    if (!value.isEmpty()) {
                        return value;
                    }
                }
            }
        }
        return null;
    }

    private JsonNode parseJson(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            throw new KidsnoteApiException("Kidsnote API returned malformed JSON");
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child.asText();
    }

    private static Instant parseInstant(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (RuntimeException e) {
            try {
                return Instant.parse(text);
            } catch (RuntimeException e2) {
                return null;
            }
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            if (in != null) {
                in.close();
            }
        } catch (IOException ignored) {
            // best effort
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // best effort
        }
    }
}
