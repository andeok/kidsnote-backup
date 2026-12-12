package com.kidsnote.backup.service;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.repository.DeliveryJobRepository;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.repository.SubscriptionRepository;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoService;
import com.kidsnote.backup.web.ApiException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Delivery target management for the logged-in user. The channel config
 * (PAT, folder id, outbox sub dir) is serialized to JSON and stored ONLY as
 * AES-256-GCM ciphertext ({@code encrypted_config_json}); it is never logged
 * and never returned by the API.
 *
 * <p>Path traversal defense for {@code SFTP_OUTBOX}: the requested sub
 * directory is resolved against {@code app.backup.outbox-base-dir} and the
 * normalized result must stay inside it, otherwise 400. The same check is
 * repeated by the delivery handler at runtime (defense in depth).</p>
 *
 * <p>IDOR defense: every mutation verifies ownership first (404 when absent,
 * 403 when owned by someone else).</p>
 */
@Service
public class TargetManagementService {

    private final DeliveryTargetRepository targetRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final DeliveryJobRepository jobRepository;
    private final CryptoService cryptoService;
    private final BackupProperties backupProperties;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public TargetManagementService(
            DeliveryTargetRepository targetRepository,
            SubscriptionRepository subscriptionRepository,
            DeliveryJobRepository jobRepository,
            CryptoService cryptoService,
            BackupProperties backupProperties,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate) {
        this.targetRepository = targetRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.jobRepository = jobRepository;
        this.cryptoService = cryptoService;
        this.backupProperties = backupProperties;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
    }

    public List<DeliveryTarget> listTargets(long ownerUserId) {
        return targetRepository.findByOwnerUserId(ownerUserId);
    }

    /**
     * Non-sensitive config summary for the list API (L-4): for SFTP_OUTBOX the
     * configured sub directory ({@code outboxDir}, falling back to
     * {@code subDir}); for NAVER_MYBOX only whether a non-blank {@code pat}
     * key exists — the PAT value itself is never exposed.
     */
    public TargetSummary summarize(DeliveryTarget target) {
        JsonNode config = readConfig(target);
        if (config == null) {
            return new TargetSummary(null, false);
        }
        if (target.channelType() == ChannelType.SFTP_OUTBOX) {
            String subDir = textOrNull(config, "outboxDir");
            if (subDir == null) {
                subDir = textOrNull(config, "subDir");
            }
            return new TargetSummary(subDir, false);
        }
        if (target.channelType() == ChannelType.NAVER_MYBOX) {
            String pat = textOrNull(config, "pat");
            return new TargetSummary(null, pat != null && !pat.isBlank());
        }
        return new TargetSummary(null, false);
    }

    public DeliveryTarget createTarget(long ownerUserId, String label, String channelType, String sftpSubDir,
            String naverPat, String naverRootFolderId) {
        ChannelType type = parseSupportedChannelType(channelType);
        String configJson = buildConfigJson(type, sftpSubDir, naverPat, naverRootFolderId);
        String encryptedConfig = CryptoContexts.encrypt(cryptoService, configJson);
        return targetRepository.insert(new DeliveryTarget(
                0, ownerUserId, label, type, encryptedConfig, TargetStatus.ACTIVE, null));
    }

    /**
     * Updates the config of an owned target and immediately reactivates it
     * (AUTH_FAILED / QUOTA_FULL targets become ACTIVE again after a successful
     * token/path refresh).
     */
    public DeliveryTarget updateTarget(long ownerUserId, long targetId, String label, String channelType,
            String sftpSubDir, String naverPat, String naverRootFolderId) {
        DeliveryTarget existing = requireOwnedTarget(targetId, ownerUserId);
        ChannelType type = parseSupportedChannelType(channelType);
        if (type != existing.channelType()) {
            throw ApiException.badRequest("CHANNEL_TYPE_MISMATCH",
                    "The channel type cannot be changed for an existing target");
        }
        String configJson = buildConfigJson(type, sftpSubDir, naverPat, naverRootFolderId);
        String encryptedConfig = CryptoContexts.encrypt(cryptoService, configJson);
        // L-1: config + label + reactivation in ONE atomic UPDATE.
        targetRepository.updateConfigLabelAndActivate(targetId, encryptedConfig, label);
        return targetRepository.findById(targetId)
                .orElseThrow(() -> ApiException.notFound("TARGET_NOT_FOUND", "The target does not exist"));
    }

    /** Deletes an owned target in ONE transaction (jobs + subscriptions + target, FK order). */
    public void deleteTarget(long ownerUserId, long targetId) {
        requireOwnedTarget(targetId, ownerUserId);
        transactionTemplate.executeWithoutResult(status -> {
            jobRepository.deleteByTargetId(targetId);
            subscriptionRepository.deleteByTargetId(targetId);
            int deleted = targetRepository.deleteById(targetId);
            if (deleted == 0) {
                throw ApiException.notFound("TARGET_NOT_FOUND", "The target does not exist");
            }
        });
    }

    private DeliveryTarget requireOwnedTarget(long targetId, long ownerUserId) {
        DeliveryTarget target = targetRepository.findById(targetId)
                .orElseThrow(() -> ApiException.notFound("TARGET_NOT_FOUND", "The target does not exist"));
        if (target.ownerUserId() != ownerUserId) {
            throw ApiException.forbidden("TARGET_NOT_OWNED", "The target does not belong to the current user");
        }
        return target;
    }

    private ChannelType parseSupportedChannelType(String channelType) {
        ChannelType type;
        try {
            type = ChannelType.valueOf(channelType);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("UNSUPPORTED_CHANNEL", "The channel type is not supported");
        }
        if (type != ChannelType.SFTP_OUTBOX && type != ChannelType.NAVER_MYBOX) {
            throw ApiException.badRequest("UNSUPPORTED_CHANNEL", "The channel type is not supported");
        }
        return type;
    }

    /**
     * Builds and validates the plaintext channel config JSON. For
     * {@code SFTP_OUTBOX} the {@code sftpSubDir} is normalized and confined
     * under the outbox base dir (path traversal -> 400).
     */
    private String buildConfigJson(ChannelType type, String sftpSubDir, String naverPat, String naverRootFolderId) {
        Map<String, String> config = new LinkedHashMap<>();
        if (type == ChannelType.SFTP_OUTBOX) {
            config.put("outboxDir", validateOutboxSubDir(sftpSubDir));
        } else {
            if (naverPat == null || naverPat.isBlank()) {
                throw ApiException.badRequest("PAT_REQUIRED", "A Naver MYBOX personal access token is required");
            }
            if (naverRootFolderId == null || naverRootFolderId.isBlank()) {
                throw ApiException.badRequest("ROOT_FOLDER_REQUIRED", "The Naver MYBOX root folder id is required");
            }
            // M-5: control characters would enable header injection / runtime errors.
            requireNoControlChars(naverPat, "pat");
            requireNoControlChars(naverRootFolderId, "rootFolderId");
            config.put("pat", naverPat);
            config.put("rootFolderId", naverRootFolderId);
        }
        try {
            return objectMapper.writeValueAsString(config);
        } catch (Exception e) {
            // Internal serialization failure; never echo the config content (it holds the PAT).
            throw new IllegalStateException("Could not serialize the target channel config");
        }
    }

    /**
     * Confines {@code subDir} under the configured outbox base directory (M-5):
     * absolute paths (POSIX or Windows), backslashes, ISO control characters,
     * {@code .}/{@code ..} segments, and a result that normalizes back to the
     * base directory itself are all rejected with 400.
     *
     * @return the normalized RELATIVE sub directory (stored in the config)
     */
    private String validateOutboxSubDir(String subDir) {
        if (subDir == null || subDir.isBlank()) {
            throw ApiException.badRequest("OUTBOX_SUBDIR_REQUIRED", "An SFTP outbox sub directory is required");
        }
        // Absolute-path oracle (both POSIX and Windows styles) must never reach resolve().
        if (subDir.startsWith("/") || subDir.startsWith("\\")) {
            throw ApiException.badRequest("INVALID_OUTBOX_SUBDIR", "The outbox sub directory must be relative");
        }
        for (int i = 0; i < subDir.length(); i++) {
            char c = subDir.charAt(i);
            if (c == '\\' || Character.isISOControl(c)) {
                throw ApiException.badRequest("INVALID_OUTBOX_SUBDIR", "The outbox sub directory is invalid");
            }
        }
        Path subPath;
        try {
            subPath = Paths.get(subDir);
        } catch (InvalidPathException e) {
            throw ApiException.badRequest("INVALID_OUTBOX_SUBDIR", "The outbox sub directory is invalid");
        }
        if (subPath.isAbsolute()) {
            throw ApiException.badRequest("INVALID_OUTBOX_SUBDIR", "The outbox sub directory must be relative");
        }
        for (Path segment : subPath) {
            String name = segment.toString();
            if (name.equals(".") || name.equals("..")) {
                throw ApiException.badRequest("INVALID_OUTBOX_SUBDIR", "The outbox sub directory is invalid");
            }
        }
        Path base = backupProperties.getOutboxBaseDir().toAbsolutePath().normalize();
        Path resolved = base.resolve(subDir).normalize();
        if (!resolved.startsWith(base)) {
            throw ApiException.badRequest("INVALID_OUTBOX_SUBDIR",
                    "The outbox sub directory must stay inside the configured outbox base directory");
        }
        String relative = base.relativize(resolved).toString();
        if (relative.isEmpty() || relative.equals(".")) {
            // The base directory itself is not a valid target sub directory.
            throw ApiException.badRequest("INVALID_OUTBOX_SUBDIR", "The outbox sub directory is invalid");
        }
        return relative;
    }

    /** Rejects ISO control characters (\r, \n, \0, ...) in secret/text fields. */
    private static void requireNoControlChars(String value, String field) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                throw ApiException.badRequest("INVALID_FIELD",
                        "The " + field + " must not contain control characters");
            }
        }
    }

    /** Decrypts and parses the stored config; null when unreadable (never leaks content). */
    private JsonNode readConfig(DeliveryTarget target) {
        try {
            String decrypted = CryptoContexts.decrypt(cryptoService, target.encryptedConfigJson());
            JsonNode node = objectMapper.readTree(decrypted);
            return node != null && node.isObject() ? node : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child.asText();
    }

    /** Non-sensitive per-target config summary used by the list API. */
    public record TargetSummary(String outboxSubDir, boolean hasPat) {
    }
}
