package com.kidsnote.backup.domain;

import java.time.Instant;

/**
 * Immutable invite code ({@code invite_codes}, SPEC.md 4.2).
 *
 * <p>SECURITY (AGENTS.md 1.1): {@code code} is a bearer credential for signup,
 * so it is masked as {@code ***} in {@link #toString()} and must never be
 * logged in plaintext.</p>
 *
 * @param expiresAt expiry instant; {@code null} means the code never expires
 */
public record InviteCode(
        String code,
        long createdBy,
        Long usedBy,
        Instant expiresAt,
        Instant createdAt) {

    @Override
    public String toString() {
        return "InviteCode[code=***, createdBy=" + createdBy + ", usedBy=" + usedBy
                + ", expiresAt=" + expiresAt + ", createdAt=" + createdAt + "]";
    }
}
