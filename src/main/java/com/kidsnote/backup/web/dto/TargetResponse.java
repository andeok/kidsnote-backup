package com.kidsnote.backup.web.dto;

import com.kidsnote.backup.domain.DeliveryTarget;

/**
 * {@code GET /api/targets} element. SECURITY (AGENTS.md 1.1): only a
 * NON-sensitive config summary is exposed ({@code outboxSubDir} for
 * SFTP_OUTBOX, {@code hasPat} for NAVER_MYBOX) — never the PAT and never
 * {@code encryptedConfigJson}.
 */
public record TargetResponse(
        long targetId,
        String label,
        String channelType,
        String status,
        String createdAt,
        String outboxSubDir,
        boolean hasPat) {

    public static TargetResponse of(DeliveryTarget target, String outboxSubDir, boolean hasPat) {
        return new TargetResponse(
                target.targetId(),
                target.label(),
                target.channelType().name(),
                target.status().name(),
                target.createdAt() == null ? null : target.createdAt().toString(),
                outboxSubDir,
                hasPat);
    }
}
