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

/**
 * Staging cleanup (SPEC.md 5.3, AGENTS.md 4장 시나리오 #2/#3):
 * <ul>
 *   <li>photos whose subscribed jobs are ALL SUCCESS: delete the staging file
 *       and clear {@code staging_path} (scenario #3);</li>
 *   <li>unfinished photos older than {@code stagingRetentionDays} (14):
 *       expire their open jobs, force-delete the staging file and clear
 *       {@code staging_path} (free-VM disk protection).</li>
 * </ul>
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
            Path staging = Paths.get(photo.stagingPath());
            try {
                Files.deleteIfExists(staging);
                photoRepository.clearStagingPath(photo.photoId());
                deleted++;
            } catch (IOException e) {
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
            jobRepository.markExpiredByPhotoId(photo.photoId(), expireReason, now);
            try {
                Files.deleteIfExists(Paths.get(photo.stagingPath()));
            } catch (IOException e) {
                log.warn("Could not force-delete staging file of photo {}: {}",
                        photo.photoId(), e.getClass().getSimpleName());
            }
            photoRepository.clearStagingPath(photo.photoId());
            expired++;
            log.info("Force-expired photo {} after {} days", photo.photoId(), properties.getStagingRetentionDays());
        }
        return new CleanupSummary(deleted, expired);
    }
}
