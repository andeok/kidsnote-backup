package com.kidsnote.backup.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.repository.CollectedPhotoRepository;
import com.kidsnote.backup.repository.DeliveryJobRepository;
import com.kidsnote.backup.util.BatchInterruptedException;

/**
 * Staging cleanup (SPEC.md 5.3, AGENTS.md 4장 시나리오 #2/#3, review M-8):
 * <ul>
 *   <li>photos whose subscribed jobs are ALL SUCCESS: delete the staging file
 *       and clear {@code staging_path} (scenario #3);</li>
 *   <li>unfinished photos older than {@code stagingRetentionDays} (14):
 *       expire their open jobs (SUCCESS jobs are preserved), force-delete the
 *       staging file and clear {@code staging_path} — but ONLY when the
 *       delete actually succeeded, so a failed deletion keeps the DB tracking
 *       and the next batch retries it.</li>
 * </ul>
 * Every photo is handled in its own try/catch so one failure never stops the
 * rest of the cleanup (except {@link BatchInterruptedException}, which is
 * rethrown).
 */
@Service
public class StagingCleanupService {

    private static final Logger log = LoggerFactory.getLogger(StagingCleanupService.class);

    private final CollectedPhotoRepository photoRepository;
    private final DeliveryJobRepository jobRepository;
    private final BackupProperties properties;
    private final Clock clock;

    public StagingCleanupService(
            CollectedPhotoRepository photoRepository,
            DeliveryJobRepository jobRepository,
            BackupProperties properties,
            Clock clock) {
        this.photoRepository = photoRepository;
        this.jobRepository = jobRepository;
        this.properties = properties;
        this.clock = clock;
    }

    public CleanupSummary cleanup() {
        Instant now = clock.instant();
        int deleted = 0;
        int expired = 0;

        // Scenario #2/#3: only when EVERY job of the photo succeeded.
        for (CollectedPhoto photo : photoRepository.findCleanablePhotos()) {
            if (Thread.currentThread().isInterrupted()) {
                throw new BatchInterruptedException();
            }
            try {
                Files.deleteIfExists(Paths.get(photo.stagingPath()));
                photoRepository.clearStagingPath(photo.photoId());
                deleted++;
            } catch (BatchInterruptedException e) {
                throw e;
            } catch (RuntimeException | IOException e) {
                // Keep the row's staging_path so a later run can retry the deletion.
                log.warn("Could not delete staging file of photo {} (kept for retry): {}",
                        photo.photoId(), e.getClass().getSimpleName());
            }
        }

        // SPEC.md 5.3: 14-day forced cleanup of unfinished photos.
        Instant cutoff = now.minus(Duration.ofDays(properties.getStagingRetentionDays()));
        String expireReason = "Expired after " + properties.getStagingRetentionDays()
                + " days without all deliveries succeeding";
        for (CollectedPhoto photo : photoRepository.findExpiredUnfinishedPhotos(cutoff)) {
            if (Thread.currentThread().isInterrupted()) {
                throw new BatchInterruptedException();
            }
            try {
                jobRepository.markExpiredByPhotoId(photo.photoId(), expireReason, now);
                expired++;
                // M-8: only clear staging_path when the delete succeeded (or the
                // file was already gone); on failure the DB tracking is kept so
                // the next batch retries the deletion.
                try {
                    Files.deleteIfExists(Paths.get(photo.stagingPath()));
                    photoRepository.clearStagingPath(photo.photoId());
                } catch (IOException e) {
                    log.warn("Could not force-delete staging file of photo {} (staging_path kept for retry): {}",
                            photo.photoId(), e.getClass().getSimpleName());
                }
                log.info("Force-expired photo {} after {} days", photo.photoId(), properties.getStagingRetentionDays());
            } catch (BatchInterruptedException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn("Could not force-expire photo {} (kept for retry): {}",
                        photo.photoId(), e.getClass().getSimpleName());
            }
        }
        return new CleanupSummary(deleted, expired);
    }
}
