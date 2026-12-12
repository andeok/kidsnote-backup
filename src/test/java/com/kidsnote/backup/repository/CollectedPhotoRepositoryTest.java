package com.kidsnote.backup.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.User;

class CollectedPhotoRepositoryTest extends RepositoryTestSupport {

    private static final Instant NOW = Instant.parse("2026-06-15T12:00:00.000Z");

    @Test
    void insertOrIgnoreIsIdempotentOnSourceIdAndImageId() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());

        CollectedPhoto first = collectedPhotoRepository.insertOrIgnore(new CollectedPhoto(
                0, source.sourceId(), "report-1", "img-1",
                Instant.parse("2026-05-20T06:30:00.123Z"), "img-1.jpg", "/app/staging/img-1.jpg", null))
                .orElseThrow();
        assertTrue(first.photoId() > 0);
        assertNotNull(first.createdAt());

        // duplicate (source_id, image_id) -> empty Optional, existing row untouched
        assertTrue(collectedPhotoRepository.insertOrIgnore(new CollectedPhoto(
                0, source.sourceId(), "report-DUP", "img-1",
                null, "dup.jpg", "/app/staging/dup.jpg", null)).isEmpty());

        CollectedPhoto found = collectedPhotoRepository.findBySourceIdAndImageId(source.sourceId(), "img-1").orElseThrow();
        assertEquals(first.photoId(), found.photoId());
        assertEquals("report-1", found.reportId(), "the original row must not be overwritten");
        assertEquals("/app/staging/img-1.jpg", found.stagingPath());

        assertEquals(first.photoId(), collectedPhotoRepository.findById(first.photoId()).orElseThrow().photoId());
        assertTrue(collectedPhotoRepository.findById(999_999L).isEmpty());
        // same image_id under a different source is a different row (UNIQUE is per source)
        KidsnoteSource other = insertSource(user.userId());
        assertTrue(collectedPhotoRepository.insertOrIgnore(new CollectedPhoto(
                0, other.sourceId(), null, "img-1", null, null, null, null)).isPresent());
    }

    /** P0-1 (H-2 회귀): ON CONFLICT DO NOTHING must swallow ONLY the UNIQUE conflict — FK/NOT NULL still fail fast. */
    @Test
    void insertOrIgnoreFailsFastOnFkAndNotNullViolations() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());

        // FK violation: unknown source_id
        assertThrows(DataIntegrityViolationException.class, () -> collectedPhotoRepository.insertOrIgnore(
                new CollectedPhoto(0, 999_999L, "r", "img-fk", null, "f.jpg", "/s/f.jpg", null)));
        // NOT NULL violation: image_id is NOT NULL
        assertThrows(DataIntegrityViolationException.class, () -> collectedPhotoRepository.insertOrIgnore(
                new CollectedPhoto(0, source.sourceId(), "r", null, null, "f.jpg", "/s/f.jpg", null)));

        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM collected_photos", Long.class);
        assertEquals(0L, count, "failed inserts must not persist anything");
    }

    /** P0-5: SUCCESS + PENDING and SUCCESS + EXPIRED combos must both stay out of the cleanable set. */
    @Test
    void findCleanablePhotosExcludesSuccessPlusAnyNonSuccessCombination() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget t1 = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX);
        DeliveryTarget t2 = insertTarget(user.userId(), ChannelType.NAVER_MYBOX);

        // SUCCESS on t1 + still-PENDING on t2 -> NOT cleanable
        CollectedPhoto successPending = insertPhoto(source.sourceId(), "img-sp");
        deliveryJobRepository.insertPendingIfAbsent(successPending.photoId(), t1.targetId(), NOW);
        deliveryJobRepository.insertPendingIfAbsent(successPending.photoId(), t2.targetId(), NOW);
        deliveryJobRepository.markSuccess(jobIdOf(successPending.photoId(), t1.targetId()), NOW);

        // SUCCESS on t1 + EXPIRED on t2 -> NOT cleanable
        CollectedPhoto successExpired = insertPhoto(source.sourceId(), "img-se");
        deliveryJobRepository.insertPendingIfAbsent(successExpired.photoId(), t1.targetId(), NOW);
        deliveryJobRepository.insertPendingIfAbsent(successExpired.photoId(), t2.targetId(), NOW);
        deliveryJobRepository.markSuccess(jobIdOf(successExpired.photoId(), t1.targetId()), NOW);
        deliveryJobRepository.markExpired(jobIdOf(successExpired.photoId(), t2.targetId()), "retention", NOW);

        // SUCCESS on both -> cleanable
        CollectedPhoto allSuccess = insertPhoto(source.sourceId(), "img-ok");
        deliveryJobRepository.insertPendingIfAbsent(allSuccess.photoId(), t1.targetId(), NOW);
        deliveryJobRepository.insertPendingIfAbsent(allSuccess.photoId(), t2.targetId(), NOW);
        deliveryJobRepository.markSuccess(jobIdOf(allSuccess.photoId(), t1.targetId()), NOW);
        deliveryJobRepository.markSuccess(jobIdOf(allSuccess.photoId(), t2.targetId()), NOW);

        List<CollectedPhoto> cleanable = collectedPhotoRepository.findCleanablePhotos();
        assertEquals(List.of(allSuccess.photoId()), cleanable.stream().map(CollectedPhoto::photoId).toList(),
                "SUCCESS+PENDING and SUCCESS+EXPIRED both keep the staging file (a non-SUCCESS job exists)");
    }

    @Test
    void findCleanablePhotosOnlyWhenEveryJobSucceeded() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX);
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX);
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        // AGENTS.md 4 scenario 2: channel 1 SUCCESS + channel 2 FAILED -> NOT cleanable
        CollectedPhoto mixed = insertPhoto(source.sourceId(), "img-mixed");
        deliveryJobRepository.insertPendingIfAbsent(mixed.photoId(), sftp.targetId(), NOW);
        deliveryJobRepository.insertPendingIfAbsent(mixed.photoId(), mybox.targetId(), NOW);
        deliveryJobRepository.markSuccess(jobIdOf(mixed.photoId(), sftp.targetId()), NOW);
        deliveryJobRepository.markRetryableFailure(
                jobIdOf(mixed.photoId(), mybox.targetId()), NOW.plusSeconds(600), "quota", NOW);

        // AGENTS.md 4 scenario 3: both channels SUCCESS -> cleanable
        CollectedPhoto allSuccess = insertPhoto(source.sourceId(), "img-ok");
        deliveryJobRepository.insertPendingIfAbsent(allSuccess.photoId(), sftp.targetId(), NOW);
        deliveryJobRepository.insertPendingIfAbsent(allSuccess.photoId(), mybox.targetId(), NOW);
        deliveryJobRepository.markSuccess(jobIdOf(allSuccess.photoId(), sftp.targetId()), NOW);
        deliveryJobRepository.markSuccess(jobIdOf(allSuccess.photoId(), mybox.targetId()), NOW);

        // no jobs at all -> not cleanable (nothing proves delivery)
        CollectedPhoto noJobs = insertPhoto(source.sourceId(), "img-nojobs");

        // all jobs SUCCESS but staging_path already cleared -> not a candidate
        CollectedPhoto cleared = insertPhoto(source.sourceId(), "img-cleared");
        deliveryJobRepository.insertPendingIfAbsent(cleared.photoId(), sftp.targetId(), NOW);
        deliveryJobRepository.markSuccess(jobIdOf(cleared.photoId(), sftp.targetId()), NOW);
        collectedPhotoRepository.clearStagingPath(cleared.photoId());

        List<CollectedPhoto> cleanable = collectedPhotoRepository.findCleanablePhotos();
        assertEquals(List.of(allSuccess.photoId()),
                cleanable.stream().map(CollectedPhoto::photoId).toList(),
                "only photos with staging set AND >=1 job AND all jobs SUCCESS are cleanable; "
                        + "mixed=" + mixed.photoId() + " noJobs=" + noJobs.photoId() + " cleared=" + cleared.photoId());
    }

    @Test
    void findExpiredUnfinishedPhotosSelectsOnlyOldUnfinishedStagedPhotos() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX);

        Instant cutoff = Instant.parse("2026-06-15T00:00:00.000Z");
        String old = "2026-06-01T00:00:00.000Z";        // 14 days before cutoff
        String atCutoff = "2026-06-15T00:00:00.000Z";   // not < cutoff

        // old + FAILED job -> expired-unfinished
        CollectedPhoto oldFailed = insertPhoto(source.sourceId(), "img-old-failed");
        backdate(oldFailed.photoId(), old);
        deliveryJobRepository.insertPendingIfAbsent(oldFailed.photoId(), target.targetId(), NOW);
        deliveryJobRepository.markRetryableFailure(
                jobIdOf(oldFailed.photoId(), target.targetId()), NOW.plusSeconds(60), "net", NOW);

        // old + no jobs at all -> expired-unfinished (forced cleanup)
        CollectedPhoto oldNoJobs = insertPhoto(source.sourceId(), "img-old-nojobs");
        backdate(oldNoJobs.photoId(), old);

        // old + all SUCCESS -> finished, NOT expired-unfinished
        CollectedPhoto oldSuccess = insertPhoto(source.sourceId(), "img-old-success");
        backdate(oldSuccess.photoId(), old);
        deliveryJobRepository.insertPendingIfAbsent(oldSuccess.photoId(), target.targetId(), NOW);
        deliveryJobRepository.markSuccess(jobIdOf(oldSuccess.photoId(), target.targetId()), NOW);

        // not old enough (created_at == cutoff) + FAILED -> excluded
        CollectedPhoto recentFailed = insertPhoto(source.sourceId(), "img-recent-failed");
        backdate(recentFailed.photoId(), atCutoff);
        deliveryJobRepository.insertPendingIfAbsent(recentFailed.photoId(), target.targetId(), NOW);
        deliveryJobRepository.markRetryableFailure(
                jobIdOf(recentFailed.photoId(), target.targetId()), NOW.plusSeconds(60), "net", NOW);

        // old + unfinished but staging already cleared -> excluded
        CollectedPhoto oldCleared = insertPhoto(source.sourceId(), "img-old-cleared");
        backdate(oldCleared.photoId(), old);
        deliveryJobRepository.insertPendingIfAbsent(oldCleared.photoId(), target.targetId(), NOW);
        collectedPhotoRepository.clearStagingPath(oldCleared.photoId());

        List<CollectedPhoto> expired = collectedPhotoRepository.findExpiredUnfinishedPhotos(cutoff);
        assertEquals(
                List.of(oldFailed.photoId(), oldNoJobs.photoId()).stream().sorted().toList(),
                expired.stream().map(CollectedPhoto::photoId).sorted().toList());
    }

    @Test
    void clearStagingPathSetsNullBecauseColumnIsNullable() {
        User user = insertUser("alice");
        KidsnoteSource source = insertSource(user.userId());
        CollectedPhoto photo = insertPhoto(source.sourceId(), "img-1");

        assertEquals(1, collectedPhotoRepository.clearStagingPath(photo.photoId()));
        assertNull(collectedPhotoRepository.findById(photo.photoId()).orElseThrow().stagingPath(),
                "staging_path is nullable in schema.sql, so cleanup stores NULL");
        // photo without staging is no longer a cleanup candidate
        assertTrue(collectedPhotoRepository.findCleanablePhotos().isEmpty());

        assertEquals(0, collectedPhotoRepository.clearStagingPath(999_999L));
    }

    private void backdate(long photoId, String createdAt) {
        jdbcTemplate.update("UPDATE collected_photos SET created_at = ? WHERE photo_id = ?", createdAt, photoId);
    }
}
