package com.kidsnote.backup.web.dto;

import java.time.Instant;

import com.kidsnote.backup.domain.Subscription;

/**
 * Remaining small response bodies (subscriptions, invite codes, batch run).
 */
public final class MiscResponses {

    private MiscResponses() {
    }

    /** {@code GET /api/subscriptions} / {@code PUT /api/subscriptions} result. */
    public record SubscriptionResponse(long sourceId, long targetId, boolean enabled) {

        public static SubscriptionResponse of(Subscription subscription) {
            return new SubscriptionResponse(subscription.sourceId(), subscription.targetId(), subscription.enabled());
        }
    }

    /**
     * {@code POST /api/admin/invite-codes} result — the plaintext code is
     * returned exactly ONCE, right after creation.
     */
    public record InviteCodeCreatedResponse(String code, String expiresAt, String createdAt) {

        @Override
        public String toString() {
            return "InviteCodeCreatedResponse[code=***, expiresAt=" + expiresAt + ", createdAt=" + createdAt + "]";
        }
    }

    /**
     * {@code GET /api/admin/invite-codes} element — the stored code is masked
     * (first/last 4 chars only); only usage/expiry metadata is shown in full.
     * {@code id} is the opaque SQLite rowid used in {@code DELETE .../invite-codes/{id}}.
     */
    public record InviteCodeResponse(
            long id,
            String codeMasked,
            boolean used,
            Long usedBy,
            String expiresAt,
            String createdAt,
            boolean expired) {

        public static InviteCodeResponse masked(long id, String code, Long usedBy, Instant expiresAt,
                Instant createdAt, Instant now) {
            return new InviteCodeResponse(
                    id,
                    mask(code),
                    usedBy != null,
                    usedBy,
                    expiresAt == null ? null : expiresAt.toString(),
                    createdAt == null ? null : createdAt.toString(),
                    expiresAt != null && expiresAt.isBefore(now));
        }

        private static String mask(String code) {
            if (code == null || code.length() <= 8) {
                return "***";
            }
            return code.substring(0, 4) + "***" + code.substring(code.length() - 4);
        }
    }

    /** {@code POST /api/admin/batch/run} result: the batch was accepted for background execution. */
    public record BatchTriggerResponse(String status) {
    }

    /** {@code GET /api/admin/batch/status} result. */
    public record BatchStatusResponse(boolean running, BatchRunResponse lastSummary) {
    }

    /** Batch run counters (no sensitive data). */
    public record BatchRunResponse(
            boolean executed,
            String startedAt,
            String finishedAt,
            CollectionCounters collection,
            DeliveryCounters delivery,
            CleanupCounters cleanup) {

        public record CollectionCounters(int sourcesVisited, int photosCollected, int sourcesExpired,
                int sourcesFailed) {

            /** Legacy 3-arg constructor: no failures recorded ({@code sourcesFailed = 0}). */
            public CollectionCounters(int sourcesVisited, int photosCollected, int sourcesExpired) {
                this(sourcesVisited, photosCollected, sourcesExpired, 0);
            }
        }

        public record DeliveryCounters(int processed, int succeeded, int failed, int skippedShortCircuited) {
        }

        public record CleanupCounters(int stagingFilesDeleted, int photosForceExpired) {
        }
    }
}
