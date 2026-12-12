package com.kidsnote.backup.service;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Batch orchestrator (SPEC.md 5.1): runs collection -> delivery -> cleanup
 * sequentially, at 15:00 / 15:30 / 18:00 KST on weekdays. An
 * {@link AtomicBoolean} prevents overlapping runs (e.g. a manual trigger
 * racing a scheduled one).
 */
@Service
public class BackupBatchService {

    private static final Logger log = LoggerFactory.getLogger(BackupBatchService.class);

    private final AtomicBoolean running = new AtomicBoolean(false);

    private final KidsnoteCollectionService collectionService;
    private final PhotoDeliveryService deliveryService;
    private final StagingCleanupService cleanupService;
    private final Clock clock;

    public BackupBatchService(
            KidsnoteCollectionService collectionService,
            PhotoDeliveryService deliveryService,
            StagingCleanupService cleanupService,
            Clock clock) {
        this.collectionService = collectionService;
        this.deliveryService = deliveryService;
        this.cleanupService = cleanupService;
        this.clock = clock;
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
     * {@code executed=false} summary immediately.
     */
    public BatchRunSummary runBatch() {
        Instant now = clock.instant();
        if (!running.compareAndSet(false, true)) {
            log.warn("A batch is already running; skipping this trigger");
            return BatchRunSummary.skipped(now);
        }
        try {
            Instant startedAt = clock.instant();
            CollectionSummary collection = collectionService.collectActiveSources();
            DeliverySummary delivery = deliveryService.deliverDueJobs();
            CleanupSummary cleanup = cleanupService.cleanup();
            Instant finishedAt = clock.instant();
            return new BatchRunSummary(true, startedAt, finishedAt, collection, delivery, cleanup);
        } finally {
            running.set(false);
        }
    }
}
