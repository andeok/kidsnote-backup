package com.kidsnote.backup.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.kidsnote.backup.client.KidsnoteApiClient;
import com.kidsnote.backup.client.KidsnoteReportImage;
import com.kidsnote.backup.client.SessionExpiredException;
import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.SourceStatus;
import com.kidsnote.backup.repository.CollectedPhotoRepository;
import com.kidsnote.backup.repository.DeliveryJobRepository;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.repository.KidsnoteSourceRepository;
import com.kidsnote.backup.util.CryptoException;
import com.kidsnote.backup.util.CryptoService;
import com.kidsnote.backup.util.ExifNormalizer;

/**
 * Collection engine (SPEC.md 5.1): iterates ACTIVE kidsnote sources
 * sequentially, paces requests (15-45s random between sources, 500-1500ms
 * random jitter before each image download via {@link Sleeper}), downloads
 * new images into the staging dir, corrects EXIF DateTimeOriginal, and
 * persists photo + per-target PENDING jobs in ONE transaction.
 *
 * <p>Isolation (AGENTS.md 2.3, 4장 시나리오 #1): a {@link SessionExpiredException}
 * flips that source to EXPIRED and is contained; any other runtime failure of
 * one source (or one image) never stops the remaining sources/images.
 * Decrypted session material is never logged.</p>
 */
@Service
public class KidsnoteCollectionService {

    private static final Logger log = LoggerFactory.getLogger(KidsnoteCollectionService.class);

    private final KidsnoteSourceRepository sourceRepository;
    private final DeliveryTargetRepository targetRepository;
    private final CollectedPhotoRepository photoRepository;
    private final DeliveryJobRepository jobRepository;
    private final KidsnoteApiClient kidsnoteApiClient;
    private final CryptoService cryptoService;
    private final ExifNormalizer exifNormalizer;
    private final BackupProperties properties;
    private final Sleeper sleeper;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final Path stagingDir;

    public KidsnoteCollectionService(
            KidsnoteSourceRepository sourceRepository,
            DeliveryTargetRepository targetRepository,
            CollectedPhotoRepository photoRepository,
            DeliveryJobRepository jobRepository,
            KidsnoteApiClient kidsnoteApiClient,
            CryptoService cryptoService,
            ExifNormalizer exifNormalizer,
            BackupProperties properties,
            Sleeper sleeper,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.sourceRepository = sourceRepository;
        this.targetRepository = targetRepository;
        this.photoRepository = photoRepository;
        this.jobRepository = jobRepository;
        this.kidsnoteApiClient = kidsnoteApiClient;
        this.cryptoService = cryptoService;
        this.exifNormalizer = exifNormalizer;
        this.properties = properties;
        this.sleeper = sleeper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.stagingDir = properties.getStagingDir().toAbsolutePath().normalize();
    }

    public CollectionSummary collectActiveSources() {
        int sourcesVisited = 0;
        int photosCollected = 0;
        int sourcesExpired = 0;
        try {
            Files.createDirectories(stagingDir);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create staging directory", e);
        }

        List<KidsnoteSource> sources = sourceRepository.findByStatus(SourceStatus.ACTIVE);
        boolean first = true;
        for (KidsnoteSource source : sources) {
            if (!first) {
                sleepRandom(properties.getSourceDelayMinMs(), properties.getSourceDelayMaxMs());
            }
            first = false;
            sourcesVisited++;
            try {
                photosCollected += processSource(source);
            } catch (SessionExpiredException e) {
                // AGENTS.md 4장 시나리오 #1: mark EXPIRED, isolate, continue with next source.
                sourceRepository.updateStatus(source.sourceId(), SourceStatus.EXPIRED);
                sourceRepository.updateLastCheckedAt(source.sourceId(), clock.instant());
                sourcesExpired++;
                log.warn("Kidsnote source {} session expired; marked EXPIRED (isolated)", source.sourceId());
            } catch (RuntimeException e) {
                // Any other failure of this source must not stop the other users' collection.
                log.warn("Collection of source {} failed (isolated): {}", source.sourceId(), safeMessage(e));
            }
        }
        return new CollectionSummary(sourcesVisited, photosCollected, sourcesExpired);
    }

    private int processSource(KidsnoteSource source) {
        // Decrypted values are secrets: local scope only, never logged.
        String childId;
        String sessionId;
        try {
            childId = cryptoService.decrypt(source.encryptedChildId());
            sessionId = cryptoService.decrypt(source.encryptedSessionId());
        } catch (CryptoException e) {
            // Unreadable session material: the source cannot work until re-linked.
            throw new SessionExpiredException();
        }

        List<KidsnoteReportImage> images = kidsnoteApiClient.fetchReportImages(sessionId, childId);
        int collected = 0;
        for (KidsnoteReportImage image : images) {
            if (photoRepository.findBySourceIdAndImageId(source.sourceId(), image.imageId()).isPresent()) {
                continue; // already collected: skip (UNIQUE(source_id, image_id))
            }
            sleepRandom(properties.getImageDelayMinMs(), properties.getImageDelayMaxMs());
            Path stagingFile = stagingDir.resolve(stagingFileName(image));
            try {
                kidsnoteApiClient.downloadImage(image.imageUrl(), stagingFile);
                exifNormalizer.normalize(stagingFile, image.takenAt());
                boolean inserted = persistPhotoWithJobs(source, image, stagingFile);
                if (inserted) {
                    collected++;
                } else {
                    // Lost an insert race: the pair already existed — remove the orphan file.
                    deleteQuietly(stagingFile);
                }
            } catch (RuntimeException e) {
                // One bad image must not abort the rest of this source.
                deleteQuietly(stagingFile);
                log.warn("Image {} of source {} failed (isolated): {}",
                        image.imageId(), source.sourceId(), safeMessage(e));
            }
        }
        sourceRepository.updateLastCheckedAt(source.sourceId(), clock.instant());
        return collected;
    }

    /**
     * Single transaction: insert the photo (idempotent) and one PENDING job per
     * enabled subscribed target. Any DB failure rolls back and the caller
     * deletes the orphaned staging file.
     *
     * @return true when the photo row was newly inserted
     */
    private boolean persistPhotoWithJobs(KidsnoteSource source, KidsnoteReportImage image, Path stagingFile) {
        CollectedPhoto toInsert = new CollectedPhoto(
                0,
                source.sourceId(),
                image.reportId(),
                image.imageId(),
                image.takenAt(),
                stagingFile.getFileName().toString(),
                stagingFile.toAbsolutePath().toString(),
                null);
        Boolean inserted = transactionTemplate.execute(status -> {
            Optional<CollectedPhoto> saved = photoRepository.insertOrIgnore(toInsert);
            if (saved.isEmpty()) {
                return false;
            }
            Instant now = clock.instant();
            for (DeliveryTarget target : targetRepository.findEnabledBySourceId(source.sourceId())) {
                jobRepository.insertPendingIfAbsent(saved.get().photoId(), target.targetId(), now);
            }
            return true;
        });
        return Boolean.TRUE.equals(inserted);
    }

    private void sleepRandom(long minMs, long maxMs) {
        long min = Math.max(0L, minMs);
        long max = Math.max(min, maxMs);
        long delay = min + (max > min ? ThreadLocalRandom.current().nextLong(max - min + 1) : 0L);
        try {
            sleeper.sleepMillis(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while pacing collection", e);
        }
    }

    /** Unique staging file name per image; path separators stripped. */
    private static String stagingFileName(KidsnoteReportImage image) {
        String original = image.originalFileName();
        if (original == null || original.isBlank()) {
            original = "image.jpg";
        }
        return sanitize(image.imageId()) + "-" + sanitize(original);
    }

    private static String sanitize(String value) {
        String cleaned = value.replace('\\', '_').replace('/', '_').replace("..", "__");
        return cleaned.isBlank() ? "x" : cleaned;
    }

    private static String safeMessage(Throwable e) {
        String message = e.getMessage();
        String base = message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
        return base.replace('\n', ' ').replace('\r', ' ');
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // best effort
        }
    }
}
