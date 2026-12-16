package com.kidsnote.backup.service;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Batch orchestrator (SPEC.md 5.1): runs collection -> delivery -> cleanup
 * sequentially, at 15:00 / 15:30 / 18:00 KST on weekdays. An
 * {@link AtomicBoolean} prevents overlapping runs (e.g. a manual trigger
 * racing a scheduled one).
 *
 * <p>H-5: the manual admin trigger ({@link #triggerManualRunAsync()}) never runs
 * the batch on the Tomcat request thread — it only grabs the {@code running}
 * lock and hands the work to a single daemon background thread, so the HTTP
 * call returns immediately (202) and a reverse-proxy 504 cannot happen.</p>
 */
@Service
public class BackupBatchService {

    private static final Logger log = LoggerFactory.getLogger(BackupBatchService.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter KST_TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<BatchRunSummary> lastSummary = new AtomicReference<>(null);

    private final ExecutorService manualExecutor;

    private final KidsnoteCollectionService collectionService;
    private final PhotoDeliveryService deliveryService;
    private final StagingCleanupService cleanupService;
    private final Clock clock;
    /** Nullable: legacy constructors delegate with null = no backup-completed alerts. */
    private final WebhookAlertService webhookAlertService;

    /** Legacy constructor kept for the existing unit tests — no alert webhook (no-op). */
    public BackupBatchService(
            KidsnoteCollectionService collectionService,
            PhotoDeliveryService deliveryService,
            StagingCleanupService cleanupService,
            Clock clock) {
        this(collectionService, deliveryService, cleanupService, clock, defaultManualExecutor(), null);
    }

    /** Test-visible constructor: lets tests inject an executor that rejects submissions. */
    BackupBatchService(
            KidsnoteCollectionService collectionService,
            PhotoDeliveryService deliveryService,
            StagingCleanupService cleanupService,
            Clock clock,
            ExecutorService manualExecutor) {
        this(collectionService, deliveryService, cleanupService, clock, manualExecutor, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BackupBatchService(
            KidsnoteCollectionService collectionService,
            PhotoDeliveryService deliveryService,
            StagingCleanupService cleanupService,
            Clock clock,
            WebhookAlertService webhookAlertService) {
        this(collectionService, deliveryService, cleanupService, clock, defaultManualExecutor(), webhookAlertService);
    }

    /** Test-visible constructor: injects both the manual executor and the alert service. */
    BackupBatchService(
            KidsnoteCollectionService collectionService,
            PhotoDeliveryService deliveryService,
            StagingCleanupService cleanupService,
            Clock clock,
            ExecutorService manualExecutor,
            WebhookAlertService webhookAlertService) {
        this.collectionService = collectionService;
        this.deliveryService = deliveryService;
        this.cleanupService = cleanupService;
        this.clock = clock;
        this.manualExecutor = manualExecutor;
        this.webhookAlertService = webhookAlertService;
    }

    private static ExecutorService defaultManualExecutor() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "kidsnote-manual-batch");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** SPEC.md 5.1: weekdays 15:00 and 18:00 KST. */
    @Scheduled(cron = "0 0 15,18 * * MON-FRI", zone = "Asia/Seoul")
    public void scheduledBatchAfternoon() {
        runScheduled();
    }

    /** SPEC.md 5.1: weekdays 15:30 KST. */
    @Scheduled(cron = "0 30 15 * * MON-FRI", zone = "Asia/Seoul")
    public void scheduledBatchHalfPast() {
        runScheduled();
    }

    private void runScheduled() {
        BatchRunSummary summary = runBatch(null, true);
        if (summary.executed()) {
            log.info("Scheduled batch finished: {}", summary);
        }
    }

    /**
     * Runs one full batch (collect -> deliver -> cleanup). Concurrent calls
     * are collapsed: only the first caller executes, the others get an
     * {@code executed=false} summary immediately. Equivalent to
     * {@code runBatch(null)}: incremental collection, no {@code sinceInclusive} bound.
     */
    public BatchRunSummary runBatch() {
        return runBatch(null);
    }

    /**
     * Runs one full batch, passing {@code sinceInclusive} down to the
     * collection step ({@code null} = legacy incremental collection).
     */
    public BatchRunSummary runBatch(Instant sinceInclusive) {
        return runBatch(sinceInclusive, false);
    }

    private BatchRunSummary runBatch(Instant sinceInclusive, boolean scheduled) {
        Instant now = clock.instant();
        if (!running.compareAndSet(false, true)) {
            log.warn("A batch is already running; skipping this trigger");
            return BatchRunSummary.skipped(now);
        }
        try {
            BatchRunSummary summary = doRunBatch(sinceInclusive, scheduled);
            lastSummary.set(summary);
            return summary;
        } finally {
            running.set(false);
        }
    }

    /**
     * Asynchronous manual trigger (H-5). Equivalent to
     * {@code triggerManualRunAsync(null)}: incremental collection.
     *
     * @return {@code true} when the batch was started; {@code false} when a
     *         batch is already running (caller should answer 409)
     */
    public boolean triggerManualRunAsync() {
        return triggerManualRunAsync(null);
    }

    /**
     * Asynchronous manual trigger (H-5): atomically grabs the {@code running}
     * lock and, when successful, executes the batch on a single background
     * thread while the caller returns immediately. {@code sinceInclusive}
     * ({@code null} = incremental) restricts collection to entries taken at
     * or after the instant (admin backfill run).
     *
     * @return {@code true} when the batch was started; {@code false} when a
     *         batch is already running (caller should answer 409)
     */
    public boolean triggerManualRunAsync(Instant sinceInclusive) {
        return submitLocked(() -> doRunBatch(sinceInclusive), "Manual batch run");
    }

    /**
     * Asynchronous per-source manual trigger (user self-service backup):
     * shares the SAME {@code running} lock and single background thread as
     * the scheduled and admin batches, so the three can never overlap. Only
     * {@code sourceId} is collected (bounded by {@code sinceInclusive},
     * {@code null} = incremental); delivery and cleanup then process all due
     * jobs exactly like a normal batch, followed by the per-owner
     * backup-completed alert and the {@code lastSummary} update.
     *
     * @return {@code true} when the run was started; {@code false} when a
     *         batch is already running (caller should answer 409)
     */
    public boolean triggerManualSourceRunAsync(long sourceId, Instant sinceInclusive) {
        return submitLocked(() -> doRunSingleSource(sourceId, sinceInclusive), "Manual source backup run");
    }

    private boolean submitLocked(java.util.function.Supplier<BatchRunSummary> work, String description) {
        if (!running.compareAndSet(false, true)) {
            return false;
        }
        try {
            manualExecutor.submit(() -> {
                try {
                    lastSummary.set(work.get());
                } catch (RuntimeException e) {
                    // Never leak exception details (they can embed channel error content):
                    // class name only, same pattern as the batch services.
                    log.error("{} failed ({})", description, e.getClass().getSimpleName());
                } finally {
                    running.set(false);
                }
            });
        } catch (RuntimeException e) {
            // e.g. RejectedExecutionException when the executor is already shut
            // down: release the running lock again so GET /api/admin/batch/status
            // does not report a phantom "running" batch, then rethrow.
            running.set(false);
            throw e;
        }
        return true;
    }

    /** Current batch state for {@code GET /api/admin/batch/status}. */
    public BatchStatus status() {
        return new BatchStatus(running.get(), lastSummary.get());
    }

    @PreDestroy
    void shutdownExecutor() {
        manualExecutor.shutdownNow();
    }

    private BatchRunSummary doRunBatch() {
        return doRunBatch(null);
    }

    private BatchRunSummary doRunBatch(Instant sinceInclusive) {
        return doRunBatch(sinceInclusive, false);
    }

    private BatchRunSummary doRunBatch(Instant sinceInclusive, boolean scheduled) {
        Instant startedAt = clock.instant();
        return finishRun(startedAt, collectionService.collectActiveSourcesDetailed(sinceInclusive), scheduled);
    }

    private BatchRunSummary doRunSingleSource(long sourceId, Instant sinceInclusive) {
        Instant startedAt = clock.instant();
        return finishRun(startedAt, collectionService.collectSingleSourceDetailed(sourceId, sinceInclusive), false);
    }

    /** Shared tail of every run: deliver -> cleanup -> per-owner alerts -> summary. */
    private BatchRunSummary finishRun(
            Instant startedAt, KidsnoteCollectionService.CollectionReport report, boolean scheduled) {
        DeliverySummary delivery = deliveryService.deliverDueJobs();
        CleanupSummary cleanup = cleanupService.cleanup();
        Instant finishedAt = clock.instant();
        // Only AFTER delivery and cleanup finished: alert each owner about the
        // new photos collected from THEIR OWN sources (multi-user isolation).
        notifyBackupCompletedPerOwner(report.collectedSources());
        // On weekday scheduled runs, also send a heartbeat "no new media" alert
        // per owner whose checked source(s) all had zero new items, so the user
        // knows the scheduled check actually ran.
        if (scheduled && isWeekdayKst(finishedAt)) {
            notifyNoNewMediaPerOwner(report.checkedSources(), finishedAt);
        }
        return new BatchRunSummary(true, startedAt, finishedAt, report.summary(), delivery, cleanup);
    }

    private static boolean isWeekdayKst(Instant instant) {
        DayOfWeek dow = ZonedDateTime.ofInstant(instant, KST).getDayOfWeek();
        return dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY;
    }

    private void notifyNoNewMediaPerOwner(
            List<KidsnoteCollectionService.SourceCollectedCount> checkedSources, Instant finishedAt) {
        if (webhookAlertService == null || checkedSources == null || checkedSources.isEmpty()) {
            return;
        }
        String checkedTimeKst = ZonedDateTime.ofInstant(finishedAt, KST).format(KST_TIME_FORMAT);
        Map<Long, List<KidsnoteCollectionService.SourceCollectedCount>> byOwner = new LinkedHashMap<>();
        for (KidsnoteCollectionService.SourceCollectedCount entry : checkedSources) {
            byOwner.computeIfAbsent(entry.ownerUserId(), key -> new ArrayList<>()).add(entry);
        }
        for (Map.Entry<Long, List<KidsnoteCollectionService.SourceCollectedCount>> entry : byOwner.entrySet()) {
            try {
                List<KidsnoteCollectionService.SourceCollectedCount> sources = entry.getValue();
                int totalPhotos = sources.stream()
                        .mapToInt(KidsnoteCollectionService.SourceCollectedCount::photosCollected)
                        .sum();
                if (totalPhotos > 0) {
                    continue; // BACKUP_COMPLETED was already sent for this owner
                }
                String sourceSummary = sources.stream()
                        .map(source -> {
                            String label = source.sourceLabel();
                            return (label == null || label.isBlank()) ? "미지정" : label.trim();
                        })
                        .collect(Collectors.joining(", "));
                webhookAlertService.notifyBackupNoNewMedia(entry.getKey(), sourceSummary, checkedTimeKst);
            } catch (Throwable t) {
                if (t instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                log.warn("No-new-media notification for user {} was not delivered (isolated): {}",
                        entry.getKey(), t.getClass().getSimpleName());
            }
        }
    }

    /**
     * Groups the per-source collected counts by owning user (first-seen order
     * preserved) and sends one {@code BACKUP_COMPLETED} alert per owner with
     * only that owner's sources/counts. A run with zero collected photos
     * sends nothing. Any failure is additionally isolated here so the batch
     * summary is never affected (the alert service itself is already
     * best-effort).
     */
    private void notifyBackupCompletedPerOwner(
            List<KidsnoteCollectionService.SourceCollectedCount> collectedSources) {
        if (webhookAlertService == null || collectedSources == null || collectedSources.isEmpty()) {
            return;
        }
        Map<Long, List<KidsnoteCollectionService.SourceCollectedCount>> byOwner = new LinkedHashMap<>();
        for (KidsnoteCollectionService.SourceCollectedCount entry : collectedSources) {
            byOwner.computeIfAbsent(entry.ownerUserId(), key -> new ArrayList<>()).add(entry);
        }
        for (Map.Entry<Long, List<KidsnoteCollectionService.SourceCollectedCount>> entry : byOwner.entrySet()) {
            try {
                List<KidsnoteCollectionService.SourceCollectedCount> sources = entry.getValue();
                int totalPhotos = sources.stream()
                        .mapToInt(KidsnoteCollectionService.SourceCollectedCount::photosCollected)
                        .sum();
                String sourceSummary;
                if (sources.size() == 1) {
                    sourceSummary = sources.get(0).sourceLabel();
                } else {
                    sourceSummary = sources.stream()
                            .map(source -> {
                                String label = source.sourceLabel();
                                String display = (label == null || label.isBlank()) ? "미지정" : label.trim();
                                return display + " " + source.photosCollected() + "장";
                            })
                            .collect(Collectors.joining(", "));
                }
                webhookAlertService.notifyBackupCompleted(entry.getKey(), sourceSummary, totalPhotos);
            } catch (Throwable t) {
                // Extra defense on top of the best-effort alert service:
                // a notification failure must never change the batch summary.
                if (t instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                log.warn("Backup-completed notification for user {} was not delivered (isolated): {}",
                        entry.getKey(), t.getClass().getSimpleName());
            }
        }
    }

    /** Snapshot for the admin status endpoint. */
    public record BatchStatus(boolean running, BatchRunSummary lastSummary) {
    }
}
