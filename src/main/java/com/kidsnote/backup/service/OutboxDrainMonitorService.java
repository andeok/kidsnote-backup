package com.kidsnote.backup.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Outbox drain monitor: watches every ACTIVE {@code SFTP_OUTBOX} target and
 * sends the owner a best-effort messenger alert
 * ({@link WebhookAlertService#notifyOutboxDrained}) when the target's outbox
 * folder went from non-empty to empty — i.e. the syncing device finished and
 * drained the outbox.
 *
 * <p>State machine per target: the first observation only records the file
 * count (an empty folder at startup must NOT alert — the server may simply
 * have restarted; a non-empty folder at startup becomes the
 * {@code peakCount}). While files are present the peak is raised; when the
 * folder becomes empty and a non-zero peak was seen, exactly one
 * {@code OUTBOX_DRAINED} alert is dispatched and the state is marked
 * {@code notifiedDrained} so repeated empty polls stay silent until new
 * files arrive again.</p>
 *
 * <p>SECURITY: the target's {@code encrypted_config_json} is decrypted into a
 * local variable only and is NEVER logged. The configured {@code outboxDir}/
 * {@code subDir} is resolved against {@code outboxBaseDir} with the same
 * path-traversal + symlink defense as {@code SftpOutboxHandler}: the
 * normalized path must stay inside the base, a missing directory is treated
 * as empty (read-only monitoring — the monitor never creates directories),
 * and a symlinked directory whose real path escapes the real base is
 * rejected. Only regular files (no symlinks) whose name does not start with
 * {@code .tmp_} are counted, matching the atomic-write prefix of the outbox
 * handler.</p>
 *
 * <p>Isolation: while a backup batch is running the poll is skipped entirely
 * (a drained folder during delivery would be a false positive), every target
 * is processed in its own {@code try/catch}, and targets that were deleted or
 * deactivated are evicted from the tracking map so it cannot leak memory.</p>
 */
@Service
public class OutboxDrainMonitorService {

    private static final Logger log = LoggerFactory.getLogger(OutboxDrainMonitorService.class);

    /** Per-target tracking state (package-private for tests). */
    record OutboxTrackState(int peakCount, boolean notifiedDrained) {
    }

    private final DeliveryTargetRepository targetRepository;
    private final CryptoService cryptoService;
    private final BackupProperties properties;
    /** Nullable: tests may pass null to skip the batch-running check. */
    private final BackupBatchService batchService;
    private final WebhookAlertService webhookAlertService;
    private final ObjectMapper objectMapper;
    private final Path outboxBaseDir;

    /** target_id -> last observed state. Package-private for tests. */
    final ConcurrentHashMap<Long, OutboxTrackState> tracked = new ConcurrentHashMap<>();
    private final AtomicBoolean polling = new AtomicBoolean(false);

    @Autowired
    public OutboxDrainMonitorService(
            DeliveryTargetRepository targetRepository,
            CryptoService cryptoService,
            BackupProperties properties,
            BackupBatchService batchService,
            WebhookAlertService webhookAlertService,
            ObjectMapper objectMapper) {
        this.targetRepository = targetRepository;
        this.cryptoService = cryptoService;
        this.properties = properties;
        this.batchService = batchService;
        this.webhookAlertService = webhookAlertService;
        this.objectMapper = objectMapper;
        this.outboxBaseDir = properties.getOutboxBaseDir().toAbsolutePath().normalize();
    }

    @Scheduled(
            fixedDelayString = "${app.backup.outbox-monitor-delay-ms:60000}",
            initialDelayString = "${app.backup.outbox-monitor-delay-ms:60000}")
    public void scheduledPoll() {
        if (!properties.isOutboxMonitorEnabled()) {
            return;
        }
        pollOutboxTargets();
    }

    /**
     * One poll over all ACTIVE SFTP_OUTBOX targets. Skipped entirely while a
     * backup batch is running (delivery writes into the outbox, so a drain
     * observed mid-batch would be a false positive). Directly callable from
     * tests.
     */
    public void pollOutboxTargets() {
        if (batchService != null && batchService.status().running()) {
            return;
        }
        if (!polling.compareAndSet(false, true)) {
            return;
        }
        try {
            List<DeliveryTarget> targets =
                    targetRepository.findByChannelTypeAndStatus(ChannelType.SFTP_OUTBOX, TargetStatus.ACTIVE);
            // Evict deleted/deactivated targets so the map cannot grow forever.
            Set<Long> activeIds = targets.stream().map(DeliveryTarget::targetId).collect(Collectors.toSet());
            tracked.keySet().retainAll(activeIds);
            for (DeliveryTarget target : targets) {
                try {
                    pollTarget(target);
                } catch (RuntimeException | IOException e) {
                    // One broken target (unreadable config, FS error, ...) must not
                    // stop monitoring the others. Static message only — never log
                    // the decrypted config or exception detail.
                    log.warn("Outbox monitor skipped target {} (isolated): {}",
                            target.targetId(), e.getClass().getSimpleName());
                }
            }
        } finally {
            polling.set(false);
        }
    }

    private void pollTarget(DeliveryTarget target) throws IOException {
        // Decrypted config is a secret: local scope only, never logged (AGENTS.md 1.1).
        String decryptedConfigJson = CryptoContexts.decrypt(cryptoService, target.encryptedConfigJson());
        JsonNode config = parseConfig(decryptedConfigJson);
        String configuredDir = textOrNull(config, "outboxDir");
        if (configuredDir == null || configuredDir.isBlank()) {
            configuredDir = textOrNull(config, "subDir");
        }
        if (configuredDir == null || configuredDir.isBlank()) {
            configuredDir = ".";
        }

        // Path traversal defense (lexical), same as SftpOutboxHandler.
        Path targetDir = outboxBaseDir.resolve(configuredDir).normalize();
        if (!targetDir.startsWith(outboxBaseDir)) {
            log.warn("Outbox target {} configured directory escapes the outbox base directory; skipped",
                    target.targetId());
            return;
        }

        // Reject symbolic links (including dangling links) BEFORE checking isDirectory.
        if (Files.isSymbolicLink(targetDir)) {
            log.warn("Outbox target {} directory must not be a symbolic link; skipped", target.targetId());
            return;
        }

        int count;
        if (!Files.isDirectory(targetDir, LinkOption.NOFOLLOW_LINKS)) {
            // Read-only monitoring: a missing directory counts as empty and is NEVER created.
            count = 0;
        } else {
            // Path traversal defense (physical): verify real paths stay inside the real base.
            Path realTargetDir = targetDir.toRealPath();
            Path realBase = outboxBaseDir.toRealPath();
            if (!realTargetDir.startsWith(realBase)) {
                log.warn("Outbox target {} real directory escapes the outbox base directory; skipped",
                        target.targetId());
                return;
            }
            count = countOutboxFiles(targetDir);
        }
        updateState(target, count);
    }

    /** Counts regular files (symlinks excluded) whose name does not start with {@code .tmp_}. */
    private int countOutboxFiles(Path dir) throws IOException {
        int count = 0;
        try (Stream<Path> entries = Files.list(dir)) {
            for (Path entry : entries.toList()) {
                if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)
                        && !entry.getFileName().toString().startsWith(".tmp_")) {
                    count++;
                }
            }
        }
        return count;
    }

    private void updateState(DeliveryTarget target, int count) {
        AtomicInteger drainedToNotify = new AtomicInteger(0);
        tracked.compute(target.targetId(), (id, prev) -> {
            if (prev == null) {
                // First observation: record only, NEVER alert (a server restart on
                // an empty folder must not fire; a non-empty folder becomes the peak).
                return new OutboxTrackState(count, count == 0);
            }
            if (count > 0) {
                int newPeak = Math.max(prev.peakCount(), count);
                return new OutboxTrackState(newPeak, false);
            }
            // count == 0: drained — transition atomically first, notify outside the map lock.
            if (!prev.notifiedDrained() && prev.peakCount() > 0) {
                drainedToNotify.set(prev.peakCount());
                return new OutboxTrackState(0, true);
            }
            return prev;
        });
        int drained = drainedToNotify.get();
        if (drained > 0) {
            webhookAlertService.notifyOutboxDrained(target.ownerUserId(), target.label(), drained);
            log.info("Outbox target {} drained ({} files synced); notification dispatched",
                    target.targetId(), drained);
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
            throw new IllegalStateException("Outbox channel config is unreadable");
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child.asText();
    }
}
