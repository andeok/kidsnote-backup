package com.kidsnote.backup.domain;

import java.time.Instant;

/**
 * Immutable delivery channel instance ({@code delivery_targets}, SPEC.md 4.4).
 *
 * <p>SECURITY (AGENTS.md 1.1): {@code encryptedConfigJson} holds the
 * AES-256-GCM encrypted channel config (PAT, folder id, outbox path, ...),
 * so it is masked as {@code ***} in {@link #toString()} and its decrypted form
 * must never be logged.</p>
 */
public record DeliveryTarget(
        long targetId,
        long ownerUserId,
        String label,
        ChannelType channelType,
        String encryptedConfigJson,
        TargetStatus status,
        Instant createdAt) {

    @Override
    public String toString() {
        return "DeliveryTarget[targetId=" + targetId + ", ownerUserId=" + ownerUserId + ", label=" + label
                + ", channelType=" + channelType + ", encryptedConfigJson=***, status=" + status
                + ", createdAt=" + createdAt + "]";
    }
}
