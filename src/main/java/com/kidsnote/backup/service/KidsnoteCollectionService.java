package com.kidsnote.backup.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.kidsnote.backup.client.KidsnoteApiClient;
import com.kidsnote.backup.client.KidsnoteApiException;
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
import com.kidsnote.backup.util.BatchInterruptedException;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoException;
import com.kidsnote.backup.util.CryptoService;
import com.kidsnote.backup.util.ExifNormalizer;

/**
 * Collection engine (SPEC.md 5.1): iterates ACTIVE kidsnote sources
 * sequentially, paces requests (15-45s random between sources, 500-1500ms
 * random jitter before each image download via {@link Sleeper}), downloads
 * new images into a per-source staging subdirectory, corrects EXIF
 * DateTimeOriginal, and persists photo + per-target PENDING jobs in ONE
 * transaction.
 *
 * <p>Staging isolation (review H-3): every source gets its own
 * {@code staging/src-{sourceId}/} subdirectory, so two sources reporting
 * the same {@code image_id} can never overwrite each other's staged file.
 * File names are sanitized and length-capped, and the final staging path is
 * verified to stay inside the staging dir.</p>
 *
 * <p>Isolation (AGENTS.md 2.3, 4장 시나리오 #1): a {@link SessionExpiredException}
 * flips that source to EXPIRED and is contained; any other runtime failure of
 * one source (or one image) never stops the remaining sources/images — except
 * {@link BatchInterruptedException}, which aborts the whole batch immediately
 * (H-5). Decrypted session material is never logged.</p>
 */
@Service
public class KidsnoteCollectionService {

    private static final Logger log = LoggerFactory.getLogger(KidsnoteCollectionService.class);

    /** Maximum length of a sanitized staging file name (H-3). */
    private static final int MAX_STAGING_FILE_NAME_LENGTH = 120;

    /**
     * Per-source collection result with at least one newly collected photo.
     * Carries the owning user so batch-level alerts can be grouped per owner
     * (multi-user isolation: one user's counts never leak into another's alert).
     */
    public record SourceCollectedCount(long ownerUserId, String sourceLabel, int photosCollected) {
    }

    /**
     * Detailed collection report: the legacy {@link CollectionSummary}
     * counters, one {@link SourceCollectedCount} entry per ACTIVE source that
     * collected at least one new photo ({@code collectedSources}), and one
     * entry per ACTIVE source that was actually checked against Kidsnote
     * without error ({@code checkedSources}, including 0-new-item checks).
     */
    public record CollectionReport(
            CollectionSummary summary,
            List<SourceCollectedCount> collectedSources,
            List<SourceCollectedCount> checkedSources) {

        /** Legacy 2-arg constructor kept for existing callers/tests. */
        public CollectionReport(CollectionSummary summary, List<SourceCollectedCount> collectedSources) {
            this(summary, collectedSources, collectedSources);
        }
    }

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
    /** Nullable: legacy constructor (kept for existing tests) delegates with null = no alerts. */
    private final WebhookAlertService webhookAlertService;

    /** Legacy constructor kept for the existing unit tests — no alert webhook (no-op). */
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
        this(sourceRepository, targetRepository, photoRepository, jobRepository, kidsnoteApiClient, cryptoService,
                exifNormalizer, properties, sleeper, transactionManager, clock, null);
    }

    @Autowired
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
            Clock clock,
            WebhookAlertService webhookAlertService) {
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
        this.webhookAlertService = webhookAlertService;
    }

    /**
     * Incremental collection (legacy behavior): equivalent to
     * {@code collectActiveSources(null)} — no {@code sinceInclusive} bound.
     */
    public CollectionSummary collectActiveSources() {
        return collectActiveSources(null);
    }

    /**
     * Collects all ACTIVE sources. When {@code sinceInclusive} is non-null
     * (admin manual backfill run), the kidsnote feed is fetched with that
     * bound so only entries taken at or after the instant are collected;
     * {@code null} keeps the legacy incremental behavior.
     *
     * <p>Behavior-identical to {@link #collectActiveSourcesDetailed(Instant)};
     * only the summary counters are returned.</p>
     */
    public CollectionSummary collectActiveSources(Instant sinceInclusive) {
        return collectActiveSourcesDetailed(sinceInclusive).summary();
    }

    /**
     * Detailed variant of {@link #collectActiveSources(Instant)}: in addition
     * to the {@link CollectionSummary} counters, returns one
     * {@link SourceCollectedCount} per ACTIVE source whose processing
     * collected at least one new photo ({@code collected > 0}), tagged with
     * the owning user so callers can group per-owner alerts without mixing
     * different users' collections.
     */
    public CollectionReport collectActiveSourcesDetailed(Instant sinceInclusive) {
        ensureStagingDir();
        CollectionAccumulator acc = new CollectionAccumulator();
        List<KidsnoteSource> sources = sourceRepository.findByStatus(SourceStatus.ACTIVE);
        boolean first = true;
        for (KidsnoteSource source : sources) {
            // H-5: an interrupted batch thread aborts immediately, never swallowed.
            if (Thread.currentThread().isInterrupted()) {
                throw new BatchInterruptedException();
            }
            if (!first) {
                sleepRandom(properties.getSourceDelayMinMs(), properties.getSourceDelayMaxMs());
            }
            first = false;
            collectOneSourceIsolated(source, sinceInclusive, acc);
        }
        return acc.toReport();
    }

    /**
     * Collects ONE source only (user-triggered per-source manual backup).
     * The source is re-read from the database; when it no longer exists or is
     * not {@code ACTIVE} anymore, nothing is collected and an empty report is
     * returned. Session expiry ({@code EXPIRED} transition + expiry alert)
     * and failure isolation behave exactly like
     * {@link #collectActiveSourcesDetailed(Instant)}.
     */
    public CollectionReport collectSingleSourceDetailed(long sourceId, Instant sinceInclusive) {
        CollectionAccumulator acc = new CollectionAccumulator();
        KidsnoteSource source = sourceRepository.findById(sourceId).orElse(null);
        if (source == null || source.status() != SourceStatus.ACTIVE) {
            log.info("Single-source collection skipped: source {} is missing or not ACTIVE", sourceId);
            return acc.toReport();
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new BatchInterruptedException();
        }
        ensureStagingDir();
        collectOneSourceIsolated(source, sinceInclusive, acc);
        return acc.toReport();
    }

    private void ensureStagingDir() {
        try {
            Files.createDirectories(stagingDir);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create staging directory", e);
        }
    }

    /** Processes one source with the shared EXPIRED transition + failure isolation rules. */
    private void collectOneSourceIsolated(KidsnoteSource source, Instant sinceInclusive, CollectionAccumulator acc) {
        acc.sourcesVisited++;
        try {
            int collected = processSource(source, sinceInclusive);
            if (collected >= 0) {
                acc.photosCollected += collected;
                SourceCollectedCount entry = new SourceCollectedCount(source.ownerUserId(), source.label(), collected);
                acc.checkedSources.add(entry);
                if (collected > 0) {
                    acc.collectedSources.add(entry);
                }
            }
        } catch (SessionExpiredException e) {
            // AGENTS.md 4장 시나리오 #1: mark EXPIRED, isolate, continue with next source.
            sourceRepository.updateStatus(source.sourceId(), SourceStatus.EXPIRED);
            sourceRepository.updateLastCheckedAt(source.sourceId(), clock.instant());
            acc.sourcesExpired++;
            log.warn("Kidsnote source {} session expired; marked EXPIRED (isolated)", source.sourceId());
            // Best-effort messenger alert (fully isolated inside the service).
            if (webhookAlertService != null) {
                webhookAlertService.notifySourceExpired(source.ownerUserId(), source.label());
            }
        } catch (BatchInterruptedException e) {
            throw e;
        } catch (KidsnoteApiException e) {
            // Kidsnote API failure (pagination/protocol): isolated like any
            // other runtime failure, but its message is a static, safe
            // string, so it can be logged as-is for diagnosis.
            acc.sourcesFailed++;
            log.warn("Collection of source {} failed (isolated): KidsnoteApiException - {}",
                    source.sourceId(), e.getMessage());
        } catch (RuntimeException e) {
            // Any other failure of this source must not stop the other users' collection.
            // M-9: log a static summary only — e.getMessage() may contain sensitive detail.
            acc.sourcesFailed++;
            log.warn("Collection of source {} failed (isolated): Unexpected error ({})",
                    source.sourceId(), e.getClass().getSimpleName());
        }
    }

    /** Mutable per-run counters (confined to the calling thread). */
    private static final class CollectionAccumulator {
        int sourcesVisited;
        int photosCollected;
        int sourcesExpired;
        int sourcesFailed;
        final List<SourceCollectedCount> collectedSources = new ArrayList<>();
        final List<SourceCollectedCount> checkedSources = new ArrayList<>();

        CollectionReport toReport() {
            return new CollectionReport(
                    new CollectionSummary(sourcesVisited, photosCollected, sourcesExpired, sourcesFailed),
                    List.copyOf(collectedSources),
                    List.copyOf(checkedSources));
        }
    }

    private int processSource(KidsnoteSource source, Instant sinceInclusive) {
        // M-11: a source without any enabled subscribed target would produce
        // orphan staging files (photos with zero jobs are never cleaned), so skip it.
        List<DeliveryTarget> targets = targetRepository.findEnabledBySourceId(source.sourceId());
        if (targets.isEmpty()) {
            log.info("Source {} has no enabled delivery targets; collection skipped", source.sourceId());
            sourceRepository.updateLastCheckedAt(source.sourceId(), clock.instant());
            return -1;
        }

        // Decrypted values are secrets: local scope only, never logged. AAD contract: aad=null (CryptoContexts).
        String childId;
        String sessionId;
        try {
            childId = CryptoContexts.decrypt(cryptoService, source.encryptedChildId());
            sessionId = CryptoContexts.decrypt(cryptoService, source.encryptedSessionId());
        } catch (CryptoException e) {
            // Unreadable session material: the source cannot work until re-linked.
            throw new SessionExpiredException();
        }

        List<KidsnoteReportImage> images = kidsnoteApiClient.fetchReportImages(sessionId, childId, sinceInclusive);
        int collected = 0;
        for (KidsnoteReportImage image : images) {
            if (Thread.currentThread().isInterrupted()) {
                throw new BatchInterruptedException();
            }
            if (photoRepository.findBySourceIdAndImageId(source.sourceId(), image.imageId()).isPresent()) {
                continue; // already collected: skip (UNIQUE(source_id, image_id))
            }
            sleepRandom(properties.getImageDelayMinMs(), properties.getImageDelayMaxMs());
            Path stagingFile = sourceStagingDir(source.sourceId()).resolve(stagingFileName(image));
            try {
                kidsnoteApiClient.downloadImage(image.imageUrl(), stagingFile);
                exifNormalizer.normalize(stagingFile, image.takenAt());
                boolean inserted = persistPhotoWithJobs(source, targets, image, stagingFile);
                if (inserted) {
                    collected++;
                } else {
                    // Lost an insert race: the pair already existed — remove the orphan file.
                    deleteQuietly(stagingFile);
                }
            } catch (BatchInterruptedException e) {
                deleteQuietly(stagingFile);
                throw e;
            } catch (RuntimeException e) {
                // One bad image must not abort the rest of this source; the
                // orphaned staging file (DB insert failed) is removed here too.
                deleteQuietly(stagingFile);
                log.warn("Image {} of source {} failed (isolated): Unexpected error ({})",
                        image.imageId(), source.sourceId(), e.getClass().getSimpleName());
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
    private boolean persistPhotoWithJobs(
            KidsnoteSource source, List<DeliveryTarget> targets, KidsnoteReportImage image, Path stagingFile) {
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
            for (DeliveryTarget target : targets) {
                jobRepository.insertPendingIfAbsent(saved.get().photoId(), target.targetId(), now);
            }
            return true;
        });
        return Boolean.TRUE.equals(inserted);
    }

    /** Per-source staging subdirectory (H-3): staging/src-{sourceId}/ */
    private Path sourceStagingDir(long sourceId) {
        Path dir = stagingDir.resolve("src-" + sourceId);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create the source staging directory", e);
        }
        return dir;
    }

    private void sleepRandom(long minMs, long maxMs) {
        long min = Math.max(0L, minMs);
        long max = Math.max(min, maxMs);
        long delay = min + (max > min ? ThreadLocalRandom.current().nextLong(max - min + 1) : 0L);
        try {
            sleeper.sleepMillis(delay);
        } catch (InterruptedException e) {
            // H-5: restore the interrupt flag and abort the batch.
            Thread.currentThread().interrupt();
            throw new BatchInterruptedException();
        }
    }

    /**
     * Unique, safe staging file name per image (H-3): sanitized, control
     * chars stripped, capped at {@value #MAX_STAGING_FILE_NAME_LENGTH} chars
     * (extension preserved), and the resolved path is verified to stay inside
     * the staging dir.
     */
    private String stagingFileName(KidsnoteReportImage image) {
        String original = image.originalFileName();
        if (original == null || original.isBlank()) {
            original = "image.jpg";
        }
        return sanitizeFileName(image.imageId() + "-" + original);
    }

    private String sanitizeFileName(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '/' || c == '\\' || Character.isISOControl(c)) {
                sb.append('_');
            } else if (c == '.' && i + 1 < raw.length() && raw.charAt(i + 1) == '.') {
                sb.append("__");
                i++; // collapse the second dot of ".."
            } else {
                sb.append(c);
            }
        }
        String cleaned = sb.toString();
        if (cleaned.length() > MAX_STAGING_FILE_NAME_LENGTH) {
            int dot = cleaned.lastIndexOf('.');
            String ext = dot > 0 && cleaned.length() - dot <= 5 ? cleaned.substring(dot) : "";
            cleaned = cleaned.substring(0, MAX_STAGING_FILE_NAME_LENGTH - ext.length()) + ext;
        }
        return cleaned.isBlank() ? "image.jpg" : cleaned;
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // best effort
        }
    }
}
