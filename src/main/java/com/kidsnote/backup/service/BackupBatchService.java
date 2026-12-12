package com.kidsnote.backup.service;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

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

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<BatchRunSummary> lastSummary = new AtomicReference<>(null);

    private final ExecutorService manualExecutor;

    private final KidsnoteCollectionService collectionService;
    private final PhotoDeliveryService deliveryService;
    private final StagingCleanupService cleanupService;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public BackupBatchService(
            KidsnoteCollectionService collectionService,
            PhotoDeliveryService deliveryService,
            StagingCleanupService cleanupService,
            Clock clock) {
        this(collectionService, deliveryService, cleanupService, clock, Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "kidsnote-manual-batch");
            thread.setDaemon(true);
            return thread;
        }));
    }

    /** Test-visible constructor: lets tests inject an executor that rejects submissions. */
    BackupBatchService(
            KidsnoteCollectionService collectionService,
            PhotoDeliveryService deliveryService,
            StagingCleanupService cleanupService,
            Clock clock,
            ExecutorService manualExecutor) {
        this.collectionService = collectionService;
        this.deliveryService = deliveryService;
        this.cleanupService = cleanupService;
        this.clock = clock;
        this.manualExecutor = manualExecutor;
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
        BatchRunSummary summary = runBatch();
        if (summary.executed()) {
            log.info("Scheduled batch finished: {}", summary);
        }
    }

    /**
     * Runs one full batch (collect -> deliver -> cleanup). Concurrent calls
     * are collapsed: only the first caller executes, the others get an
     * {@code executed=false} summary immediately. Synchronous — used by the
     * scheduled triggers (Phase 3 compatible). Equivalent to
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
        Instant now = clock.instant();
        if (!running.compareAndSet(false, true)) {
            log.warn("A batch is already running; skipping this trigger");
            return BatchRunSummary.skipped(now);
        }
        try {
            BatchRunSummary summary = doRunBatch(sinceInclusive);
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
        if (!running.compareAndSet(false, true)) {
            return false;
        }
        try {
            manualExecutor.submit(() -> {
                try {
                    lastSummary.set(doRunBatch(sinceInclusive));
                } catch (RuntimeException e) {
                    // Never leak exception details (they can embed channel error content):
                    // class name only, same pattern as the batch services.
                    log.error("Manual batch run failed ({})", e.getClass().getSimpleName());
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
        Instant startedAt = clock.instant();
        CollectionSummary collection = collectionService.collectActiveSources(sinceInclusive);
        DeliverySummary delivery = deliveryService.deliverDueJobs();
        CleanupSummary cleanup = cleanupService.cleanup();
        Instant finishedAt = clock.instant();
        return new BatchRunSummary(true, startedAt, finishedAt, collection, delivery, cleanup);
    }

    /** Snapshot for the admin status endpoint. */
    public record BatchStatus(boolean running, BatchRunSummary lastSummary) {
    }
}
