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

/**
 * Tests for {@link PhotoDeliveryService} + {@link StagingCleanupService},
 * covering AGENTS.md 4장 시나리오 #2/#3, short-circuit blocking for
 * AUTH_FAILED/QUOTA_FULL, retry backoff/expiry, and the 14-day forced
 * cleanup (SPEC.md 5.3). All channels are fakes except the real
 * {@link SftpOutboxHandler}; no network is touched.
 */
class PhotoDeliveryAndCleanupTest extends ServiceTestSupport {

    /** Controllable fake channel handler. */
    static final class FakeHandler implements DeliveryChannelHandler {
        private final ChannelType type;
        final AtomicInteger invocations = new AtomicInteger();
        volatile DeliveryException toThrow;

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

        SftpOutboxHandler realSftp = new SftpOutboxHandler(properties);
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

        SftpOutboxHandler realSftp = new SftpOutboxHandler(properties);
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

        SftpOutboxHandler realSftp = new SftpOutboxHandler(properties);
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
        assertEquals(DeliveryJobStatus.FAILED, job(p1Mybox).status(), "the failing job itself is recorded");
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
        assertEquals(DeliveryJobStatus.FAILED, job(j1).status());
        assertEquals(DeliveryJobStatus.PENDING, job(j2).status(), "second job short-circuited without handler call");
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

    private long insertPending(long photoId, long targetId) {
        boolean inserted = jobRepository.insertPendingIfAbsent(photoId, targetId, clock.instant());
        assertTrue(inserted);
        return jobRepository.findByPhotoId(photoId).stream()
                .filter(job -> job.targetId() == targetId)
                .findFirst().orElseThrow().jobId();
    }
}
