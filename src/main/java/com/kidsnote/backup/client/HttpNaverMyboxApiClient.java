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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@link HttpClient}-based {@link NaverMyboxApiClient} using the injected
 * {@code externalApiHttpClient} ({@code Redirect.NEVER}, no cookies).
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
 * 429/5xx/network/other -> RETRYABLE.</p>
 */
@Component
public class HttpNaverMyboxApiClient implements NaverMyboxApiClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient httpClient;
    private final String baseUrl;

    /** Cache key is rootFolderId + ":" + yearMonth — the PAT is NEVER part of it. */
    private final Map<String, String> monthlyFolderCache = new ConcurrentHashMap<>();

    public HttpNaverMyboxApiClient(
            @Qualifier("externalApiHttpClient") HttpClient externalApiHttpClient,
            BackupProperties properties) {
        this.httpClient = externalApiHttpClient;
        String configured = properties.getNaverMyboxBaseUrl();
        this.baseUrl = configured.endsWith("/")
                ? configured.substring(0, configured.length() - 1)
                : configured;
    }

    @Override
    public String ensureMonthlyFolder(String pat, String rootFolderId, String yearMonth) {
        String cacheKey = rootFolderId + ":" + yearMonth;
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
                            monthlyFolderCache.put(cacheKey, folderId);
                            return folderId;
                        }
                    }
                }
            }
        } else {
            throw mapError(listResponse.statusCode(), listResponse.body());
        }

        // 2) create the monthly folder
        ObjectNode createBody = MAPPER.createObjectNode();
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
        monthlyFolderCache.put(cacheKey, folderId);
        return folderId;
    }

    @Override
    public void uploadFile(String pat, String folderId, Path file, String fileName) {
        // 1) request a one-time upload URL
        ObjectNode requestBody = MAPPER.createObjectNode();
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
        String boundary = "----kidsnote-" + UUID.randomUUID().toString().replace("-", "");
        HttpRequest uploadRequest;
        try {
            uploadRequest = HttpRequest.newBuilder(URI.create(uploadUrl))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(multipartPublisher(boundary, sanitizeFileName(fileName), file))
                    .build();
        } catch (IllegalArgumentException e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX upload request could not be built");
        } catch (IOException e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX upload body could not be opened", e);
        }
        HttpResponse<String> uploadResponse = sendRaw(uploadRequest);
        int status = uploadResponse.statusCode();
        if (status != 200 && status != 201) {
            throw mapError(status, uploadResponse.body());
        }
    }

    // ---------- helpers ----------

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
            Thread.currentThread().interrupt();
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX request was interrupted");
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
        // 429, 5xx and everything else: retryable
        return new DeliveryException(ErrorCategory.RETRYABLE,
                "Naver MYBOX request failed (status " + status + ")");
    }

    private static HttpRequest.BodyPublisher multipartPublisher(String boundary, String fileName, Path file)
            throws IOException {
        byte[] prefix = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"Filedata\"; filename=\"" + fileName + "\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        return HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofByteArray(prefix),
                HttpRequest.BodyPublishers.ofFile(file),
                HttpRequest.BodyPublishers.ofByteArray(suffix));
    }

    private static String sanitizeFileName(String fileName) {
        return fileName.replace("\"", "'").replace("\r", "").replace("\n", "");
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static JsonNode parseJson(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (Exception e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX returned malformed JSON");
        }
    }

    private static String writeJson(ObjectNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (Exception e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Naver MYBOX request body could not be serialized");
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child.asText();
    }
}
