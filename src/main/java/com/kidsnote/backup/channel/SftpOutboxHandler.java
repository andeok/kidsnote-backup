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
 * <p>Path traversal / symlink defense (review H-3): the configured
 * {@code outboxDir}/{@code subDir} is resolved against {@code outboxBaseDir}
 * and the normalized absolute result must stay inside it; after directory
 * creation the REAL paths ({@code toRealPath()}) are compared again and any
 * symbolic link on the target directory or the destination file is rejected.
 * The file name must not be blank, must not be {@code .}/{@code ..}, must not
 * contain {@code /}, {@code \}, NUL or control characters, and is length-capped;
 * finally {@code destination.normalize().getParent()} must equal the target
 * directory.</p>
 */
@Component
public class SftpOutboxHandler implements DeliveryChannelHandler {

    private static final Logger log = LoggerFactory.getLogger(SftpOutboxHandler.class);

    private static final int MAX_FILE_NAME_LENGTH = 200;

    private final Path outboxBaseDir;
    private final ObjectMapper objectMapper;

    public SftpOutboxHandler(BackupProperties properties, ObjectMapper objectMapper) {
        this.outboxBaseDir = properties.getOutboxBaseDir().toAbsolutePath().normalize();
        this.objectMapper = objectMapper;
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

        // Path traversal defense (lexical): the final directory must stay inside outboxBaseDir.
        Path targetDir = outboxBaseDir.resolve(configuredDir).normalize();
        if (!targetDir.startsWith(outboxBaseDir)) {
            throw new DeliveryException(ErrorCategory.RETRYABLE,
                    "Outbox directory escapes the configured outbox base directory");
        }

        String fileName = photo.fileName() != null && !photo.fileName().isBlank()
                ? photo.fileName()
                : stagingFile.getFileName().toString();
        requireSafeFileName(fileName);

        Path destination = targetDir.resolve(fileName);
        if (!destination.normalize().getParent().equals(targetDir)) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Unsafe delivery file name rejected");
        }

        Path tmp = targetDir.resolve(".tmp_" + fileName);
        try {
            // Created lazily (not in the constructor) so bean creation has no filesystem side effects.
            Files.createDirectories(targetDir);
            // Path traversal defense (physical): resolve symlinks and compare real paths.
            if (Files.isSymbolicLink(targetDir)) {
                throw new DeliveryException(ErrorCategory.RETRYABLE, "Outbox directory must not be a symbolic link");
            }
            Path realTargetDir = targetDir.toRealPath();
            Path realBase = outboxBaseDir.toRealPath();
            if (!realTargetDir.startsWith(realBase)) {
                throw new DeliveryException(ErrorCategory.RETRYABLE,
                        "Outbox directory escapes the configured outbox base directory");
            }
            if (Files.isSymbolicLink(destination) || Files.isSymbolicLink(tmp)) {
                throw new DeliveryException(ErrorCategory.RETRYABLE, "Outbox destination must not be a symbolic link");
            }
            // copy (never move) the staging original: it must survive for other channels
            Files.copy(stagingFile, tmp, StandardCopyOption.REPLACE_EXISTING);
            // Preserve staging mtime best-effort (keeps video/non-JPEG takenAt timestamp)
            try {
                Files.setLastModifiedTime(tmp, Files.getLastModifiedTime(stagingFile));
            } catch (IOException ignored) {
                // best effort
            }
            Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            log.info("Delivered photo {} to outbox target {} as {}", photo.photoId(), target.targetId(), fileName);
        } catch (DeliveryException e) {
            deleteQuietly(tmp);
            throw e;
        } catch (IOException e) {
            deleteQuietly(tmp);
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Failed to write the outbox file", e);
        }
    }

    /** Strict file name validation (H-3): blank, "."/"..", separators, NUL, control chars, length. */
    private static void requireSafeFileName(String fileName) {
        if (fileName == null || fileName.isBlank() || fileName.equals(".") || fileName.equals("..")) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Unsafe delivery file name rejected");
        }
        if (fileName.contains("/") || fileName.contains("\\") || fileName.contains("\0")) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Unsafe delivery file name rejected");
        }
        for (int i = 0; i < fileName.length(); i++) {
            if (Character.isISOControl(fileName.charAt(i))) {
                throw new DeliveryException(ErrorCategory.RETRYABLE, "Unsafe delivery file name rejected");
            }
        }
        if (fileName.length() > MAX_FILE_NAME_LENGTH) {
            throw new DeliveryException(ErrorCategory.RETRYABLE, "Delivery file name is too long");
        }
    }

    private JsonNode parseConfig(String decryptedConfigJson) {
        try {
            JsonNode node = objectMapper.readTree(decryptedConfigJson);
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
