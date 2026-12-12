package com.kidsnote.backup.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryJob;
import com.kidsnote.backup.domain.DeliveryJobStatus;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.domain.User;

class DeliveryJobRepositoryTest extends RepositoryTestSupport {

    private static final Instant NOW = Instant.parse("2026-06-15T12:00:00.000Z");

    @Test
    void insertPendingIfAbsentIsIdempotentOnPhotoAndTarget() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX);
        CollectedPhoto photo = insertPhoto(source.sourceId(), "img-1");

        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), target.targetId(), NOW));
        assertFalse(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), target.targetId(), NOW),
                "UNIQUE(photo_id, target_id) conflict must be an idempotent no-op");

        List<DeliveryJob> jobs = deliveryJobRepository.findByPhotoId(photo.photoId());
        assertEquals(1, jobs.size());
        DeliveryJob job = jobs.get(0);
        assertTrue(job.jobId() > 0);
        assertEquals(DeliveryJobStatus.PENDING, job.status());
        assertEquals(0, job.retryCount());
        assertNull(job.nextRetryAt());
        assertNull(job.lastError());
        assertEquals(NOW, job.updatedAt());

        assertEquals(job.jobId(), deliveryJobRepository.findById(job.jobId()).orElseThrow().jobId());
        assertTrue(deliveryJobRepository.findById(999_999L).isEmpty());
    }

    /** P0-1 (H-2 회귀): ON CONFLICT DO NOTHING must swallow ONLY the UNIQUE conflict — FK violations still fail fast. */
    @Test
    void insertPendingIfAbsentFailsFastOnFkViolations() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX);
        CollectedPhoto photo = insertPhoto(source.sourceId(), "img-1");

        assertThrows(DataIntegrityViolationException.class,
                () -> deliveryJobRepository.insertPendingIfAbsent(999_999L, target.targetId(), NOW),
                "unknown photo_id");
        assertThrows(DataIntegrityViolationException.class,
                () -> deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), 999_999L, NOW),
                "unknown target_id");

        assertEquals(0, deliveryJobRepository.findByPhotoId(photo.photoId()).size(),
                "failed inserts must not persist anything");
    }

    /** P0-4: AUTH_FAILED/QUOTA_FULL targets, EXPIRED jobs, exhausted retries and FAILED-without-retry are all excluded. */
    @Test
    void findDueJobsExcludesBrokenTargetsTerminalJobsAndExhaustedRetries() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget active = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, TargetStatus.ACTIVE);
        DeliveryTarget authFailed = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, TargetStatus.AUTH_FAILED);
        DeliveryTarget quotaFull = insertTarget(user.userId(), ChannelType.GOOGLE_DRIVE, TargetStatus.QUOTA_FULL);
        CollectedPhoto photo = insertPhoto(source.sourceId(), "img-1");

        // PENDING jobs on non-ACTIVE targets are excluded
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), authFailed.targetId(), NOW));
        long onAuthFailed = jobIdOf(photo.photoId(), authFailed.targetId());
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), quotaFull.targetId(), NOW));
        long onQuotaFull = jobIdOf(photo.photoId(), quotaFull.targetId());

        // EXPIRED job on an ACTIVE target is excluded
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), active.targetId(), NOW));
        long expiredJob = jobIdOf(photo.photoId(), active.targetId());
        deliveryJobRepository.markExpired(expiredJob, "retention", NOW);

        // FAILED with retry budget exhausted (retry_count = 10) and retry time past: excluded
        CollectedPhoto photo2 = insertPhoto(source.sourceId(), "img-2");
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo2.photoId(), active.targetId(), NOW));
        long exhausted = jobIdOf(photo2.photoId(), active.targetId());
        for (int i = 0; i < DeliveryJobRepository.DEFAULT_MAX_RETRY_COUNT; i++) {
            deliveryJobRepository.markRetryableFailure(exhausted, NOW.minusSeconds(60), "err-" + i, NOW);
        }
        assertEquals(DeliveryJobRepository.DEFAULT_MAX_RETRY_COUNT,
                deliveryJobRepository.findById(exhausted).orElseThrow().retryCount());

        // FAILED with next_retry_at NULL: excluded (must never be polled forever)
        CollectedPhoto photo3 = insertPhoto(source.sourceId(), "img-3");
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo3.photoId(), active.targetId(), NOW));
        long failedNoRetry = jobIdOf(photo3.photoId(), active.targetId());
        jdbcTemplate.update(
                "UPDATE delivery_jobs SET status = 'FAILED', next_retry_at = NULL WHERE job_id = ?", failedNoRetry);

        // FAILED below the cap with retry time past: due
        CollectedPhoto photo4 = insertPhoto(source.sourceId(), "img-4");
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo4.photoId(), active.targetId(), NOW));
        long due = jobIdOf(photo4.photoId(), active.targetId());
        deliveryJobRepository.markRetryableFailure(due, NOW.minusSeconds(30), "net", NOW);

        List<Long> dueIds = deliveryJobRepository.findDueJobs(NOW).stream().map(DeliveryJob::jobId).toList();
        assertEquals(List.of(due), dueIds);
        assertFalse(dueIds.contains(onAuthFailed), "AUTH_FAILED target excluded");
        assertFalse(dueIds.contains(onQuotaFull), "QUOTA_FULL target excluded");
        assertFalse(dueIds.contains(expiredJob), "EXPIRED job excluded");
        assertFalse(dueIds.contains(exhausted), "retry_count >= maxRetryCount excluded");
        assertFalse(dueIds.contains(failedNoRetry), "FAILED with NULL next_retry_at excluded");

        // the maxRetryCount parameter is honoured: retry_count 7 is due with cap 10 but not with cap 5
        CollectedPhoto photo5 = insertPhoto(source.sourceId(), "img-5");
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo5.photoId(), active.targetId(), NOW));
        long mid = jobIdOf(photo5.photoId(), active.targetId());
        for (int i = 0; i < 7; i++) {
            deliveryJobRepository.markRetryableFailure(mid, NOW.minusSeconds(60), "err", NOW);
        }
        assertTrue(deliveryJobRepository.findDueJobs(NOW).stream().anyMatch(j -> j.jobId() == mid),
                "retry_count 7 < default cap 10 -> due");
        assertTrue(deliveryJobRepository.findDueJobs(NOW, 5).stream().noneMatch(j -> j.jobId() == mid),
                "retry_count 7 >= cap 5 -> excluded");
        assertTrue(deliveryJobRepository.findDueJobs(NOW, 8).stream().anyMatch(j -> j.jobId() == mid),
                "retry_count 7 < cap 8 -> due");
    }

    @Test
    void findDueJobsFiltersByStatusRetryTimeAndActiveTarget() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget active = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, TargetStatus.ACTIVE);
        DeliveryTarget paused = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, TargetStatus.PAUSED);
        CollectedPhoto photo = insertPhoto(source.sourceId(), "img-1");
        CollectedPhoto otherPhoto = insertPhoto(source.sourceId(), "img-2");

        // due: PENDING, no next_retry_at
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), active.targetId(), NOW));
        long duePending = jobIdOf(photo.photoId(), active.targetId());

        // not due: FAILED but next_retry_at in the future
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(otherPhoto.photoId(), active.targetId(), NOW));
        long futureRetry = jobIdOf(otherPhoto.photoId(), active.targetId());
        deliveryJobRepository.markRetryableFailure(futureRetry, NOW.plusSeconds(3600), "net", NOW);

        // due: FAILED with next_retry_at in the past
        CollectedPhoto third = insertPhoto(source.sourceId(), "img-3");
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(third.photoId(), active.targetId(), NOW));
        long pastRetry = jobIdOf(third.photoId(), active.targetId());
        deliveryJobRepository.markRetryableFailure(pastRetry, NOW.minusSeconds(60), "net", NOW);

        // not due: job exists but its target is PAUSED
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), paused.targetId(), NOW));
        long onPausedTarget = jobIdOf(photo.photoId(), paused.targetId());

        // not due: already SUCCESS
        CollectedPhoto done = insertPhoto(source.sourceId(), "img-done");
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(done.photoId(), active.targetId(), NOW));
        long successJob = jobIdOf(done.photoId(), active.targetId());
        deliveryJobRepository.markSuccess(successJob, NOW);

        List<DeliveryJob> due = deliveryJobRepository.findDueJobs(NOW);
        List<Long> dueIds = due.stream().map(DeliveryJob::jobId).toList();
        assertTrue(dueIds.contains(duePending), "PENDING with NULL next_retry_at is due");
        assertTrue(dueIds.contains(pastRetry), "FAILED with past next_retry_at is due");
        assertFalse(dueIds.contains(futureRetry), "FAILED with future next_retry_at is not due yet");
        assertFalse(dueIds.contains(onPausedTarget), "jobs of a non-ACTIVE target are excluded");
        assertFalse(dueIds.contains(successJob), "SUCCESS jobs are never due");
        assertEquals(2, due.size());
        // due list carries full job rows ordered by job_id
        assertEquals(due.stream().map(DeliveryJob::jobId).sorted().toList(), dueIds);
    }

    @Test
    void findDueJobsRespectsExactStringOrderingOfFixedWidthTimestamps() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX);
        CollectedPhoto photo = insertPhoto(source.sourceId(), "img-1");

        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), target.targetId(), NOW));
        long jobId = jobIdOf(photo.photoId(), target.targetId());

        Instant retryAt = Instant.parse("2026-06-15T12:10:00Z"); // whole-second instant
        deliveryJobRepository.markRetryableFailure(jobId, retryAt, "boom", NOW);

        // boundary inclusive: next_retry_at <= now
        assertEquals(List.of(jobId), deliveryJobRepository.findDueJobs(retryAt).stream()
                .map(DeliveryJob::jobId).toList());
        // one millisecond earlier the job must NOT be due — this only works because
        // timestamps are stored fixed-width ("...12:10:00.000Z" vs "...12:09:59.999Z")
        assertTrue(deliveryJobRepository.findDueJobs(retryAt.minusMillis(1)).isEmpty(),
                "fixed-width UTC format must keep lexicographic SQL comparison chronological");
    }

    @Test
    void markSuccessClearsNextRetryAndSetsUpdatedAt() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX);
        CollectedPhoto photo = insertPhoto(source.sourceId(), "img-1");
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), target.targetId(), NOW));
        long jobId = jobIdOf(photo.photoId(), target.targetId());
        deliveryJobRepository.markRetryableFailure(jobId, NOW.plusSeconds(60), "x", NOW);

        Instant doneAt = Instant.parse("2026-06-15T12:05:00.000Z");
        assertEquals(1, deliveryJobRepository.markSuccess(jobId, doneAt));

        DeliveryJob job = deliveryJobRepository.findById(jobId).orElseThrow();
        assertEquals(DeliveryJobStatus.SUCCESS, job.status());
        assertNull(job.nextRetryAt(), "no further retry after success");
        assertNull(job.lastError(), "P0-2: markSuccess must clear the previous last_error");
        assertEquals(doneAt, job.updatedAt());
        assertEquals(0, deliveryJobRepository.markSuccess(999_999L, doneAt));
    }

    /** P0-2: 단건 markExpired — 대상 job만 EXPIRED로 전이되고 retry 스케줄이 정리된다. */
    @Test
    void markExpiredTransitionsOnlyTheGivenOpenJob() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget t1 = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX);
        DeliveryTarget t2 = insertTarget(user.userId(), ChannelType.NAVER_MYBOX);
        DeliveryTarget t3 = insertTarget(user.userId(), ChannelType.GOOGLE_DRIVE);
        DeliveryTarget t4 = insertTarget(user.userId(), ChannelType.TELEGRAM);
        CollectedPhoto photo = insertPhoto(source.sourceId(), "img-1");
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), t1.targetId(), NOW));
        long job1 = jobIdOf(photo.photoId(), t1.targetId());
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), t2.targetId(), NOW));
        long job2 = jobIdOf(photo.photoId(), t2.targetId());
        // FAILED job with a scheduled (non-NULL) retry
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), t3.targetId(), NOW));
        long failed = jobIdOf(photo.photoId(), t3.targetId());
        deliveryJobRepository.markRetryableFailure(failed, NOW.plusSeconds(600), "net", NOW);
        assertNotNull(deliveryJobRepository.findById(failed).orElseThrow().nextRetryAt());
        // SUCCESS job — must never be touched by markExpired
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), t4.targetId(), NOW));
        long success = jobIdOf(photo.photoId(), t4.targetId());
        deliveryJobRepository.markSuccess(success, NOW);

        Instant expiredAt = Instant.parse("2026-06-29T00:00:00.000Z");
        assertEquals(1, deliveryJobRepository.markExpired(job1, "retention expired", expiredAt));

        DeliveryJob j1 = deliveryJobRepository.findById(job1).orElseThrow();
        assertEquals(DeliveryJobStatus.EXPIRED, j1.status());
        assertEquals("retention expired", j1.lastError());
        assertNull(j1.nextRetryAt(), "retry schedule must be cleared on expire");
        assertEquals(expiredAt, j1.updatedAt());

        // FAILED job with non-NULL next_retry_at: markExpired clears the retry schedule too
        assertEquals(1, deliveryJobRepository.markExpired(failed, "retention expired", expiredAt));
        DeliveryJob jFailed = deliveryJobRepository.findById(failed).orElseThrow();
        assertEquals(DeliveryJobStatus.EXPIRED, jFailed.status());
        assertNull(jFailed.nextRetryAt(), "non-NULL next_retry_at of a FAILED job must be cleared on expire");

        // SUCCESS job: markExpired affects 0 rows and preserves the status
        assertEquals(0, deliveryJobRepository.markExpired(success, "nope", expiredAt),
                "SUCCESS job must not transition");
        DeliveryJob jSuccess = deliveryJobRepository.findById(success).orElseThrow();
        assertEquals(DeliveryJobStatus.SUCCESS, jSuccess.status(), "SUCCESS status preserved");
        assertNull(jSuccess.lastError());

        assertEquals(DeliveryJobStatus.PENDING, deliveryJobRepository.findById(job2).orElseThrow().status(),
                "other open jobs of the photo are untouched");
        assertEquals(0, deliveryJobRepository.markExpired(job1, "again", expiredAt),
                "already-EXPIRED job is not updated again");
    }

    @Test
    void markRetryableFailureIncrementsRetryCountAndStoresError() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.NAVER_MYBOX);
        CollectedPhoto photo = insertPhoto(source.sourceId(), "img-1");
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), target.targetId(), NOW));
        long jobId = jobIdOf(photo.photoId(), target.targetId());

        Instant retry1 = Instant.parse("2026-06-15T12:10:00.000Z");
        assertEquals(1, deliveryJobRepository.markRetryableFailure(jobId, retry1, "timeout", NOW));
        DeliveryJob job = deliveryJobRepository.findById(jobId).orElseThrow();
        assertEquals(DeliveryJobStatus.FAILED, job.status());
        assertEquals(1, job.retryCount());
        assertEquals(retry1, job.nextRetryAt());
        assertEquals("timeout", job.lastError());

        Instant retry2 = Instant.parse("2026-06-15T12:30:00.000Z");
        assertEquals(1, deliveryJobRepository.markRetryableFailure(jobId, retry2, "HTTP 500", NOW));
        job = deliveryJobRepository.findById(jobId).orElseThrow();
        assertEquals(2, job.retryCount(), "retry_count = retry_count + 1");
        assertEquals(retry2, job.nextRetryAt());
        assertEquals("HTTP 500", job.lastError());
    }

    @Test
    void markExpiredByPhotoIdOnlyTransitionsOpenJobs() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget t1 = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX);
        DeliveryTarget t2 = insertTarget(user.userId(), ChannelType.NAVER_MYBOX);
        CollectedPhoto photo = insertPhoto(source.sourceId(), "img-1");

        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), t1.targetId(), NOW));
        long pending = jobIdOf(photo.photoId(), t1.targetId());
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), t2.targetId(), NOW));
        long failed = jobIdOf(photo.photoId(), t2.targetId());
        deliveryJobRepository.markRetryableFailure(failed, NOW.plusSeconds(60), "net", NOW);
        // a third job already EXPIRED (set directly) must not be touched again
        DeliveryTarget t3 = insertTarget(user.userId(), ChannelType.TELEGRAM);
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), t3.targetId(), NOW));
        long alreadyExpired = jobIdOf(photo.photoId(), t3.targetId());
        jdbcTemplate.update(
                "UPDATE delivery_jobs SET status = 'EXPIRED', last_error = ? WHERE job_id = ?", "old", alreadyExpired);
        // a SUCCESS job on the same photo must stay untouched by markExpiredByPhotoId (P0-2)
        DeliveryTarget t4 = insertTarget(user.userId(), ChannelType.GOOGLE_DRIVE);
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(photo.photoId(), t4.targetId(), NOW));
        long success = jobIdOf(photo.photoId(), t4.targetId());
        deliveryJobRepository.markRetryableFailure(success, NOW.plusSeconds(60), "temp-err", NOW);
        deliveryJobRepository.markSuccess(success, NOW);
        // another photo's job must not be affected
        CollectedPhoto other = insertPhoto(source.sourceId(), "img-2");
        assertTrue(deliveryJobRepository.insertPendingIfAbsent(other.photoId(), t1.targetId(), NOW));
        long otherPending = jobIdOf(other.photoId(), t1.targetId());

        // PENDING + FAILED + already-EXPIRED are all non-SUCCESS
        assertEquals(3, deliveryJobRepository.countNonSuccessByPhotoId(photo.photoId()));

        Instant expiredAt = Instant.parse("2026-06-29T00:00:00.000Z");
        assertEquals(2, deliveryJobRepository.markExpiredByPhotoId(photo.photoId(), "retention expired", expiredAt),
                "only PENDING/FAILED jobs of this photo transition");

        List<DeliveryJob> jobs = deliveryJobRepository.findByPhotoId(photo.photoId());
        assertEquals(DeliveryJobStatus.EXPIRED, jobById(jobs, pending).status());
        assertEquals(DeliveryJobStatus.EXPIRED, jobById(jobs, failed).status());
        assertEquals("retention expired", jobById(jobs, failed).lastError());
        assertEquals(expiredAt, jobById(jobs, pending).updatedAt());
        assertEquals(DeliveryJobStatus.EXPIRED, jobById(jobs, alreadyExpired).status());
        assertEquals("old", jobById(jobs, alreadyExpired).lastError(), "pre-existing EXPIRED row is untouched");
        assertEquals(DeliveryJobStatus.SUCCESS, jobById(jobs, success).status(),
                "P0-2: SUCCESS job must not be modified by markExpiredByPhotoId");
        assertNull(jobById(jobs, success).lastError(), "markSuccess cleared its last_error");
        assertNull(jobById(jobs, success).nextRetryAt());
        assertNull(jobById(jobs, failed).nextRetryAt(),
                "P0-2: markExpiredByPhotoId clears next_retry_at of the FAILED job");

        assertEquals(DeliveryJobStatus.PENDING, deliveryJobRepository.findById(otherPending).orElseThrow().status(),
                "other photos' jobs are unaffected");
        // EXPIRED still counts as non-success
        assertEquals(3, deliveryJobRepository.countNonSuccessByPhotoId(photo.photoId()));
        assertEquals(1, deliveryJobRepository.countNonSuccessByPhotoId(other.photoId()));
        assertEquals(0, deliveryJobRepository.countNonSuccessByPhotoId(999_999L));
    }

    private static DeliveryJob jobById(List<DeliveryJob> jobs, long jobId) {
        return jobs.stream().filter(j -> j.jobId() == jobId).findFirst().orElseThrow();
    }
}
