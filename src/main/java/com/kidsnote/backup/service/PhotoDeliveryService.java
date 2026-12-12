package com.kidsnote.backup.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.kidsnote.backup.channel.DeliveryChannelHandler;
import com.kidsnote.backup.channel.DeliveryChannelRegistry;
import com.kidsnote.backup.channel.DeliveryException;
import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryJob;
import com.kidsnote.backup.domain.DeliveryJobStatus;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.repository.CollectedPhotoRepository;
import com.kidsnote.backup.repository.DeliveryJobRepository;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.util.BatchInterruptedException;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoException;
import com.kidsnote.backup.util.CryptoService;

/**
 * Delivery engine (SPEC.md 5.2, AGENTS.md 2.3): polls due jobs and delivers
 * them sequentially through the {@link DeliveryChannelRegistry}.
 *
 * <p>Short-circuit + deferred errors (review H-4): when a target hits
 * AUTH_FAILED, QUOTA_FULL or has an unreadable (CryptoException) config, the
 * target status flips immediately and every remaining job of that target in
 * the same batch is skipped WITHOUT calling the handler. The failing job is
 * NOT failed/expired and consumes NO retry budget: it is put back to PENDING
 * via {@link DeliveryJobRepository#recordDeferredError}, so once the user
 * re-authenticates (target back to ACTIVE) all its jobs are due immediately —
 * no backoff wait, no budget spent. RETRYABLE failures use exponential
 * backoff {@code min(10min * 2^retryCount, 24h)} and expire after
 * {@code maxRetryCount} attempts. Job/target failures are fully isolated,
 * except {@link BatchInterruptedException} which aborts the batch (H-5).
 * {@code last_error} only ever stores a short, sanitized, stack-trace-free
 * summary; unexpected RuntimeExceptions are recorded as a static
 * {@code "Unexpected error (<type>)"} summary (M-9).</p>
 */
@Service
public class PhotoDeliveryService {

    private static final Logger log = LoggerFactory.getLogger(PhotoDeliveryService.class);

    private static final int MAX_ERROR_LENGTH = 200;
    private static final long BASE_BACKOFF_MINUTES = 10L;
    private static final long MAX_BACKOFF_MINUTES = 24L * 60L;

    private final DeliveryJobRepository jobRepository;
    private final CollectedPhotoRepository photoRepository;
    private final DeliveryTargetRepository targetRepository;
    private final DeliveryChannelRegistry registry;
    private final CryptoService cryptoService;
    private final BackupProperties properties;
    private final Clock clock;
    /** Nullable: legacy constructor (kept for existing tests) delegates with null = no alerts. */
    private final WebhookAlertService webhookAlertService;

    /** Legacy constructor kept for the existing unit tests — no alert webhook (no-op). */
    public PhotoDeliveryService(
            DeliveryJobRepository jobRepository,
            CollectedPhotoRepository photoRepository,
            DeliveryTargetRepository targetRepository,
            DeliveryChannelRegistry registry,
            CryptoService cryptoService,
            BackupProperties properties,
            Clock clock) {
        this(jobRepository, photoRepository, targetRepository, registry, cryptoService, properties, clock, null);
    }

    @Autowired
    public PhotoDeliveryService(
            DeliveryJobRepository jobRepository,
            CollectedPhotoRepository photoRepository,
            DeliveryTargetRepository targetRepository,
            DeliveryChannelRegistry registry,
            CryptoService cryptoService,
            BackupProperties properties,
            Clock clock,
            WebhookAlertService webhookAlertService) {
        this.jobRepository = jobRepository;
        this.photoRepository = photoRepository;
        this.targetRepository = targetRepository;
        this.registry = registry;
        this.cryptoService = cryptoService;
        this.properties = properties;
        this.clock = clock;
        this.webhookAlertService = webhookAlertService;
    }

    public DeliverySummary deliverDueJobs() {
        Instant now = clock.instant();
        List<DeliveryJob> jobs = jobRepository.findDueJobs(now, properties.getMaxRetryCount());
        Set<Long> shortCircuitedTargets = new HashSet<>();
        int processed = 0;
        int succeeded = 0;
        int failed = 0;
        int skipped = 0;

        for (DeliveryJob job : jobs) {
            // H-5: an interrupted batch thread aborts immediately, never swallowed.
            if (Thread.currentThread().isInterrupted()) {
                throw new BatchInterruptedException();
            }
            if (shortCircuitedTargets.contains(job.targetId())) {
                // Same batch, broken target: do not call the handler again.
                skipped++;
                continue;
            }
            processed++;
            boolean shortCircuit = deliverOne(job, now);
            if (shortCircuit) {
                shortCircuitedTargets.add(job.targetId());
            }
            // recount from the DB state to stay truthful
            DeliveryJob reloaded = jobRepository.findById(job.jobId()).orElse(job);
            if (reloaded.status() == DeliveryJobStatus.SUCCESS) {
                succeeded++;
            } else {
                failed++;
            }
        }
        return new DeliverySummary(processed, succeeded, failed, skipped);
    }

    /**
     * Delivers a single job. Throws {@link BatchInterruptedException} through
     * (never swallowed); every other failure is isolated to this job.
     *
     * @return {@code true} when the target was short-circuited (AUTH_FAILED /
     *         QUOTA_FULL / unreadable config) and its remaining jobs in this
     *         batch must be skipped without calling the handler
     */
    private boolean deliverOne(DeliveryJob job, Instant now) {
        try {
            Optional<CollectedPhoto> photoOpt = photoRepository.findById(job.photoId());
            Optional<DeliveryTarget> targetOpt = targetRepository.findById(job.targetId());
            if (photoOpt.isEmpty() || targetOpt.isEmpty()) {
                jobRepository.markExpired(job.jobId(), "Referenced photo or target no longer exists", now);
                return false;
            }
            CollectedPhoto photo = photoOpt.get();
            DeliveryTarget target = targetOpt.get();

            Path stagingFile = photo.stagingPath() == null ? null : Paths.get(photo.stagingPath());
            if (stagingFile == null || !Files.isRegularFile(stagingFile)) {
                // Unrecoverable: the bytes are gone, retrying can never succeed.
                jobRepository.markExpired(job.jobId(), "Staging file is missing; delivery is unrecoverable", now);
                return false;
            }

            String decryptedConfig;
            try {
                decryptedConfig = CryptoContexts.decrypt(cryptoService, target.encryptedConfigJson());
            } catch (CryptoException e) {
                // H-4: unreadable config -> target AUTH_FAILED, job deferred as
                // PENDING (no retry budget), remaining jobs of this target skipped.
                targetRepository.updateStatus(target.targetId(), TargetStatus.AUTH_FAILED);
                jobRepository.recordDeferredError(job.jobId(), "Delivery target config is unreadable", now);
                log.warn("Target {} config unreadable; AUTH_FAILED, deferred job stays PENDING", target.targetId());
                notifyTargetFailed(target, TargetStatus.AUTH_FAILED);
                return true;
            }

            DeliveryChannelHandler handler;
            try {
                handler = registry.getHandler(target.channelType());
            } catch (DeliveryException e) {
                // Unsupported channel: unrecoverable for this job.
                jobRepository.markExpired(job.jobId(), safeError(e), now);
                return false;
            }

            try {
                handler.deliver(target, decryptedConfig, photo, stagingFile);
                jobRepository.markSuccess(job.jobId(), now);
                return false;
            } catch (DeliveryException e) {
                String safeError = safeError(e);
                switch (e.category()) {
                    case AUTH_FAILED -> {
                        targetRepository.updateStatus(target.targetId(), TargetStatus.AUTH_FAILED);
                        jobRepository.recordDeferredError(job.jobId(), safeError, now);
                        log.warn("Target {} AUTH_FAILED; deferring its jobs and short-circuiting the batch",
                                target.targetId());
                        notifyTargetFailed(target, TargetStatus.AUTH_FAILED);
                        return true;
                    }
                    case QUOTA_FULL -> {
                        targetRepository.updateStatus(target.targetId(), TargetStatus.QUOTA_FULL);
                        jobRepository.recordDeferredError(job.jobId(), safeError, now);
                        log.warn("Target {} QUOTA_FULL; deferring its jobs and short-circuiting the batch",
                                target.targetId());
                        notifyTargetFailed(target, TargetStatus.QUOTA_FULL);
                        return true;
                    }
                    default -> {
                        if (job.retryCount() + 1 >= properties.getMaxRetryCount()) {
                            jobRepository.markExpired(job.jobId(), safeError, now);
                        } else {
                            jobRepository.markRetryableFailure(
                                    job.jobId(), nextRetryAt(now, job.retryCount()), safeError, now);
                        }
                        return false;
                    }
                }
            }
        } catch (BatchInterruptedException e) {
            throw e;
        } catch (RuntimeException e) {
            // Unexpected failure: isolate this job, treat as retryable, never stop the batch.
            // M-9: record a static summary only — e.getMessage() may contain sensitive detail.
            String safeError = unexpectedErrorSummary(e);
            log.warn("Delivery of job {} failed unexpectedly (isolated): {}", job.jobId(), safeError);
            if (job.retryCount() + 1 >= properties.getMaxRetryCount()) {
                jobRepository.markExpired(job.jobId(), safeError, now);
            } else {
                jobRepository.markRetryableFailure(job.jobId(), nextRetryAt(now, job.retryCount()), safeError, now);
            }
            return false;
        }
    }

    /** Best-effort messenger alert on AUTH_FAILED / QUOTA_FULL transitions (fully isolated). */
    private void notifyTargetFailed(DeliveryTarget target, TargetStatus status) {
        if (webhookAlertService != null) {
            webhookAlertService.notifyTargetFailed(
                    target.ownerUserId(), target.label(), target.channelType().name(), status);
        }
    }

    /** Exponential backoff: min(10min * 2^retryCount, 24h). */
    private static Instant nextRetryAt(Instant now, int retryCount) {
        long shift = Math.min(Math.max(retryCount, 0), 20);
        long minutes = Math.min(BASE_BACKOFF_MINUTES * (1L << shift), MAX_BACKOFF_MINUTES);
        return now.plus(Duration.ofMinutes(minutes));
    }

    /** Short, single-line, stack-trace-free, length-capped error summary. */
    static String safeError(Throwable e) {
        String message = e.getMessage();
        String base = message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
        return cap(base);
    }

    /** M-9: static summary for unexpected RuntimeExceptions — never the raw message. */
    static String unexpectedErrorSummary(Throwable e) {
        return cap("Unexpected error (" + e.getClass().getSimpleName() + ")");
    }

    private static String cap(String base) {
        String flattened = base.replace('\n', ' ').replace('\r', ' ').trim();
        return flattened.length() > MAX_ERROR_LENGTH ? flattened.substring(0, MAX_ERROR_LENGTH) : flattened;
    }
}
