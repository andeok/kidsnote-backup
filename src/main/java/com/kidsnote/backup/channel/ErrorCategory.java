package com.kidsnote.backup.channel;

/**
 * Failure category of a {@link DeliveryException} (AGENTS.md 2.3).
 *
 * <ul>
 *   <li>{@code AUTH_FAILED} — HTTP 401/403: target flips to AUTH_FAILED and the
 *       rest of the batch for that target is short-circuited.</li>
 *   <li>{@code QUOTA_FULL} — HTTP 507 / quota-full body: target flips to
 *       QUOTA_FULL and the batch is short-circuited.</li>
 *   <li>{@code RETRYABLE} — 429, 5xx, network errors: exponential backoff.</li>
 * </ul>
 */
public enum ErrorCategory {
    AUTH_FAILED,
    QUOTA_FULL,
    RETRYABLE
}
