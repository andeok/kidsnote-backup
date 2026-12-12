package com.kidsnote.backup.domain;

import java.time.Instant;

/**
 * Immutable kidsnote collection source per child ({@code kidsnote_sources}, SPEC.md 4.3).
 *
 * <p>SECURITY (AGENTS.md 1.1, zero-credential storage): this record must
 * NEVER carry kidsnote account credentials. There is deliberately no
 * {@code username}/{@code email}/{@code password} component — only the
 * AES-256-GCM encrypted {@code child_id} and {@code session_id} are stored,
 * and both are masked as {@code ***} in {@link #toString()}.</p>
 */
public record KidsnoteSource(
        long sourceId,
        long ownerUserId,
        String label,
        String encryptedChildId,
        String encryptedSessionId,
        SourceStatus status,
        Instant lastCheckedAt,
        Instant createdAt) {

    @Override
    public String toString() {
        return "KidsnoteSource[sourceId=" + sourceId + ", ownerUserId=" + ownerUserId + ", label=" + label
                + ", encryptedChildId=***, encryptedSessionId=***, status=" + status
                + ", lastCheckedAt=" + lastCheckedAt + ", createdAt=" + createdAt + "]";
    }
}
