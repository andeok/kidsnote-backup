package com.kidsnote.backup.web.dto;

/**
 * Optional body of {@code POST /api/admin/batch/run}.
 *
 * <p>{@code sinceDate} is an ISO local date ({@code YYYY-MM-DD}, interpreted
 * in the {@code Asia/Seoul} timezone) used as the inclusive collection lower
 * bound of a manual backfill run: {@code 2026-04-01} collects every report /
 * album entry taken at or after 2026-04-01 00:00:00 KST. A {@code null} or
 * blank value (or a missing body entirely) keeps the legacy incremental
 * behavior (recent posts only).</p>
 */
public record BatchRunRequest(String sinceDate) {
}
