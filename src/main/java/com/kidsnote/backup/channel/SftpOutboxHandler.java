package com.kidsnote.backup.channel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * SFTP_OUTBOX channel (SPEC.md 5.2, AGENTS.md 2.2): copies the staged file to
 * {@code outbox/.tmp_{fileName}} and then {@code ATOMIC_MOVE}s it onto the
 * final name. The staging original is NEVER moved, so other channels can still
 * retry from it when this channel fails.
 *
 * <p>Path traversal defense: the configured {@code outboxDir}/{@code subDir}
 * is resolved against {@code outboxBaseDir} and the normalized absolute
 * result must stay inside it; the file name must not contain {@code /},
 * {@code \} or {@code ..}.</p>
 */
@Component
public class SftpOutboxHandler implements DeliveryChannelHandler {

    private static final Logger log = LoggerFactory.getLogger(SftpOutboxHandler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path outboxBaseDir;

    public SftpOutboxHandler(BackupProperties properties) {
        this.outboxBaseDir = properties.getOutboxBaseDir().toAbsolutePath().normalize();
    }

    @Override
    public ChannelType channelType() {
        return ChannelType.SFTP_OUTBOX;
    }

    @Override
    public void deliver(DeliveryTarget target, String decryptedConfigJson, CollectedPhoto photo, Path stagingFile) {
        JsonNode config = parseConfig(decryptedConfigJson);
        String configuredDir = textOrNull(config, "outboxDir");
        if (configuredDir == null || configuredDir.isBlank()) {
            configuredDir = textOrNull(config, "subDir");
        }
        if (configuredDir == null || configuredDir.isBlank()) {
            configuredDir = ".";
        }

        // Path traversal defense: the final directory must stay inside outboxBaseDir.
        Path targetDir = outboxBaseDir.resolve(configuredDir).normalize();
        if (!targetDir.startsWith(outboxBaseDir)) {
            throw new DeliveryException(ErrorCategory.RETRYABLE,
                    "Outbox directory escapes the configured outbox base directory");
        }

        String fileName = photo.fileName() != null && !photo.fileName().isBlank()
                ? photo.fileName()
                : stagingFile.getFileName().toString();
        if (fileName.isBlank() || fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Unsafe delivery file name rejected");
        }

        Path tmp = targetDir.resolve(".tmp_" + fileName);
        Path destination = targetDir.resolve(fileName);
        try {
            Files.createDirectories(targetDir);
            // copy (never move) the staging original: it must survive for other channels
            Files.copy(stagingFile, tmp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            log.info("Delivered photo {} to outbox target {} as {}", photo.photoId(), target.targetId(), fileName);
        } catch (IOException e) {
            deleteQuietly(tmp);
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Failed to write the outbox file", e);
        }
    }

    private static JsonNode parseConfig(String decryptedConfigJson) {
        try {
            JsonNode node = MAPPER.readTree(decryptedConfigJson);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("not an object");
            }
            return node;
        } catch (Exception e) {
            // Never echo the (possibly sensitive) config content.
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Outbox channel config is unreadable");
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child.asText();
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // best effort
        }
    }
}
