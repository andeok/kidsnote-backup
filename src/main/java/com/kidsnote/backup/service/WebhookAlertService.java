package com.kidsnote.backup.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoException;
import com.kidsnote.backup.util.CryptoService;
import com.kidsnote.backup.util.UrlSafety;
import com.kidsnote.backup.web.ApiException;

import tools.jackson.databind.ObjectMapper;

/**
 * Multi-messenger alert webhook service (Discord / Slack / Telegram / generic
 * webhook). The webhook URL usually embeds a secret token, so:
 *
 * <ul>
 *   <li>it is stored ONLY as AES-256-GCM ciphertext
 *       ({@link CryptoContexts#encrypt}) in {@code users.alert_webhook_url};</li>
 *   <li>the plaintext URL never appears in API responses, logs or exception
 *       messages — {@link #getStatus(long)} returns only
 *       {@code configured} + {@code provider};</li>
 *   <li>the SSRF guard {@link UrlSafety#requireAllowed(URI, boolean)} is applied
 *       BOTH when saving and again right before every dispatch (production
 *       default: https + public IPs only);</li>
 *   <li>HTTP goes through the stateless {@code cdnDownloadHttpClient}
 *       ({@code Redirect.NEVER}, no {@code CookieHandler}) so a redirect can
 *       never leak the token-bearing URL to another host, and no cookie is
 *       ever attached;</li>
 *   <li>batch notifications ({@link #notifySourceExpired} /
 *       {@link #notifyTargetFailed} / {@link #notifyBackupCompleted} /
 *       {@link #notifyOutboxDrained}) are best-effort: ANY failure is fully
 *       isolated and only a static WARN line is logged.</li>
 * </ul>
 */
@Service
public class WebhookAlertService {

    private static final Logger log = LoggerFactory.getLogger(WebhookAlertService.class);

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_LABEL_LENGTH = 60;

    /** Supported messenger providers, auto-detected from the webhook URL host/path. */
    public enum AlertProvider {
        DISCORD,
        SLACK,
        TELEGRAM,
        GENERIC
    }

    /** Status view — never carries the URL itself. */
    public record AlertWebhookStatus(boolean configured, AlertProvider provider) {
    }

    /** Test-alert result. */
    public record AlertWebhookTestResult(String status, AlertProvider provider) {
    }

    /** Decrypted webhook URL + detected provider (in-memory only, never logged). Package-private for tests. */
    record ResolvedWebhook(URI uri, AlertProvider provider) {
        @Override
        public String toString() {
            return "ResolvedWebhook[uri=***, provider=" + provider + "]";
        }
    }

    private final UserRepository userRepository;
    private final CryptoService cryptoService;
    private final BackupProperties properties;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    @Autowired
    public WebhookAlertService(
            UserRepository userRepository,
            CryptoService cryptoService,
            BackupProperties properties,
            @Qualifier("cdnDownloadHttpClient") HttpClient webhookHttpClient,
            ObjectMapper objectMapper) {
        this.userRepository = userRepository;
        this.cryptoService = cryptoService;
        this.properties = properties;
        // Redirect.NEVER + no CookieHandler by construction (HttpClientConfig):
        // redirects are never followed and no cookie can leak the webhook URL.
        this.httpClient = webhookHttpClient;
        this.objectMapper = objectMapper;
    }

    /**
     * Detects the messenger provider from the URL (host lower-cased):
     * discord.com/discordapp.com + {@code /api/webhooks/} path → DISCORD,
     * hooks.slack.com/hooks.slack-gov.com → SLACK,
     * api.telegram.org + {@code /bot...} path containing {@code /sendMessage} → TELEGRAM,
     * everything else → GENERIC.
     */
    public static AlertProvider detectProvider(URI uri) {
        if (uri == null) {
            return AlertProvider.GENERIC;
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        String path = uri.getPath() == null ? "" : uri.getPath();
        if ((isHost(host, "discord.com") || isHost(host, "discordapp.com"))
                && path.startsWith("/api/webhooks/")) {
            return AlertProvider.DISCORD;
        }
        if (isHost(host, "hooks.slack.com") || isHost(host, "hooks.slack-gov.com")) {
            return AlertProvider.SLACK;
        }
        if (isHost(host, "api.telegram.org") && path.startsWith("/bot") && path.contains("/sendMessage")) {
            return AlertProvider.TELEGRAM;
        }
        return AlertProvider.GENERIC;
    }

    private static boolean isHost(String host, String domain) {
        return host.equals(domain) || host.endsWith("." + domain);
    }

    /**
     * Status of the user's alert webhook: only {@code configured} and
     * {@code provider} — the plaintext URL is never exposed.
     */
    public AlertWebhookStatus getStatus(long userId) {
        return resolveWebhook(userId)
                .map(webhook -> new AlertWebhookStatus(true, webhook.provider()))
                .orElseGet(() -> new AlertWebhookStatus(false, null));
    }

    /**
     * Saves (or clears) the alert webhook URL. A null/blank value clears the
     * webhook. A non-blank value is parsed, passed through the SSRF guard
     * (failures → 400 {@code INVALID_WEBHOOK_URL}, URL never echoed) and stored
     * AES-256-GCM encrypted.
     *
     * @return the refreshed status (URL never included)
     */
    public AlertWebhookStatus updateWebhookUrl(long userId, String rawWebhookUrl) {
        if (rawWebhookUrl == null || rawWebhookUrl.isBlank()) {
            userRepository.updateAlertWebhookUrl(userId, null);
            return new AlertWebhookStatus(false, null);
        }
        String trimmed = rawWebhookUrl.trim();
        URI uri = parseWebhookUri(trimmed);
        requireAllowedWebhook(uri);
        String encrypted = CryptoContexts.encrypt(cryptoService, trimmed);
        userRepository.updateAlertWebhookUrl(userId, encrypted);
        return new AlertWebhookStatus(true, detectProvider(uri));
    }

    /**
     * Sends a test alert through the configured webhook.
     *
     * @throws ApiException 400 {@code ALERT_WEBHOOK_NOT_CONFIGURED} when no webhook is set,
     *         400 {@code INVALID_WEBHOOK_URL} when the stored URL no longer passes the SSRF guard,
     *         502 {@code ALERT_WEBHOOK_FAILED} when the dispatch fails (URL never echoed)
     */
    public AlertWebhookTestResult sendTestAlert(long userId) {
        ResolvedWebhook webhook = resolveWebhook(userId)
                .orElseThrow(() -> ApiException.badRequest("ALERT_WEBHOOK_NOT_CONFIGURED",
                        "알림 웹훅이 설정되어 있지 않습니다"));
        dispatch(webhook, "TEST", "[키즈노트 백업] 테스트 알림입니다. 웹훅 연결이 정상적으로 동작합니다.");
        return new AlertWebhookTestResult("SENT", webhook.provider());
    }

    /**
     * Best-effort batch alert: a kidsnote source session expired. Any failure
     * (including no webhook configured) is fully isolated — never propagated.
     */
    public void notifySourceExpired(long ownerUserId, String sourceLabel) {
        notifyBestEffort(ownerUserId, "SOURCE_EXPIRED",
                "[키즈노트 백업] 키즈노트 세션이 만료되었습니다 (" + safeLabel(sourceLabel)
                        + "). 웹 대시보드에서 재인증해 주세요.");
    }

    /**
     * Best-effort batch alert: a backup run finished and collected new photos.
     * A non-positive {@code photosCollected} (regular run without new photos)
     * never sends anything. Any failure is fully isolated.
     */
    public void notifyBackupCompleted(long ownerUserId, String sourceSummary, int photosCollected) {
        if (photosCollected <= 0) {
            return;
        }
        notifyBestEffort(ownerUserId, "BACKUP_COMPLETED",
                "[키즈노트 백업] 새 사진 " + photosCollected + "장 백업이 완료되었습니다 (" + safeLabel(sourceSummary) + ").");
    }

    /**
     * Best-effort weekday scheduled heartbeat alert: the scheduled run checked
     * Kidsnote normally for the owner's active source(s), and no new photos or
     * videos were found. Any failure is fully isolated.
     */
    public void notifyBackupNoNewMedia(long ownerUserId, String sourceSummary, String checkedTimeKst) {
        String timeText = (checkedTimeKst == null || checkedTimeKst.isBlank()) ? "정기" : checkedTimeKst.trim();
        notifyBestEffort(ownerUserId, "BACKUP_NO_NEW_MEDIA",
                "[키즈노트 백업] 평일 정기 확인(" + timeText + ") 완료: 새로 올라온 사진·동영상이 없습니다 ("
                        + safeLabel(sourceSummary) + ").");
    }

    /**
     * Best-effort batch alert: an SFTP_OUTBOX target folder went from
     * non-empty to empty (the syncing device drained it). A non-positive
     * {@code drainedCount} never sends anything. Any failure is fully isolated.
     */
    public void notifyOutboxDrained(long ownerUserId, String targetLabel, int drainedCount) {
        if (drainedCount <= 0) {
            return;
        }
        notifyBestEffort(ownerUserId, "OUTBOX_DRAINED",
                "[키즈노트 백업] 기기 동기화가 완료되어 Outbox가 비워졌습니다 (채널: " + safeLabel(targetLabel)
                        + ", 동기화 파일: " + drainedCount + "장).");
    }

    /**
     * Best-effort batch alert: a delivery target switched to
     * {@code AUTH_FAILED} or {@code QUOTA_FULL}. Any failure is fully isolated.
     */
    public void notifyTargetFailed(long ownerUserId, String targetLabel, String channelType, TargetStatus status) {
        String statusText = status == null ? "UNKNOWN" : status.name();
        notifyBestEffort(ownerUserId, "TARGET_FAILED",
                "[키즈노트 백업] 백업 채널 " + safeLabel(targetLabel) + "에 문제가 발생했습니다 (채널: "
                        + safeLabel(channelType) + ", 상태: " + statusText
                        + "). 웹 대시보드에서 확인해 주세요.");
    }

    /** Fully isolated dispatch for batch alerts: logs a static WARN on any failure. */
    private void notifyBestEffort(long userId, String eventType, String message) {
        try {
            resolveWebhook(userId).ifPresent(webhook -> dispatchQuietly(webhook, eventType, message));
        } catch (Throwable t) {
            // Complete isolation (AGENTS.md): never propagate into the batch loop.
            if (t instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("Alert webhook notification for user {} was not delivered (isolated): {}",
                    userId, t.getClass().getSimpleName());
        }
    }

    private void dispatchQuietly(ResolvedWebhook webhook, String eventType, String message) {
        try {
            dispatch(webhook, eventType, message);
        } catch (Throwable t) {
            if (t instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // Static message only — the URL (token) is never logged.
            log.warn("Alert webhook dispatch failed (isolated): {}", t.getClass().getSimpleName());
        }
    }

    /**
     * Sends one alert. Applies the SSRF guard AGAIN at dispatch time, builds
     * the provider-specific JSON payload and POSTs it with the stateless
     * {@code Redirect.NEVER} client. Only 2xx counts as success.
     */
    void dispatch(ResolvedWebhook webhook, String eventType, String message) {
        URI uri = webhook.uri();
        requireAllowedWebhook(uri);
        String body = buildBody(webhook.provider(), eventType, message);
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(uri)
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_WEBHOOK_URL", "웹훅 URL이 올바르지 않습니다");
        }
        HttpResponse<Void> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiException.badGateway("ALERT_WEBHOOK_FAILED", "알림 발송에 실패했습니다");
        } catch (IOException | RuntimeException e) {
            throw ApiException.badGateway("ALERT_WEBHOOK_FAILED", "알림 발송에 실패했습니다");
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            // Static message only — never echo the URL or the response body.
            throw ApiException.badGateway("ALERT_WEBHOOK_FAILED", "알림 발송에 실패했습니다");
        }
    }

    /** Provider-specific JSON payload (message text only, never the URL). */
    String buildBody(AlertProvider provider, String eventType, String message) {
        try {
            return switch (provider) {
                case DISCORD -> objectMapper.writeValueAsString(Map.of("content", message));
                case SLACK -> objectMapper.writeValueAsString(Map.of("text", message));
                case TELEGRAM -> objectMapper.writeValueAsString(Map.of("text", message));
                case GENERIC -> objectMapper.writeValueAsString(Map.of(
                        "event", eventType,
                        "message", message,
                        "text", message,
                        "content", message));
            };
        } catch (Exception e) {
            throw ApiException.badGateway("ALERT_WEBHOOK_FAILED", "알림 메시지를 생성하지 못했습니다");
        }
    }

    /** Decrypts the stored webhook URL (aad=null contract, CryptoContexts). */
    private Optional<ResolvedWebhook> resolveWebhook(long userId) {
        String encrypted = userRepository.findById(userId)
                .map(User::alertWebhookUrl)
                .orElse(null);
        if (encrypted == null || encrypted.isBlank()) {
            return Optional.empty();
        }
        String plain;
        try {
            plain = CryptoContexts.decrypt(cryptoService, encrypted);
        } catch (CryptoException e) {
            log.warn("Stored alert webhook of user {} is unreadable; treating as not configured", userId);
            return Optional.empty();
        }
        try {
            URI uri = URI.create(plain);
            return Optional.of(new ResolvedWebhook(uri, detectProvider(uri)));
        } catch (IllegalArgumentException e) {
            log.warn("Stored alert webhook of user {} is not a valid URL; treating as not configured", userId);
            return Optional.empty();
        }
    }

    private static URI parseWebhookUri(String raw) {
        try {
            return URI.create(raw);
        } catch (IllegalArgumentException e) {
            // Static message — the raw URL may carry a token and is never echoed.
            throw ApiException.badRequest("INVALID_WEBHOOK_URL", "웹훅 URL이 올바르지 않습니다");
        }
    }

    /** SSRF guard (H-6) — applied on save AND again before every dispatch. */
    private void requireAllowedWebhook(URI uri) {
        try {
            UrlSafety.requireAllowed(uri, properties.isAllowLocalUrls());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_WEBHOOK_URL", "웹훅 URL이 허용되지 않습니다");
        }
    }

    /** Sanitized, length-capped label for alert messages (control chars stripped). */
    private static String safeLabel(String label) {
        if (label == null || label.isBlank()) {
            return "미지정";
        }
        String cleaned = label.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (cleaned.isEmpty()) {
            return "미지정";
        }
        return cleaned.length() > MAX_LABEL_LENGTH ? cleaned.substring(0, MAX_LABEL_LENGTH) : cleaned;
    }
}
