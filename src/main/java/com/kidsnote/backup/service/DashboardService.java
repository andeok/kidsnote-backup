package com.kidsnote.backup.service;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import org.springframework.stereotype.Service;

import com.kidsnote.backup.domain.DeliveryJobStatus;
import com.kidsnote.backup.domain.SourceStatus;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.repository.CollectedPhotoRepository;
import com.kidsnote.backup.repository.DeliveryJobRepository;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.repository.KidsnoteSourceRepository;
import com.kidsnote.backup.web.dto.DashboardResponse;

/**
 * Dashboard aggregation for the logged-in user. Every counter is an
 * owner-scoped repository query ({@code owner_user_id = ?} parameter binding),
 * so one user can never see another user's numbers (IDOR-safe).
 */
@Service
public class DashboardService {

    /** "Recent photos" window (SPEC.md 6.2): last 7 days. */
    private static final long RECENT_WINDOW_DAYS = 7;

    private final KidsnoteSourceRepository sourceRepository;
    private final DeliveryTargetRepository targetRepository;
    private final CollectedPhotoRepository photoRepository;
    private final DeliveryJobRepository jobRepository;
    private final Clock clock;

    public DashboardService(KidsnoteSourceRepository sourceRepository, DeliveryTargetRepository targetRepository,
            CollectedPhotoRepository photoRepository, DeliveryJobRepository jobRepository, Clock clock) {
        this.sourceRepository = sourceRepository;
        this.targetRepository = targetRepository;
        this.photoRepository = photoRepository;
        this.jobRepository = jobRepository;
        this.clock = clock;
    }

    public DashboardResponse dashboard(long ownerUserId) {
        Instant now = clock.instant();
        Instant recentSince = now.minus(RECENT_WINDOW_DAYS, ChronoUnit.DAYS);
        String lastCheckedAt = sourceRepository.findMaxLastCheckedAtByOwnerUserId(ownerUserId)
                .map(Instant::toString)
                .orElse(null);
        return new DashboardResponse(
                sourceRepository.countByOwnerUserIdAndStatus(ownerUserId, SourceStatus.EXPIRED),
                targetRepository.countByOwnerUserIdAndStatus(ownerUserId, TargetStatus.AUTH_FAILED),
                targetRepository.countByOwnerUserIdAndStatus(ownerUserId, TargetStatus.QUOTA_FULL),
                sourceRepository.countByOwnerUserId(ownerUserId),
                targetRepository.countByOwnerUserId(ownerUserId),
                photoRepository.countByOwnerUserIdSince(ownerUserId, recentSince),
                lastCheckedAt,
                jobRepository.countByOwnerUserIdAndStatus(ownerUserId, DeliveryJobStatus.PENDING),
                jobRepository.countByOwnerUserIdAndStatus(ownerUserId, DeliveryJobStatus.SUCCESS),
                jobRepository.countByOwnerUserIdAndStatus(ownerUserId, DeliveryJobStatus.FAILED),
                jobRepository.countByOwnerUserIdAndStatus(ownerUserId, DeliveryJobStatus.EXPIRED));
    }
}
