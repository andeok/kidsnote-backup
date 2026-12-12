package com.kidsnote.backup.service;

import java.time.Instant;

/**
 * Result of one {@link BackupBatchService#runBatch()} invocation.
 * {@code executed=false} means the batch was skipped because another
 * invocation was already running (AtomicBoolean guard).
 */
public record BatchRunSummary(
        boolean executed,
        Instant startedAt,
        Instant finishedAt,
        CollectionSummary collection,
        DeliverySummary delivery,
        CleanupSummary cleanup) {

    public static BatchRunSummary skipped(Instant now) {
        return new BatchRunSummary(false, now, now,
                new CollectionSummary(0, 0, 0), new DeliverySummary(0, 0, 0, 0), new CleanupSummary(0, 0));
    }

    @Override
    public String toString() {
        return "BatchRunSummary[executed=" + executed + ", startedAt=" + startedAt + ", finishedAt=" + finishedAt
                + ", collection=" + collection + ", delivery=" + delivery + ", cleanup=" + cleanup + "]";
    }
}
