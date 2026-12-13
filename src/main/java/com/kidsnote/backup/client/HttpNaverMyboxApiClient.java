package com.kidsnote.backup.client;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import com.kidsnote.backup.channel.DeliveryException;
import com.kidsnote.backup.channel.ErrorCategory;
import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.util.BatchInterruptedException;
import com.kidsnote.backup.util.ContentTypes;
import com.kidsnote.backup.util.UrlSafety;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@link HttpClient}-based {@link NaverMyboxApiClient} using the injected
 * {@code externalApiHttpClient} ({@code Redirect.NEVER}, stateless, no cookies).
 *
 * <p>Monthly folder cache is keyed by {@code targetId + ":" + rootFolderId +
 * ":" + yearMonth} (review C-2): two delivery targets sharing one root folder
 * never share a cached folder id, and the PAT is never part of the key. The
 * cache is capped ({@value #MAX_CACHE_ENTRIES}); when the cap is reached the
 * whole map is cleared (simplest safe eviction for a tiny map), and
 * {@link #clearCache()} is exposed for explicit invalidation. A 404 during
 * upload invalidates the cached entries pointing at that folder.</p>
 *
 * <p>SSRF guard (review H-6): the one-time {@code upload_url} returned by
 * the API is validated by {@link UrlSafety} before any request is issued.</p>
 *
 * <p>JSON contract (stubbed in tests):
 * <ul>
 *   <li>{@code GET /v1/drive/folders?parent_id=..} -> {@code {"folders":[{"folder_id":..,"name":..}]}}</li>
 *   <li>{@code POST /v1/drive/folders} {@code {"parent_id":..,"name":..}} -> {@code {"folder_id":..}}</li>
 *   <li>{@code POST /v1/drive/files} {@code {"folder_id":..,"file_name":..}} -> {@code {"upload_url":..}}</li>
 *   <li>{@code POST {upload_url}} multipart field {@code Filedata} -> 200/201</li>
 * </ul></p>
 *
 * <p>SECURITY (AGENTS.md 1.1): the PAT is only sent as
 * {@code Authorization: Bearer}; it is never logged, never embedded in an
 * exception message, and never used as a cache key. Error mapping:
 * 401/403 -> AUTH_FAILED, 507 or a quota-full body -> QUOTA_FULL,
 * 429/5xx/404/network/other -> RETRYABLE.</p>
 */
@Component
public class HttpNaverMyboxApiClient implements NaverMyboxApiClient {

    /** Upper bound of the in-memory monthly folder cache (review C-2). */
    static final int MAX_CACHE_ENTRIES = 1_000;

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    /** Extended timeout for single-request video/large-file multipart uploads (up to 200 MiB). */
    private static final Duration UPLOAD_TIMEOUT = Duration.ofSeconds(300);

    private final HttpClient httpClient;
    private final String baseUrl;
    private final ObjectMapper objectMapper;
    private final boolean allowLocalUrls;

    /** Cache key is targetId + ":" + rootFolderId + ":" + yearMonth — the PAT is NEVER part of it. */
    private final Map<String, String> monthlyFolderCache = new ConcurrentHashMap<>();

    public HttpNaverMyboxApiClient(
            @Qualifier("externalApiHttpClient") HttpClient externalApiHttpClient,
            BackupProperties properties,
            ObjectMapper objectMapper) {
        this.httpClient = externalApiHttpClient;
        String configured = properties.getNaverMyboxBaseUrl();
        this.baseUrl = configured.endsWith("/")
                ? configured.substring(0, configured.length() - 1)
                : configured;
        this.objectMapper = objectMapper;
        this.allowLocalUrls = properties.isAllowLocalUrls();
    }

    @Override
    public void clearCache() {
        monthlyFolderCache.clear();
    }

    @Override
    public String ensureMonthlyFolder(long targetId, String pat, String rootFolderId, String yearMonth) {
        String cacheKey = targetId + ":" + rootFolderId + ":" + yearMonth;
        String cached = monthlyFolderCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        // 1) list folders below the root
        HttpResponse<String> listResponse = sendJson("GET",
                baseUrl + "/v1/drive/folders?parent_id=" + encode(rootFolderId), pat, null);
        if (listResponse.statusCode() == 200) {
            JsonNode folders = parseJson(listResponse.body()).path("folders");
            if (folders.isArray()) {
                for (JsonNode folder : folders) {
                    String name = textOrNull(folder, "name");
                    if (yearMonth.equals(name)) {
                        String folderId = textOrNull(folder, "folder_id");
                        if (folderId != null && !folderId.isBlank()) {
                            putCache(cacheKey, folderId);
                            return folderId;
                        }
                    }
                }
            }
        } else {
            throw mapError(listResponse.statusCode(), listResponse.body());
        }

        // 2) create the monthly folder
        ObjectNode createBody = objectMapper.createObjectNode();
        createBody.put("parent_id", rootFolderId);
        createBody.put("name", yearMonth);
        HttpResponse<String> createResponse = sendJson("POST",
                baseUrl + "/v1/drive/folders", pat, writeJson(createBody));
        if (createResponse.statusCode() != 200 && createResponse.statusCode() != 201) {
            throw mapError(createResponse.statusCode(), createResponse.body());
        }
        String folderId = textOrNull(parseJson(createResponse.body()), "folder_id");
        if (folderId == null || folderId.isBlank()) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX folder creation returned no folder id");
        }
        putCache(cacheKey, folderId);
        return folderId;
    }

    @Override
    public void uploadFile(String pat, String folderId, Path file, String fileName) {
        // 1) request a one-time upload URL
        ObjectNode requestBody = objectMapper.createObjectNode();
        requestBody.put("folder_id", folderId);
        requestBody.put("file_name", fileName);
        HttpResponse<String> issueResponse = sendJson("POST",
                baseUrl + "/v1/drive/files", pat, writeJson(requestBody));
        if (issueResponse.statusCode() != 200 && issueResponse.statusCode() != 201) {
            throw mapError(issueResponse.statusCode(), issueResponse.body());
        }
        String uploadUrl = textOrNull(parseJson(issueResponse.body()), "upload_url");
        if (uploadUrl == null || uploadUrl.isBlank()) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX did not return an upload URL");
        }

        // 2) multipart/form-data upload with the Filedata field (SPEC.md 5.2)
        URI uploadUri;
        try {
            uploadUri = URI.create(uploadUrl);
            UrlSafety.requireAllowed(uploadUri, allowLocalUrls); // H-6 SSRF guard on the API-supplied URL
        } catch (IllegalArgumentException e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, e.getMessage());
        }
        String boundary = "----kidsnote-" + UUID.randomUUID().toString().replace("-", "");
        // Video files (.mp4/.mov/...) are sent with a video/* part Content-Type;
        // everything else stays application/octet-stream.
        String partContentType = ContentTypes.forFileName(fileName);
        HttpRequest uploadRequest;
        try {
            uploadRequest = HttpRequest.newBuilder(uploadUri)
                    .timeout(UPLOAD_TIMEOUT)
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(multipartPublisher(boundary, sanitizeFileName(fileName), file, partContentType))
                    .build();
        } catch (IllegalArgumentException e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX upload request could not be built");
        } catch (IOException e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX upload body could not be opened", e);
        }
        HttpResponse<String> uploadResponse = sendRaw(uploadRequest);
        int status = uploadResponse.statusCode();
        if (status == 404) {
            // The cached monthly folder no longer exists server-side: invalidate it (C-2).
            monthlyFolderCache.entrySet().removeIf(entry -> entry.getValue().equals(folderId));
        }
        if (status != 200 && status != 201) {
            throw mapError(status, uploadResponse.body());
        }
    }

    // ---------- helpers ----------

    private void putCache(String key, String folderId) {
        if (monthlyFolderCache.size() >= MAX_CACHE_ENTRIES) {
            // Simple safe eviction for a tiny map: drop everything and rebuild lazily.
            monthlyFolderCache.clear();
        }
        monthlyFolderCache.put(key, folderId);
    }

    private HttpResponse<String> sendJson(String method, String url, String pat, String jsonBody) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + pat)
                .header("Accept", "application/json");
        if (jsonBody != null) {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return sendRaw(builder.build());
    }

    private HttpResponse<String> sendRaw(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            // H-5: restore the flag and abort the batch immediately.
            Thread.currentThread().interrupt();
            throw new BatchInterruptedException();
        } catch (IOException e) {
            // Do NOT propagate the cause: IOExceptions can embed the (signed) request URI.
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX request failed (network error)");
        }
    }

    /** Maps an HTTP failure to a categorized DeliveryException with a static, PAT-free message. */
    private static DeliveryException mapError(int status, String body) {
        if (status == 401 || status == 403) {
            return new DeliveryException(ErrorCategory.AUTH_FAILED,
                    "Naver MYBOX authentication failed (status " + status + ")");
        }
        if (status == 507 || (body != null && body.toLowerCase(Locale.ROOT).contains("quota"))) {
            return new DeliveryException(ErrorCategory.QUOTA_FULL,
                    "Naver MYBOX storage quota is full (status " + status + ")");
        }
        // 429, 5xx, 404 and everything else: retryable
        return new DeliveryException(ErrorCategory.RETRYABLE,
                "Naver MYBOX request failed (status " + status + ")");
    }

    private static HttpRequest.BodyPublisher multipartPublisher(String boundary, String fileName, Path file,
            String partContentType) throws IOException {
        byte[] prefix = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"Filedata\"; filename=\"" + fileName + "\"\r\n"
                + "Content-Type: " + partContentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        return HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofByteArray(prefix),
                HttpRequest.BodyPublishers.ofFile(file),
                HttpRequest.BodyPublishers.ofByteArray(suffix));
    }

    /** Multipart header injection defense (L-12): strip quotes, CR/LF and control chars from the filename. */
    private static String sanitizeFileName(String fileName) {
        return fileName.replace("\"", "'").replaceAll("\\p{Cntrl}", "");
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private JsonNode parseJson(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX returned malformed JSON");
        }
    }

    private String writeJson(ObjectNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX request body could not be serialized");
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child.asText();
    }
}
