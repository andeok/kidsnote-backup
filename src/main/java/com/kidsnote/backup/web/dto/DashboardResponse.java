package com.kidsnote.backup.web.dto;

/**
 * {@code GET /api/dashboard} summary for the logged-in user's OWN resources
 * only (SPEC.md 6.2). All counters are owner-scoped repository queries.
 */
public record DashboardResponse(
        long expiredSourcesCount,
        long authFailedTargetsCount,
        long quotaFullTargetsCount,
        long sourcesCount,
        long targetsCount,
        long recentPhotosCount,
        String lastCheckedAt,
        long pendingJobs,
        long successJobs,
        long failedJobs,
        long expiredJobs) {
}
