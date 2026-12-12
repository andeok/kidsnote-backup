package com.kidsnote.backup.domain;

import java.time.Instant;

/**
 * Immutable service account ({@code users}, SPEC.md 4.1).
 *
 * <p>SECURITY (AGENTS.md 1.1): {@code passwordHash} is a BCrypt hash and
 * {@code alertWebhookUrl} may embed a secret token in its URL, so both are
 * masked as {@code ***} in {@link #toString()} and must never be logged.</p>
 */
public record User(
        long userId,
        String username,
        String passwordHash,
        UserRole role,
        String alertWebhookUrl,
        Instant createdAt) {

    @Override
    public String toString() {
        return "User[userId=" + userId + ", username=" + username + ", passwordHash=***, role=" + role
                + ", alertWebhookUrl=***, createdAt=" + createdAt + "]";
    }
}
