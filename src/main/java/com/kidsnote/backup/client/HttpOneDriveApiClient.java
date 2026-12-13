package com.kidsnote.backup.client;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Autowired;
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
 * {@link HttpClient}-based {@link OneDriveApiClient} for the Microsoft Graph
 * API v1.0 (channel 3-B), using the injected {@code cdnDownloadHttpClient}
 * ({@code Redirect.NEVER}, stateless, no cookies — AGENTS.md 2.2).
 *
 * <p>OAuth: {@code POST {onedriveOauthTokenUrl}} with
 * {@code application/x-www-form-urlencoded} body
 * ({@code grant_type=refresh_token}, {@code scope=Files.ReadWrite offline_access},
 * {@code client_id}, {@code refresh_token}, and {@code client_secret} only when
 * non-blank). 400/401/403 -&gt; AUTH_FAILED, 429/5xx/network -&gt; RETRYABLE.</p>
 *
 * <p>Upload: the remote path ({@code remoteFolderPath}/{@code fileName}) is
 * validated segment-by-segment ({@code ..}, {@code .}, blank segments,
 * backslashes and control characters are rejected) and RFC 3986 encoded
 * ({@code URLEncoder} + {@code +} -&gt; {@code %20}). Files up to 4 MiB
 * (4,194,304 bytes) are uploaded with a single streaming
 * {@code PUT /me/drive/root:/{path}:/content}. Larger files use
 * {@code POST .../createUploadSession} ({@code conflictBehavior=replace}) and
 * are uploaded in 3,276,800-byte (320 KiB * 10) chunks read streaming from the
 * file, each {@code PUT {uploadUrl}} carrying {@code Content-Range} and — per
 * the official Graph spec — NO {@code Authorization} header. The API-supplied
 * {@code uploadUrl} is validated by {@link UrlSafety} (SSRF guard, H-6) before
 * any request is issued.</p>
 *
 * <p>Error mapping: 401/403 -&gt; AUTH_FAILED, 507 -&gt; QUOTA_FULL,
 * 429/5xx/network -&gt; RETRYABLE. Response bodies are discarded except the
 * token / upload-session JSON that is actually needed.</p>
 *
 * <p>SECURITY (AGENTS.md 1.1): access/refresh tokens, the client secret and the
 * pre-signed upload URL are NEVER logged, never embedded in exception messages
 * (static messages only, causes are not propagated for IO failures because the
 * request URI may carry the signed upload URL) and never appear in
 * {@code toString()}.</p>
 */
@Component
public class HttpOneDriveApiClient implements OneDriveApiClient {

    /** Files up to this size use the simple single-PUT upload (Microsoft limit for simple uploads is 4 MiB). */
    static final long SIMPLE_UPLOAD_MAX_BYTES = 4L * 1024L * 1024L; // 4,194,304

    /** Upload-session chunk size: 320 KiB * 10 (must be a multiple of 320 KiB per the Graph spec). */
    static final long UPLOAD_CHUNK_BYTES = 320L * 1024L * 10L; // 3,276,800

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration UPLOAD_TIMEOUT = Duration.ofSeconds(120);
    private static final String GRAPH_SCOPE = "Files.ReadWrite offline_access";
    private static final long DEFAULT_EXPIRES_IN_SECONDS = 3_600L;

    private final HttpClient httpClient;
    private final String oauthTokenUrl;
    private final String graphBaseUrl;
    private final ObjectMapper objectMapper;
    private final boolean allowLocalUrls;
    private final long simpleUploadMaxBytes;
    private final long uploadChunkBytes;

    @Autowired
    public HttpOneDriveApiClient(
            @Qualifier("cdnDownloadHttpClient") HttpClient cdnDownloadHttpClient,
            BackupProperties properties,
            ObjectMapper objectMapper) {
        this(cdnDownloadHttpClient, properties, objectMapper, SIMPLE_UPLOAD_MAX_BYTES, UPLOAD_CHUNK_BYTES);
    }

    /**
     * Test-friendly constructor: the simple-upload threshold and the chunk
     * size can be lowered so tests need neither 4 MiB files nor 3.2 MiB chunks.
     */
    HttpOneDriveApiClient(
            HttpClient httpClient,
            BackupProperties properties,
            ObjectMapper objectMapper,
            long simpleUploadMaxBytes,
            long uploadChunkBytes) {
        this.httpClient = httpClient;
        this.oauthTokenUrl = properties.getOnedriveOauthTokenUrl();
        String graph = properties.getOnedriveGraphBaseUrl();
        this.graphBaseUrl = graph.endsWith("/") ? graph.substring(0, graph.length() - 1) : graph;
        this.objectMapper = objectMapper;
        this.allowLocalUrls = properties.isAllowLocalUrls();
        this.simpleUploadMaxBytes = simpleUploadMaxBytes;
        this.uploadChunkBytes = uploadChunkBytes;
    }

    @Override
    public OneDriveToken refreshAccessToken(String clientId, String clientSecret, String refreshToken) {
        StringBuilder form = new StringBuilder();
        appendFormField(form, "grant_type", "refresh_token");
        appendFormField(form, "scope", GRAPH_SCOPE);
        appendFormField(form, "client_id", clientId);
        appendFormField(form, "refresh_token", refreshToken);
        if (clientSecret != null && !clientSecret.isBlank()) {
            appendFormField(form, "client_secret", clientSecret);
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(oauthTokenUrl))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = sendJson(request);
        int status = response.statusCode();
        if (status != 200) {
            throw mapTokenError(status);
        }
        JsonNode body = parseJson(response.body());
        String accessToken = textOrNull(body, "access_token");
        if (accessToken == null || accessToken.isBlank()) {
            throw new DeliveryException(ErrorCategory.RETRYABLE,
                    "OneDrive token endpoint returned no access token");
        }
        long expiresIn = body.path("expires_in").isNumber() ? body.get("expires_in").asLong(DEFAULT_EXPIRES_IN_SECONDS)
                : DEFAULT_EXPIRES_IN_SECONDS;
        Instant expiresAt = Instant.now().plusSeconds(Math.max(0, expiresIn));
        return new OneDriveToken(accessToken, expiresAt, textOrNull(body, "refresh_token"));
    }

    @Override
    public void uploadFile(String accessToken, String remoteFolderPath, String fileName, Path localFile) {
        String encodedPath = encodeRemotePath(remoteFolderPath, fileName);
        // Video files (.mp4/.mov/...) get a video/* Content-Type; everything
        // else stays application/octet-stream. Body is always streamed.
        String contentType = ContentTypes.forFileName(fileName);
        long size;
        try {
            size = Files.size(localFile);
        } catch (IOException e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive upload source file could not be read");
        }

        if (size <= simpleUploadMaxBytes) {
            uploadSimple(accessToken, encodedPath, localFile, contentType);
        } else {
            uploadViaSession(accessToken, encodedPath, localFile, size, contentType);
        }
    }

    // ---------- simple upload (<= 4 MiB) ----------

    private void uploadSimple(String accessToken, String encodedPath, Path localFile, String contentType) {
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(graphBaseUrl + "/me/drive/root:/" + encodedPath + ":/content"))
                    .timeout(UPLOAD_TIMEOUT)
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", contentType)
                    .PUT(HttpRequest.BodyPublishers.ofFile(localFile)) // streaming, never loaded into memory
                    .build();
        } catch (IOException e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive upload body could not be opened");
        }
        int status = sendDiscarding(request).statusCode();
        if (status != 200 && status != 201) {
            throw mapError(status);
        }
    }

    // ---------- upload session (> 4 MiB) ----------

    private void uploadViaSession(String accessToken, String encodedPath, Path localFile, long size,
            String contentType) {
        // 1) create the upload session
        ObjectNode sessionBody = objectMapper.createObjectNode();
        ObjectNode item = sessionBody.putObject("item");
        item.put("@microsoft.graph.conflictBehavior", "replace");
        HttpRequest sessionRequest = HttpRequest.newBuilder(
                        URI.create(graphBaseUrl + "/me/drive/root:/" + encodedPath + ":/createUploadSession"))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + accessToken)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(sessionBody), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> sessionResponse = sendJson(sessionRequest);
        int sessionStatus = sessionResponse.statusCode();
        if (sessionStatus != 200 && sessionStatus != 201) {
            throw mapError(sessionStatus);
        }
        String uploadUrl = textOrNull(parseJson(sessionResponse.body()), "uploadUrl");
        if (uploadUrl == null || uploadUrl.isBlank()) {
            throw new DeliveryException(ErrorCategory.RETRYABLE,
                    "OneDrive upload session response contained no upload URL");
        }

        // 2) SSRF guard on the API-supplied pre-signed URL (H-6) — never echo it on failure.
        // M-1: URI parsing and the safety check are separate so a malformed URL
        // raises a STATIC message (URI.create's exception text can embed the raw
        // signed URL, which must never leak).
        URI uploadUri;
        try {
            uploadUri = URI.create(uploadUrl);
        } catch (IllegalArgumentException e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive returned an invalid upload URL");
        }
        try {
            UrlSafety.requireAllowed(uploadUri, allowLocalUrls);
        } catch (IllegalArgumentException e) {
            // UrlSafety messages are static and URL-free by contract.
            throw new DeliveryException(ErrorCategory.RETRYABLE, e.getMessage());
        }

        // 3) stream the file in fixed-size chunks; NO Authorization header on chunk PUTs (Graph spec)
        boolean completed = false;
        try (InputStream in = Files.newInputStream(localFile)) {
            long start = 0;
            while (start < size) {
                long chunkLength = Math.min(uploadChunkBytes, size - start);
                byte[] chunk = readChunk(in, chunkLength);
                long end = start + chunkLength - 1;
                HttpRequest chunkRequest = HttpRequest.newBuilder(uploadUri)
                        .timeout(UPLOAD_TIMEOUT)
                        .header("Content-Type", contentType)
                        .header("Content-Range", "bytes " + start + "-" + end + "/" + size)
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(chunk))
                        .build();
                int status = sendDiscarding(chunkRequest).statusCode();
                if (status == 202) {
                    start += chunkLength; // chunk accepted, more expected
                    continue;
                }
                if (status == 200 || status == 201) {
                    completed = true; // final chunk accepted
                    break;
                }
                throw mapError(status);
            }
        } catch (IOException e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive upload stream failed while reading the file");
        }
        // M-2: the loop may end without a final 200/201 (e.g. the last chunk
        // answered 202) — that is NOT a completed upload.
        if (!completed) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive upload session did not complete");
        }
    }

    /** Reads exactly {@code length} bytes from {@code in} (streaming chunk read). */
    private static byte[] readChunk(InputStream in, long length) throws IOException {
        byte[] buffer = new byte[(int) length];
        int offset = 0;
        while (offset < buffer.length) {
            int read = in.read(buffer, offset, buffer.length - offset);
            if (read < 0) {
                throw new IOException("unexpected end of file while reading an upload chunk");
            }
            offset += read;
        }
        return buffer;
    }

    // ---------- path validation / encoding ----------

    /**
     * Validates every path segment ({@code ..}/{@code .}/blank/backslash/
     * control characters are rejected) and builds the RFC 3986 encoded
     * {@code folder/.../fileName} path used in the Graph {@code root:/...:/}
     * address. Encoding: {@code URLEncoder} with {@code +} rewritten to
     * {@code %20}.
     */
    static String encodeRemotePath(String remoteFolderPath, String fileName) {
        if (remoteFolderPath == null || remoteFolderPath.isBlank()) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive remote folder path is empty");
        }
        StringBuilder encoded = new StringBuilder();
        for (String segment : remoteFolderPath.split("/", -1)) {
            requireSafeSegment(segment);
            if (!encoded.isEmpty()) {
                encoded.append('/');
            }
            encoded.append(encodeSegment(segment));
        }
        requireSafeFileName(fileName);
        encoded.append('/').append(encodeSegment(fileName));
        return encoded.toString();
    }

    private static void requireSafeSegment(String segment) {
        if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive remote path contains an unsafe segment");
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c == '\\' || Character.isISOControl(c)) {
                throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive remote path contains an unsafe segment");
            }
        }
    }

    private static void requireSafeFileName(String fileName) {
        if (fileName == null || fileName.isBlank() || fileName.equals(".") || fileName.equals("..")) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive upload file name is unsafe");
        }
        for (int i = 0; i < fileName.length(); i++) {
            char c = fileName.charAt(i);
            if (c == '/' || c == '\\' || Character.isISOControl(c)) {
                throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive upload file name is unsafe");
            }
        }
    }

    private static String encodeSegment(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // ---------- transport ----------

    private HttpResponse<String> sendJson(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BatchInterruptedException();
        } catch (IOException e) {
            // Do NOT propagate the cause: it can embed the (signed) request URI.
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive request failed (network error)");
        }
    }

    private HttpResponse<Void> sendDiscarding(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BatchInterruptedException();
        } catch (IOException e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive request failed (network error)");
        }
    }

    /**
     * Token-endpoint error mapping: 400 (invalid_grant), 401, 403 -> AUTH_FAILED;
     * 429/5xx/everything else -> RETRYABLE. Static, token-free message.
     */
    private static DeliveryException mapTokenError(int status) {
        if (status == 400 || status == 401 || status == 403) {
            return new DeliveryException(ErrorCategory.AUTH_FAILED,
                    "OneDrive token refresh was rejected (status " + status + ")");
        }
        return mapError(status);
    }

    /** Maps an HTTP failure to a categorized DeliveryException with a static, token-free message. */
    private static DeliveryException mapError(int status) {
        if (status == 401 || status == 403) {
            return new DeliveryException(ErrorCategory.AUTH_FAILED,
                    "OneDrive authentication failed (status " + status + ")");
        }
        if (status == 507) {
            return new DeliveryException(ErrorCategory.QUOTA_FULL,
                    "OneDrive storage quota is full (status " + status + ")");
        }
        // 400 (token endpoint), 429, 5xx and everything else: retryable
        return new DeliveryException(ErrorCategory.RETRYABLE,
                "OneDrive request failed (status " + status + ")");
    }

    private static void appendFormField(StringBuilder form, String name, String value) {
        if (!form.isEmpty()) {
            form.append('&');
        }
        form.append(name).append('=').append(URLEncoder.encode(value, StandardCharsets.UTF_8));
    }

    private JsonNode parseJson(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive returned malformed JSON");
        }
    }

    private String writeJson(ObjectNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "OneDrive request body could not be serialized");
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child.asText();
    }
}
