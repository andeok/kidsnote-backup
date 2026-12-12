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
import org.springframework.stereotype.Service;

import com.kidsnote.backup.channel.DeliveryChannelHandler;
import com.kidsnote.backup.channel.DeliveryChannelRegistry;
import com.kidsnote.backup.channel.DeliveryException;
import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryJob;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.repository.CollectedPhotoRepository;
import com.kidsnote.backup.repository.DeliveryJobRepository;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.util.CryptoException;
import com.kidsnote.backup.util.CryptoService;

/**
 * Delivery engine (SPEC.md 5.2, AGENTS.md 2.3): polls due jobs and delivers
 * them sequentially through the {@link DeliveryChannelRegistry}.
 *
 * <p>Short-circuit: when a target hits AUTH_FAILED or QUOTA_FULL, the target
 * status flips immediately and every remaining job of that target in the same
 * batch is skipped WITHOUT calling the handler. RETRYABLE failures use
 * exponential backoff {@code min(10min * 2^retryCount, 24h)} and expire after
 * {@code maxRetryCount} attempts. Job/target failures are fully isolated.
 * {@code last_error} only ever stores a short, sanitized, stack-trace-free
 * summary.</p>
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

    public PhotoDeliveryService(
            DeliveryJobRepository jobRepository,
            CollectedPhotoRepository photoRepository,
            DeliveryTargetRepository targetRepository,
            DeliveryChannelRegistry registry,
            CryptoService cryptoService,
            BackupProperties properties,
            Clock clock) {
        this.jobRepository = jobRepository;
        this.photoRepository = photoRepository;
        this.targetRepository = targetRepository;
        this.registry = registry;
        this.cryptoService = cryptoService;
        this.properties = properties;
        this.clock = clock;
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
            if (reloaded.status() == com.kidsnote.backup.domain.DeliveryJobStatus.SUCCESS) {
                succeeded++;
            } else {
                failed++;
            }
        }
        return new DeliverySummary(processed, succeeded, failed, skipped);
    }

    /**
     * Delivers a single job.
     *
     * @return {@code true} when the target was short-circuited (AUTH_FAILED /
     *         QUOTA_FULL) and its remaining jobs in this batch must be skipped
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
                decryptedConfig = cryptoService.decrypt(target.encryptedConfigJson());
            } catch (CryptoException e) {
                targetRepository.updateStatus(target.targetId(), TargetStatus.AUTH_FAILED);
                jobRepository.markExpired(job.jobId(), "Delivery target config is unreadable", now);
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
                        jobRepository.markRetryableFailure(job.jobId(), nextRetryAt(now, job.retryCount()), safeError, now);
                        log.warn("Target {} AUTH_FAILED; short-circuiting its remaining jobs in this batch",
                                target.targetId());
                        return true;
                    }
                    case QUOTA_FULL -> {
                        targetRepository.updateStatus(target.targetId(), TargetStatus.QUOTA_FULL);
                        jobRepository.markRetryableFailure(job.jobId(), nextRetryAt(now, job.retryCount()), safeError, now);
                        log.warn("Target {} QUOTA_FULL; short-circuiting its remaining jobs in this batch",
                                target.targetId());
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
        } catch (RuntimeException e) {
            // Unexpected failure: isolate this job, treat as retryable, never stop the batch.
            String safeError = safeError(e);
            log.warn("Delivery of job {} failed unexpectedly (isolated): {}", job.jobId(), safeError);
            if (job.retryCount() + 1 >= properties.getMaxRetryCount()) {
                jobRepository.markExpired(job.jobId(), safeError, now);
            } else {
                jobRepository.markRetryableFailure(job.jobId(), nextRetryAt(now, job.retryCount()), safeError, now);
            }
            return false;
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
        base = base.replace('\n', ' ').replace('\r', ' ').trim();
        return base.length() > MAX_ERROR_LENGTH ? base.substring(0, MAX_ERROR_LENGTH) : base;
    }
}
