package com.kidsnote.backup.channel;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.kidsnote.backup.client.OneDriveApiClient;
import com.kidsnote.backup.client.OneDriveToken;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * ONEDRIVE channel (channel 3-B, Microsoft Graph API v1.0): parses
 * {@code clientId}/{@code clientSecret?}/{@code refreshToken}/{@code folderPath?}
 * from the decrypted target config, refreshes the access token through the
 * OAuth token endpoint (cached in memory per {@code targetId}, refreshed when
 * the expiry is within 60 seconds, evicted on AUTH_FAILED), persists a rotated
 * refresh token back into the AES-256-GCM encrypted config (best-effort) and
 * uploads the staged file below {@code {folderPath}/{yyyy-MM}} (KST, based on
 * the photo's {@code takenAt} with the same {@code createdAt} -&gt; clock
 * fallback chain as the other channels).
 *
 * <p>SECURITY (AGENTS.md 1.1): the decrypted config (client secret / refresh
 * token) is never logged and never embedded in exceptions; a missing/unreadable
 * config raises a safe AUTH_FAILED without echoing any value. The access token
 * is never part of a cache key, log line or exception.</p>
 */
@Component
public class OneDriveHandler implements DeliveryChannelHandler {

    private static final Logger log = LoggerFactory.getLogger(OneDriveHandler.class);

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter YEAR_MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(KST);
    private static final String DEFAULT_FOLDER_PATH = "Kidsnote";
    /** Refresh the cached access token when it expires within this margin. */
    private static final Duration EXPIRY_MARGIN = Duration.ofSeconds(60);

    private final OneDriveApiClient oneDriveApiClient;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final CryptoService cryptoService;
    private final DeliveryTargetRepository targetRepository;

    /**
     * Access token cache keyed by targetId. Tokens are VALUES, never keys. Each
     * entry also carries the {@code configCiphertext} fingerprint of the
     * {@code delivery_targets.encrypted_config_json} the token was issued for:
     * when the user edits/replaces the target credentials, the ciphertext
     * changes and the cached token must NOT be reused (H-1) — the next deliver
     * refreshes with the new credentials. After a rotated refresh token is
     * persisted, the fingerprint is synced to the new ciphertext.
     */
    private final Map<Long, CacheEntry> tokenCache = new ConcurrentHashMap<>();

    /** Cached access token + the config ciphertext fingerprint it belongs to. */
    private record CacheEntry(OneDriveToken token, String configCiphertext) {
        @Override
        public String toString() {
            return "CacheEntry[token=" + token + ", configCiphertext=***]";
        }
    }

    public OneDriveHandler(OneDriveApiClient oneDriveApiClient, ObjectMapper objectMapper, Clock clock,
            CryptoService cryptoService, DeliveryTargetRepository targetRepository) {
        this.oneDriveApiClient = oneDriveApiClient;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.cryptoService = cryptoService;
        this.targetRepository = targetRepository;
    }

    @Override
    public ChannelType channelType() {
        return ChannelType.ONEDRIVE;
    }

    /** Clears the in-memory access token cache (tests / forced re-auth). */
    public void clearTokenCache() {
        tokenCache.clear();
    }

    /**
     * Evicts the cached access token of one target (H-1). Called by
     * {@code TargetManagementService} when the target credentials are updated
     * or the target is deleted, so a stale token is never reused.
     */
    public void evictToken(long targetId) {
        tokenCache.remove(targetId);
    }

    @Override
    public void deliver(DeliveryTarget target, String decryptedConfigJson, CollectedPhoto photo, Path stagingFile) {
        ObjectNode config = parseConfig(decryptedConfigJson);
        String clientId = textOrNull(config, "clientId");
        String clientSecret = textOrNull(config, "clientSecret");
        String refreshToken = textOrNull(config, "refreshToken");
        if (clientId == null || clientId.isBlank() || refreshToken == null || refreshToken.isBlank()) {
            throw new DeliveryException(ErrorCategory.AUTH_FAILED,
                    "OneDrive target config is missing required fields");
        }
        String folderPath = textOrNull(config, "folderPath");
        if (folderPath == null || folderPath.isBlank()) {
            folderPath = DEFAULT_FOLDER_PATH;
        }
        requireSafeFolderPath(folderPath);

        OneDriveToken token = tokenFor(target, config, clientId, clientSecret, refreshToken);

        // L-12-style fallback: takenAt -> createdAt -> clock so the month is never null.
        Instant takenAt = photo.takenAt() != null ? photo.takenAt()
                : photo.createdAt() != null ? photo.createdAt()
                : clock.instant();
        String remoteFolderPath = folderPath + "/" + YEAR_MONTH.format(takenAt);

        String fileName = photo.fileName() != null && !photo.fileName().isBlank()
                ? photo.fileName()
                : stagingFile.getFileName().toString();
        try {
            oneDriveApiClient.uploadFile(token.accessToken(), remoteFolderPath, fileName, stagingFile);
        } catch (DeliveryException e) {
            // H-1: an AUTH_FAILED upload means the cached access token is
            // rejected server-side — evict it so the next deliver refreshes.
            if (e.category() == ErrorCategory.AUTH_FAILED) {
                tokenCache.remove(target.targetId());
            }
            throw e;
        }
    }

    /**
     * Returns a usable access token for the target: the cached one while it is
     * valid (minus the 60-second margin) AND was issued for the CURRENT
     * {@code encrypted_config_json} fingerprint (H-1: edited credentials
     * invalidate the cache immediately), otherwise a freshly refreshed one.
     * AUTH_FAILED evicts the cached token. A rotated refresh token returned by
     * Microsoft is persisted back into the encrypted config (best-effort — a
     * persistence failure never aborts the upload) and the cache fingerprint is
     * synced to the new ciphertext.
     */
    private OneDriveToken tokenFor(DeliveryTarget target, ObjectNode config, String clientId, String clientSecret,
            String refreshToken) {
        String ciphertext = target.encryptedConfigJson();
        CacheEntry cached = tokenCache.get(target.targetId());
        if (cached != null && cached.configCiphertext().equals(ciphertext)
                && cached.token().expiresAt().isAfter(clock.instant().plus(EXPIRY_MARGIN))) {
            return cached.token();
        }
        OneDriveToken fresh;
        try {
            fresh = oneDriveApiClient.refreshAccessToken(clientId, clientSecret, refreshToken);
        } catch (DeliveryException e) {
            if (e.category() == ErrorCategory.AUTH_FAILED) {
                tokenCache.remove(target.targetId());
            }
            throw e;
        }
        String rotated = fresh.rotatedRefreshToken();
        String effectiveCiphertext = ciphertext;
        if (rotated != null && !rotated.isBlank() && !rotated.equals(refreshToken)) {
            String persisted = persistRotatedRefreshToken(target, config, rotated);
            if (persisted != null) {
                // H-1: sync the cache fingerprint to the NEW ciphertext so the
                // rotated config and the cached token stay consistent.
                effectiveCiphertext = persisted;
            }
        }
        tokenCache.put(target.targetId(), new CacheEntry(fresh, effectiveCiphertext));
        return fresh;
    }

    /**
     * Re-encrypts the config with the rotated refresh token and stores it.
     *
     * @return the new ciphertext on success, {@code null} on failure (failures
     *         are only logged with a static message; the upload continues)
     */
    private String persistRotatedRefreshToken(DeliveryTarget target, ObjectNode config, String rotatedRefreshToken) {
        try {
            config.put("refreshToken", rotatedRefreshToken);
            String configJson = objectMapper.writeValueAsString(config);
            String encrypted = CryptoContexts.encrypt(cryptoService, configJson);
            targetRepository.updateEncryptedConfig(target.targetId(), encrypted);
            log.info("Persisted rotated OneDrive refresh token for target {}", target.targetId());
            return encrypted;
        } catch (Exception e) {
            // Best-effort: the upload continues with the in-memory rotated token.
            log.warn("Could not persist the rotated OneDrive refresh token for target {} (continuing)",
                    target.targetId());
            return null;
        }
    }

    /** Defense in depth: absolute paths, backslashes, {@code ..} and control characters are rejected. */
    private static void requireSafeFolderPath(String folderPath) {
        if (folderPath.startsWith("/")) {
            throw new DeliveryException(ErrorCategory.AUTH_FAILED, "OneDrive target folder path is invalid");
        }
        for (String segment : folderPath.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw new DeliveryException(ErrorCategory.AUTH_FAILED, "OneDrive target folder path is invalid");
            }
            for (int i = 0; i < segment.length(); i++) {
                char c = segment.charAt(i);
                if (c == '\\' || Character.isISOControl(c)) {
                    throw new DeliveryException(ErrorCategory.AUTH_FAILED, "OneDrive target folder path is invalid");
                }
            }
        }
    }

    private ObjectNode parseConfig(String decryptedConfigJson) {
        try {
            JsonNode node = objectMapper.readTree(decryptedConfigJson);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("not an object");
            }
            return (ObjectNode) node;
        } catch (Exception e) {
            // Never echo the config content (it holds the client secret / refresh token).
            throw new DeliveryException(ErrorCategory.AUTH_FAILED, "OneDrive target config is unreadable");
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child.asText();
    }
}
