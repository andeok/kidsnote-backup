package com.kidsnote.backup.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.channel.DeliveryChannelHandler;
import com.kidsnote.backup.channel.DeliveryChannelRegistry;
import com.kidsnote.backup.channel.DeliveryException;
import com.kidsnote.backup.channel.ErrorCategory;
import com.kidsnote.backup.channel.SftpOutboxHandler;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryJob;
import com.kidsnote.backup.domain.DeliveryJobStatus;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.domain.User;

import tools.jackson.databind.ObjectMapper;

/**
 * Tests for {@link PhotoDeliveryService} + {@link StagingCleanupService},
 * covering AGENTS.md 4장 시나리오 #2/#3, short-circuit blocking for
 * AUTH_FAILED/QUOTA_FULL with deferred (PENDING, no retry budget) jobs
 * (H-4 / P1-6), retry backoff/expiry incl. the 24h cap (P1-10), missing
 * staging file (P1-7), unreadable config (P1-8), unexpected RuntimeException
 * sanitization (P1-9), and the 14-day forced cleanup with delete-failure
 * preservation and SUCCESS-job preservation (M-8 / P1).
 * All channels are fakes except the real {@link SftpOutboxHandler}; no network.
 */
class PhotoDeliveryAndCleanupTest extends ServiceTestSupport {

    /** Controllable fake channel handler. */
    static final class FakeHandler implements DeliveryChannelHandler {
        private final ChannelType type;
        final AtomicInteger invocations = new AtomicInteger();
        volatile RuntimeException toThrow;

        FakeHandler(ChannelType type) {
            this.type = type;
        }

        @Override
        public ChannelType channelType() {
            return type;
        }

        @Override
        public void deliver(DeliveryTarget target, String decryptedConfigJson, CollectedPhoto photo, Path stagingFile) {
            invocations.incrementAndGet();
            if (toThrow != null) {
                throw toThrow;
            }
        }
    }

    private PhotoDeliveryService deliveryService(DeliveryChannelRegistry registry) {
        return new PhotoDeliveryService(
                jobRepository, photoRepository, targetRepository, registry, cryptoService, properties, clock);
    }

    private StagingCleanupService cleanupService() {
        return new StagingCleanupService(photoRepository, jobRepository, properties, clock);
    }

    private DeliveryJob job(long jobId) {
        return jobRepository.findById(jobId).orElseThrow();
    }

    private long insertPending(long photoId, long targetId) {
        boolean inserted = jobRepository.insertPendingIfAbsent(photoId, targetId, clock.instant());
        assertTrue(inserted);
        return jobRepository.findByPhotoId(photoId).stream()
                .filter(j -> j.targetId() == targetId)
                .findFirst().orElseThrow().jobId();
    }

    @Test
    void scenario2_oneChannelSucceedsOtherFailsRetryable_keepsStagingFileAndOnlyFailedJobRetries()
            throws IOException {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        CollectedPhoto photo = insertPhotoWithStaging(source.sourceId(), "img1", "data-1".getBytes(StandardCharsets.UTF_8));
        long sftpJob = insertPending(photo.photoId(), sftp.targetId());
        long myboxJob = insertPending(photo.photoId(), mybox.targetId());

        SftpOutboxHandler realSftp = new SftpOutboxHandler(properties, new ObjectMapper());
        FakeHandler myboxHandler = new FakeHandler(ChannelType.NAVER_MYBOX);
        myboxHandler.toThrow = new DeliveryException(ErrorCategory.RETRYABLE, "simulated network failure");
        DeliveryChannelRegistry registry = new DeliveryChannelRegistry(List.of(realSftp, myboxHandler));

        DeliverySummary summary = deliveryService(registry).deliverDueJobs();
        assertEquals(2, summary.processed());
        assertEquals(1, summary.succeeded());
        assertEquals(1, summary.failed());

        // channel 1 succeeded, channel 2 failed retryably
        assertEquals(DeliveryJobStatus.SUCCESS, job(sftpJob).status());
        assertTrue(Files.isRegularFile(outboxDir.resolve("out").resolve("img1.jpg")), "SFTP outbox copy exists");

        DeliveryJob failed = job(myboxJob);
        assertEquals(DeliveryJobStatus.FAILED, failed.status());
        assertEquals(1, failed.retryCount());
        assertEquals("simulated network failure", failed.lastError());
        assertNotNull(failed.nextRetryAt());
        long backoffMinutes = Duration.between(clock.instant(), failed.nextRetryAt()).toMinutes();
        assertTrue(backoffMinutes >= 9 && backoffMinutes <= 11,
                "first retry backoff must be ~10min (min(10min*2^0,24h)), was " + backoffMinutes + "min");

        // both targets stay ACTIVE on RETRYABLE
        assertEquals(TargetStatus.ACTIVE, targetRepository.findById(sftp.targetId()).orElseThrow().status());
        assertEquals(TargetStatus.ACTIVE, targetRepository.findById(mybox.targetId()).orElseThrow().status());

        // 시나리오 #2: staging file must survive because not all jobs succeeded
        CleanupSummary cleanup = cleanupService().cleanup();
        assertEquals(0, cleanup.stagingFilesDeleted());
        assertTrue(Files.isRegularFile(Path.of(photo.stagingPath())), "staging file must be kept while a channel can retry");
        assertNotNull(photoRepository.findById(photo.photoId()).orElseThrow().stagingPath());
    }

    @Test
    void scenario3_retrySucceedsThenCleanupDeletesStagingFileAndClearsPath() throws IOException {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        CollectedPhoto photo = insertPhotoWithStaging(source.sourceId(), "img1", "data-1".getBytes(StandardCharsets.UTF_8));
        long sftpJob = insertPending(photo.photoId(), sftp.targetId());
        long myboxJob = insertPending(photo.photoId(), mybox.targetId());

        SftpOutboxHandler realSftp = new SftpOutboxHandler(properties, new ObjectMapper());
        FakeHandler myboxHandler = new FakeHandler(ChannelType.NAVER_MYBOX);
        myboxHandler.toThrow = new DeliveryException(ErrorCategory.RETRYABLE, "flaky");
        DeliveryChannelRegistry registry = new DeliveryChannelRegistry(List.of(realSftp, myboxHandler));
        PhotoDeliveryService delivery = deliveryService(registry);

        delivery.deliverDueJobs(); // mybox fails once (retry_count=1, next retry in ~10min)
        assertEquals(DeliveryJobStatus.FAILED, job(myboxJob).status());

        clock.advance(Duration.ofMinutes(11)); // retry time reached
        myboxHandler.toThrow = null;             // channel recovered
        DeliverySummary second = delivery.deliverDueJobs();
        assertEquals(1, second.processed(), "only the failed job is due again");
        assertEquals(1, second.succeeded());
        assertEquals(DeliveryJobStatus.SUCCESS, job(sftpJob).status());
        assertEquals(DeliveryJobStatus.SUCCESS, job(myboxJob).status());

        // 시나리오 #3: all jobs SUCCESS -> staging file deleted and staging_path cleared
        CleanupSummary cleanup = cleanupService().cleanup();
        assertEquals(1, cleanup.stagingFilesDeleted());
        assertFalse(Files.exists(Path.of(photo.stagingPath())), "staging file must be deleted");
        assertNull(photoRepository.findById(photo.photoId()).orElseThrow().stagingPath(),
                "staging_path must be cleared to NULL");
    }

    @Test
    void authFailedShortCircuitsRemainingJobsOfThatTargetInSameBatchButNotOtherTargets() throws IOException {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        CollectedPhoto p1 = insertPhotoWithStaging(source.sourceId(), "img1", "d1".getBytes(StandardCharsets.UTF_8));
        CollectedPhoto p2 = insertPhotoWithStaging(source.sourceId(), "img2", "d2".getBytes(StandardCharsets.UTF_8));
        long p1Sftp = insertPending(p1.photoId(), sftp.targetId());
        long p1Mybox = insertPending(p1.photoId(), mybox.targetId());
        long p2Sftp = insertPending(p2.photoId(), sftp.targetId());
        long p2Mybox = insertPending(p2.photoId(), mybox.targetId());

        SftpOutboxHandler realSftp = new SftpOutboxHandler(properties, new ObjectMapper());
        FakeHandler myboxHandler = new FakeHandler(ChannelType.NAVER_MYBOX);
        myboxHandler.toThrow = new DeliveryException(ErrorCategory.AUTH_FAILED, "invalid token");
        DeliveryChannelRegistry registry = new DeliveryChannelRegistry(List.of(realSftp, myboxHandler));

        DeliverySummary summary = deliveryService(registry).deliverDueJobs();

        // jobs are processed in job_id order: p1-sftp, p1-mybox, p2-sftp, p2-mybox
        assertEquals(3, summary.processed(), "p2-mybox is skipped via short-circuit, not processed");
        assertEquals(1, summary.skippedShortCircuited());
        assertEquals(2, summary.succeeded(), "both SFTP jobs succeed");
        assertEquals(1, myboxHandler.invocations.get(),
                "the broken target's handler must NOT be called again in the same batch");

        assertEquals(TargetStatus.AUTH_FAILED, targetRepository.findById(mybox.targetId()).orElseThrow().status());
        assertEquals(DeliveryJobStatus.SUCCESS, job(p1Sftp).status());
        assertEquals(DeliveryJobStatus.SUCCESS, job(p2Sftp).status());
        // H-4: the failing job is DEFERRED, not failed/expired — PENDING, retry budget untouched
        DeliveryJob deferred = job(p1Mybox);
        assertEquals(DeliveryJobStatus.PENDING, deferred.status());
        assertEquals(0, deferred.retryCount(), "AUTH_FAILED must not consume retry budget");
        assertNull(deferred.nextRetryAt(), "no backoff wait for a deferred job");
        assertEquals("invalid token", deferred.lastError());
        assertEquals(DeliveryJobStatus.PENDING, job(p2Mybox).status(),
                "the short-circuited job is left untouched (not called, not failed)");

        // staging files of both photos remain (not all jobs succeeded)
        assertTrue(Files.isRegularFile(Path.of(p1.stagingPath())));
        assertTrue(Files.isRegularFile(Path.of(p2.stagingPath())));
        // and the healthy channel still delivered both files
        assertTrue(Files.isRegularFile(outboxDir.resolve("out").resolve("img1.jpg")));
        assertTrue(Files.isRegularFile(outboxDir.resolve("out").resolve("img2.jpg")));
    }

    @Test
    void p1_6_afterReactivationDeferredJobsAreDeliveredImmediatelyWithoutBackoffOrBudgetLoss() throws IOException {
        properties.setMaxRetryCount(10);
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        CollectedPhoto p1 = insertPhotoWithStaging(source.sourceId(), "img1", "d1".getBytes(StandardCharsets.UTF_8));
        CollectedPhoto p2 = insertPhotoWithStaging(source.sourceId(), "img2", "d2".getBytes(StandardCharsets.UTF_8));
        long j1 = insertPending(p1.photoId(), mybox.targetId());
        long j2 = insertPending(p2.photoId(), mybox.targetId());
        // simulate a job that already burned almost its whole retry budget
        jdbcTemplate.update("UPDATE delivery_jobs SET retry_count = ? WHERE job_id = ?", 9, j1);

        FakeHandler myboxHandler = new FakeHandler(ChannelType.NAVER_MYBOX);
        myboxHandler.toThrow = new DeliveryException(ErrorCategory.AUTH_FAILED, "token expired");
        PhotoDeliveryService delivery = deliveryService(new DeliveryChannelRegistry(List.of(myboxHandler)));

        DeliverySummary first = delivery.deliverDueJobs();
        assertEquals(1, first.processed());
        assertEquals(1, first.skippedShortCircuited());
        assertEquals(TargetStatus.AUTH_FAILED, targetRepository.findById(mybox.targetId()).orElseThrow().status());
        assertEquals(DeliveryJobStatus.PENDING, job(j1).status());
        assertEquals(9, job(j1).retryCount(), "retry budget must NOT be consumed by AUTH_FAILED");
        assertNull(job(j1).nextRetryAt());
        assertEquals(DeliveryJobStatus.PENDING, job(j2).status());

        // user re-authenticates -> target ACTIVE again; NO clock advance, no backoff wait
        targetRepository.updateStatus(mybox.targetId(), TargetStatus.ACTIVE);
        myboxHandler.toThrow = null;
        DeliverySummary second = delivery.deliverDueJobs();
        assertEquals(2, second.processed(), "both deferred jobs are due immediately after reactivation");
        assertEquals(2, second.succeeded());
        assertEquals(DeliveryJobStatus.SUCCESS, job(j1).status());
        assertEquals(DeliveryJobStatus.SUCCESS, job(j2).status());
        assertEquals(9, job(j1).retryCount(), "still no budget consumed");
    }

    @Test
    void quotaFullShortCircuitsTargetAndSetsQuotaFullStatus() throws IOException {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        CollectedPhoto p1 = insertPhotoWithStaging(source.sourceId(), "img1", "d1".getBytes(StandardCharsets.UTF_8));
        CollectedPhoto p2 = insertPhotoWithStaging(source.sourceId(), "img2", "d2".getBytes(StandardCharsets.UTF_8));
        long j1 = insertPending(p1.photoId(), mybox.targetId());
        long j2 = insertPending(p2.photoId(), mybox.targetId());

        FakeHandler myboxHandler = new FakeHandler(ChannelType.NAVER_MYBOX);
        myboxHandler.toThrow = new DeliveryException(ErrorCategory.QUOTA_FULL, "storage full");
        DeliveryChannelRegistry registry = new DeliveryChannelRegistry(List.of(myboxHandler));

        DeliverySummary summary = deliveryService(registry).deliverDueJobs();
        assertEquals(1, summary.processed());
        assertEquals(1, summary.skippedShortCircuited());
        assertEquals(1, myboxHandler.invocations.get());
        assertEquals(TargetStatus.QUOTA_FULL, targetRepository.findById(mybox.targetId()).orElseThrow().status());
        // H-4: deferred as PENDING, no budget consumed
        assertEquals(DeliveryJobStatus.PENDING, job(j1).status());
        assertEquals(0, job(j1).retryCount());
        assertEquals("storage full", job(j1).lastError());
        assertEquals(DeliveryJobStatus.PENDING, job(j2).status(), "second job short-circuited without handler call");
    }

    @Test
    void p1_8_unreadableTargetConfigTransitionsTargetToAuthFailedAndDefersJobAsPending() throws IOException {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        // target whose encrypted config is NOT valid ciphertext
        DeliveryTarget broken = targetRepository.insert(new DeliveryTarget(
                0, user.userId(), "broken", ChannelType.NAVER_MYBOX, "not-a-valid-ciphertext",
                TargetStatus.ACTIVE, null));
        subscriptionRepository.upsert(source.sourceId(), broken.targetId(), true);

        CollectedPhoto photo = insertPhotoWithStaging(source.sourceId(), "img1", "d1".getBytes(StandardCharsets.UTF_8));
        long j = insertPending(photo.photoId(), broken.targetId());

        FakeHandler myboxHandler = new FakeHandler(ChannelType.NAVER_MYBOX);
        DeliverySummary summary = deliveryService(new DeliveryChannelRegistry(List.of(myboxHandler))).deliverDueJobs();

        assertEquals(0, myboxHandler.invocations.get(), "handler must not be called when the config cannot be decrypted");
        assertEquals(TargetStatus.AUTH_FAILED, targetRepository.findById(broken.targetId()).orElseThrow().status());
        DeliveryJob job = job(j);
        assertEquals(DeliveryJobStatus.PENDING, job.status(), "CryptoException defers the job as PENDING (H-4)");
        assertEquals(0, job.retryCount());
        assertNull(job.nextRetryAt());
        assertNotNull(job.lastError());
        assertFalse(job.lastError().contains("not-a-valid-ciphertext"), "ciphertext must not leak into last_error");
        assertEquals(1, summary.failed());
    }

    @Test
    void p1_7_missingStagingFileExpiresTheJobAsUnrecoverable() throws IOException {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        // photo row points at a staging file that does not exist on disk
        CollectedPhoto photo = photoRepository.insertOrIgnore(new CollectedPhoto(
                0, source.sourceId(), "r1", "img-gone", Instant.parse("2026-05-20T06:30:00Z"),
                "img-gone.jpg", stagingDir.resolve("no-such-file.jpg").toAbsolutePath().toString(), null))
                .orElseThrow();
        long j = insertPending(photo.photoId(), mybox.targetId());

        FakeHandler myboxHandler = new FakeHandler(ChannelType.NAVER_MYBOX);
        deliveryService(new DeliveryChannelRegistry(List.of(myboxHandler))).deliverDueJobs();

        assertEquals(0, myboxHandler.invocations.get());
        DeliveryJob job = job(j);
        assertEquals(DeliveryJobStatus.EXPIRED, job.status(), "missing staging file is unrecoverable");
        assertNull(job.nextRetryAt());
        assertTrue(job.lastError().contains("Staging file is missing"));
    }

    @Test
    void p1_9_unexpectedRuntimeExceptionIsRecordedAsStaticSummaryWithoutSensitiveMessage() throws IOException {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        CollectedPhoto photo = insertPhotoWithStaging(source.sourceId(), "img1", "d1".getBytes(StandardCharsets.UTF_8));
        long j = insertPending(photo.photoId(), mybox.targetId());

        FakeHandler myboxHandler = new FakeHandler(ChannelType.NAVER_MYBOX);
        myboxHandler.toThrow = new RuntimeException("sensitive detail: PAT=PAT-SECRET-777 at /etc/secret");
        deliveryService(new DeliveryChannelRegistry(List.of(myboxHandler))).deliverDueJobs();

        DeliveryJob job = job(j);
        assertEquals(DeliveryJobStatus.FAILED, job.status(), "unexpected errors are retryable");
        assertEquals(1, job.retryCount());
        assertEquals("Unexpected error (RuntimeException)", job.lastError(),
                "M-9: last_error must be a static summary, never the raw message");
        assertFalse(job.lastError().contains("PAT-SECRET-777"));
        assertFalse(job.lastError().contains("/etc/secret"));
    }

    @Test
    void retryableFailureExpiresAfterMaxRetryCountWithBackoffCap() throws IOException {
        properties.setMaxRetryCount(2);
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        CollectedPhoto photo = insertPhotoWithStaging(source.sourceId(), "img1", "d1".getBytes(StandardCharsets.UTF_8));
        long j = insertPending(photo.photoId(), mybox.targetId());

        FakeHandler myboxHandler = new FakeHandler(ChannelType.NAVER_MYBOX);
        myboxHandler.toThrow = new DeliveryException(ErrorCategory.RETRYABLE, "still down");
        PhotoDeliveryService delivery = deliveryService(new DeliveryChannelRegistry(List.of(myboxHandler)));

        delivery.deliverDueJobs(); // retry 1 (1+1 < 2 -> FAILED, backoff 10min)
        assertEquals(DeliveryJobStatus.FAILED, job(j).status());
        assertEquals(1, job(j).retryCount());

        clock.advance(Duration.ofMinutes(11));
        delivery.deliverDueJobs(); // retry budget exhausted (1+1 >= 2) -> EXPIRED
        DeliveryJob expired = job(j);
        assertEquals(DeliveryJobStatus.EXPIRED, expired.status());
        assertEquals(1, expired.retryCount(), "markExpired keeps the recorded retry count");
        assertNull(expired.nextRetryAt());
        assertEquals("still down", expired.lastError());
        assertTrue(expired.lastError().length() <= 200, "last_error must be length-capped");
    }

    @Test
    void p1_10_backoffIsCappedAt24Hours() throws IOException {
        properties.setMaxRetryCount(10);
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        CollectedPhoto photo = insertPhotoWithStaging(source.sourceId(), "img1", "d1".getBytes(StandardCharsets.UTF_8));
        long j = insertPending(photo.photoId(), mybox.targetId());
        // retry_count = 8 -> raw backoff would be 10min * 2^8 = 2560min, capped at 1440min (24h)
        jdbcTemplate.update("UPDATE delivery_jobs SET retry_count = ? WHERE job_id = ?", 8, j);

        FakeHandler myboxHandler = new FakeHandler(ChannelType.NAVER_MYBOX);
        myboxHandler.toThrow = new DeliveryException(ErrorCategory.RETRYABLE, "down");
        deliveryService(new DeliveryChannelRegistry(List.of(myboxHandler))).deliverDueJobs();

        DeliveryJob failed = job(j);
        assertEquals(DeliveryJobStatus.FAILED, failed.status());
        long backoffMinutes = Duration.between(clock.instant(), failed.nextRetryAt()).toMinutes();
        assertTrue(backoffMinutes <= 24 * 60, "backoff must be capped at 24h but was " + backoffMinutes + "min");
        assertTrue(backoffMinutes >= 24 * 60 - 1, "with retry_count=8 the cap of exactly 24h must apply");
    }

    @Test
    void unfinishedPhotoOlderThanRetentionIsForceExpiredAndStagingDeleted() throws IOException {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        CollectedPhoto photo = insertPhotoWithStaging(source.sourceId(), "img1", "d1".getBytes(StandardCharsets.UTF_8));
        long j = insertPending(photo.photoId(), mybox.targetId());
        Path stagingFile = Path.of(photo.stagingPath());

        // fresh photo: not expired yet
        CleanupSummary fresh = cleanupService().cleanup();
        assertEquals(0, fresh.stagingFilesDeleted());
        assertEquals(0, fresh.photosForceExpired());
        assertEquals(DeliveryJobStatus.PENDING, job(j).status());

        clock.advance(Duration.ofDays(15)); // retention is 14 days
        CleanupSummary cleanup = cleanupService().cleanup();
        assertEquals(1, cleanup.photosForceExpired());
        assertEquals(DeliveryJobStatus.EXPIRED, job(j).status(), "open jobs of the photo must expire");
        assertFalse(Files.exists(stagingFile), "staging file must be force-deleted");
        assertNull(photoRepository.findById(photo.photoId()).orElseThrow().stagingPath());
    }

    @Test
    void m8_deleteFailureKeepsStagingPathForRetryAndMixedSuccessJobsArePreserved() throws IOException {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(source.sourceId(), mybox.targetId(), true);

        // photo whose staging_path is a NON-EMPTY DIRECTORY: deleteIfExists fails with IOException
        Path dirAsStaging = stagingDir.resolve("img-blocked.jpg");
        Files.createDirectories(dirAsStaging);
        Files.write(dirAsStaging.resolve("occupant"), new byte[] {1});
        CollectedPhoto photo = photoRepository.insertOrIgnore(new CollectedPhoto(
                0, source.sourceId(), "r1", "img-blocked", Instant.parse("2026-05-20T06:30:00Z"),
                "img-blocked.jpg", dirAsStaging.toAbsolutePath().toString(), null))
                .orElseThrow();
        long jSuccess = insertPending(photo.photoId(), sftp.targetId());
        long jPending = insertPending(photo.photoId(), mybox.targetId());
        jobRepository.markSuccess(jSuccess, clock.instant()); // one channel already succeeded

        clock.advance(Duration.ofDays(15)); // past the 14-day retention
        CleanupSummary cleanup = cleanupService().cleanup();

        assertEquals(1, cleanup.photosForceExpired());
        // SUCCESS job is preserved, the PENDING one expired (markExpiredByPhotoId only touches open jobs)
        assertEquals(DeliveryJobStatus.SUCCESS, job(jSuccess).status(), "SUCCESS jobs must be preserved");
        assertEquals(DeliveryJobStatus.EXPIRED, job(jPending).status());
        // M-8: the delete failed (non-empty dir) -> staging_path must be KEPT for the next batch
        assertNotNull(photoRepository.findById(photo.photoId()).orElseThrow().stagingPath(),
                "staging_path must be preserved when the forced delete fails");
        assertTrue(Files.isDirectory(dirAsStaging));
    }
}
