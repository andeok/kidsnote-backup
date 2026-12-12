package com.kidsnote.backup.domain;

/**
 * Immutable source-to-target mapping ({@code subscriptions}, SPEC.md 4.5).
 * Composite key is {@code (sourceId, targetId)}; no sensitive fields.
 */
public record Subscription(
        long sourceId,
        long targetId,
        boolean enabled) {
}
