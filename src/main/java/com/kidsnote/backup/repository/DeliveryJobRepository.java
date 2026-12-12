package com.kidsnote.backup.repository;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.kidsnote.backup.domain.DeliveryJob;
import com.kidsnote.backup.domain.DeliveryJobStatus;

/**
 * JDBC repository for {@code delivery_jobs} (SPEC.md 4.7).
 *
 * <p>Pure {@link JdbcTemplate} over SQLite (AGENTS.md 1.3). {@code last_error}
 * may contain channel error details and is never logged. Timestamp
 * comparisons ({@code next_retry_at <= ?}) rely on the fixed-width UTC format
 * of {@link TimestampCodec}, which keeps string ordering chronological.</p>
 */
@Repository
public class DeliveryJobRepository {

    /** SPEC.md 5.2: retryable failures back off for at most 10 attempts. */
    public static final int DEFAULT_MAX_RETRY_COUNT = 10;

    private static final String COLUMNS =
            "job_id, photo_id, target_id, status, retry_count, next_retry_at, last_error, updated_at";

    private static final RowMapper<DeliveryJob> ROW_MAPPER = (rs, rowNum) -> new DeliveryJob(
            rs.getLong("job_id"),
            rs.getLong("photo_id"),
            rs.getLong("target_id"),
            DeliveryJobStatus.fromDb(rs.getString("status")),
            rs.getInt("retry_count"),
            TimestampCodec.parse(rs.getString("next_retry_at")),
            rs.getString("last_error"),
            TimestampCodec.parse(rs.getString("updated_at")));

    private final JdbcTemplate jdbcTemplate;

    public DeliveryJobRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Idempotent insert of a PENDING job on the UNIQUE {@code (photo_id,
     * target_id)} constraint.
     *
     * <p>Uses {@code ON CONFLICT(photo_id, target_id) DO NOTHING} (not
     * {@code INSERT OR IGNORE}) so that ONLY the unique conflict is swallowed:
     * FK / NOT NULL / CHECK violations still fail immediately with a
     * {@code DataIntegrityViolationException}.</p>
     *
     * @return {@code true} when a new PENDING row was inserted; {@code false}
     *         when a job for the pair already existed (left untouched)
     */
    public boolean insertPendingIfAbsent(long photoId, long targetId, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        int inserted = jdbcTemplate.update(
                "INSERT INTO delivery_jobs (photo_id, target_id, status, updated_at)"
                        + " VALUES (?, ?, 'PENDING', ?)"
                        + " ON CONFLICT(photo_id, target_id) DO NOTHING",
                photoId, targetId, TimestampCodec.format(now));
        return inserted == 1;
    }

    public Optional<DeliveryJob> findById(long jobId) {
        List<DeliveryJob> result = jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM delivery_jobs WHERE job_id = ?", ROW_MAPPER, jobId);
        return result.stream().findFirst();
    }

    public List<DeliveryJob> findByPhotoId(long photoId) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM delivery_jobs WHERE photo_id = ? ORDER BY job_id",
                ROW_MAPPER, photoId);
    }

    /**
     * Due jobs with the default retry cap ({@link #DEFAULT_MAX_RETRY_COUNT},
     * SPEC.md 5.2: at most 10 attempts).
     */
    public List<DeliveryJob> findDueJobs(Instant now) {
        return findDueJobs(now, DEFAULT_MAX_RETRY_COUNT);
    }

    /**
     * Due jobs for the delivery worker. A job is due when its target is still
     * {@code ACTIVE} (AUTH_FAILED / QUOTA_FULL / PAUSED targets are excluded so
     * a broken channel cannot block the queue) and either
     * <ul>
     *   <li>it is {@code PENDING}, or</li>
     *   <li>it is {@code FAILED} with {@code retry_count < maxRetryCount} and a
     *       retry time that has been reached ({@code next_retry_at} NOT NULL
     *       and {@code <= now}) — a FAILED job without {@code next_retry_at} or
     *       with the retry budget exhausted is never polled again.</li>
     * </ul>
     */
    public List<DeliveryJob> findDueJobs(Instant now, int maxRetryCount) {
        Objects.requireNonNull(now, "now must not be null");
        if (maxRetryCount < 0) {
            throw new IllegalArgumentException("maxRetryCount must not be negative");
        }
        return jdbcTemplate.query(
                "SELECT j.job_id, j.photo_id, j.target_id, j.status, j.retry_count, j.next_retry_at,"
                        + " j.last_error, j.updated_at"
                        + " FROM delivery_jobs j"
                        + " JOIN delivery_targets t ON t.target_id = j.target_id"
                        + " WHERE t.status = 'ACTIVE'"
                        + "   AND (j.status = 'PENDING'"
                        + "        OR (j.status = 'FAILED' AND j.retry_count < ?"
                        + "            AND j.next_retry_at IS NOT NULL AND j.next_retry_at <= ?))"
                        + " ORDER BY j.job_id",
                ROW_MAPPER, maxRetryCount, TimestampCodec.format(now));
    }

    /** @return number of affected rows */
    public int markSuccess(long jobId, Instant updatedAt) {
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        return jdbcTemplate.update(
                "UPDATE delivery_jobs SET status = 'SUCCESS', next_retry_at = NULL, last_error = NULL,"
                        + " updated_at = ? WHERE job_id = ?",
                TimestampCodec.format(updatedAt), jobId);
    }

    /** Records a retryable failure: status FAILED, retry_count + 1, next retry scheduled. */
    public int markRetryableFailure(long jobId, Instant nextRetryAt, String lastError, Instant updatedAt) {
        Objects.requireNonNull(nextRetryAt, "nextRetryAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        return jdbcTemplate.update(
                "UPDATE delivery_jobs SET status = 'FAILED', retry_count = retry_count + 1,"
                        + " next_retry_at = ?, last_error = ?, updated_at = ? WHERE job_id = ?",
                TimestampCodec.format(nextRetryAt), lastError, TimestampCodec.format(updatedAt), jobId);
    }

    /**
     * Records a deferred (non-retryable) error on a still-open job WITHOUT
     * consuming retry budget (review H-4): the job goes back to
     * {@code PENDING} with {@code next_retry_at = NULL} and the given
     * {@code last_error}, so as soon as the target is re-activated (ACTIVE)
     * the job is due again immediately — no backoff wait, no retry_count
     * increment. Used for AUTH_FAILED / QUOTA_FULL / unreadable target config.
     *
     * @return number of affected rows
     */
    public int recordDeferredError(long jobId, String lastError, Instant updatedAt) {
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        return jdbcTemplate.update(
                "UPDATE delivery_jobs SET status = 'PENDING', next_retry_at = NULL, last_error = ?,"
                        + " updated_at = ? WHERE job_id = ? AND status IN ('PENDING', 'FAILED')",
                lastError, TimestampCodec.format(updatedAt), jobId);
    }

    /**
     * Transitions a single still-open job (PENDING/FAILED) to EXPIRED and
     * clears its retry schedule.
     *
     * @return number of affected rows (1 on success, 0 when the job does not
     *         exist or is already SUCCESS/EXPIRED)
     */
    public int markExpired(long jobId, String lastError, Instant updatedAt) {
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        return jdbcTemplate.update(
                "UPDATE delivery_jobs SET status = 'EXPIRED', next_retry_at = NULL, last_error = ?,"
                        + " updated_at = ? WHERE job_id = ? AND status IN ('PENDING', 'FAILED')",
                lastError, TimestampCodec.format(updatedAt), jobId);
    }

    /**
     * Transitions only the still-open jobs (PENDING/FAILED) of one photo to
     * EXPIRED and clears their retry schedules (14-day forced cleanup,
     * SPEC.md 5.3); SUCCESS/EXPIRED jobs are untouched.
     *
     * @return number of affected rows
     */
    public int markExpiredByPhotoId(long photoId, String lastError, Instant updatedAt) {
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        return jdbcTemplate.update(
                "UPDATE delivery_jobs SET status = 'EXPIRED', next_retry_at = NULL, last_error = ?,"
                        + " updated_at = ? WHERE photo_id = ? AND status IN ('PENDING', 'FAILED')",
                lastError, TimestampCodec.format(updatedAt), photoId);
    }

    /** Counts jobs of a photo that are not SUCCESS (PENDING/FAILED/EXPIRED). */
    public long countNonSuccessByPhotoId(long photoId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM delivery_jobs WHERE photo_id = ? AND status <> 'SUCCESS'",
                Long.class, photoId);
        return count == null ? 0 : count;
    }

    /**
     * Owner-scoped job count by status (dashboard job counters) — joined
     * through {@code delivery_targets} so only the owner's own targets'
     * jobs are counted.
     */
    public long countByOwnerUserIdAndStatus(long ownerUserId, DeliveryJobStatus status) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM delivery_jobs j"
                        + " JOIN delivery_targets t ON t.target_id = j.target_id"
                        + " WHERE t.owner_user_id = ? AND j.status = ?",
                Long.class, ownerUserId, status.dbValue());
        return count == null ? 0 : count;
    }

    /** @return number of affected rows (FK-safe cascade for target deletion) */
    public int deleteByTargetId(long targetId) {
        return jdbcTemplate.update("DELETE FROM delivery_jobs WHERE target_id = ?", targetId);
    }

    /** @return number of affected rows (FK-safe cascade for source deletion, via the photos table) */
    public int deleteBySourceId(long sourceId) {
        return jdbcTemplate.update(
                "DELETE FROM delivery_jobs WHERE photo_id IN (SELECT photo_id FROM collected_photos WHERE source_id = ?)",
                sourceId);
    }
}
