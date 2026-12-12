package com.kidsnote.backup.domain;

import java.time.Instant;

/**
 * Immutable per-target delivery queue entry ({@code delivery_jobs}, SPEC.md 4.7).
 *
 * <p>SECURITY (AGENTS.md 1.1): {@code lastError} may embed channel error
 * details (request URLs, tokens), so it is masked as {@code ***} in
 * {@link #toString()}.</p>
 */
public record DeliveryJob(
        long jobId,
        long photoId,
        long targetId,
        DeliveryJobStatus status,
        int retryCount,
        Instant nextRetryAt,
        String lastError,
        Instant updatedAt) {

    @Override
    public String toString() {
        return "DeliveryJob[jobId=" + jobId + ", photoId=" + photoId + ", targetId=" + targetId
                + ", status=" + status + ", retryCount=" + retryCount + ", nextRetryAt=" + nextRetryAt
                + ", lastError=***, updatedAt=" + updatedAt + "]";
    }
}
