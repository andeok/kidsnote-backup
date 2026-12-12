package com.kidsnote.backup.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.channel.DeliveryChannelRegistry;
import com.kidsnote.backup.channel.SftpOutboxHandler;
import com.kidsnote.backup.client.KidsnoteApiClient;
import com.kidsnote.backup.client.KidsnoteReportImage;
import com.kidsnote.backup.client.KidsnoteSession;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.DeliveryJobStatus;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.util.ExifNormalizer;

/**
 * Integration test for {@link BackupBatchService}: the full
 * collect -> deliver -> cleanup pipeline over a real (temp-file) SQLite DB
 * with a fake kidsnote client and the real SFTP outbox handler, plus the
 * AtomicBoolean guard against concurrent duplicate batch runs.
 */
class BackupBatchServiceTest extends ServiceTestSupport {

    static final class FakeKidsnoteApiClient implements KidsnoteApiClient {
        volatile List<KidsnoteReportImage> images = List.of();
        volatile CountDownLatch downloadStarted;
        volatile CountDownLatch releaseDownload;

        @Override
        public KidsnoteSession login(String username, String password) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<KidsnoteReportImage> fetchReportImages(String sessionId, String childId) {
            return images;
        }

        @Override
        public void downloadImage(URI imageUrl, Path destination) {
            try {
                if (downloadStarted != null) {
                    downloadStarted.countDown();
                    releaseDownload.await(10, TimeUnit.SECONDS);
                }
                Files.createDirectories(destination.getParent());
                Files.write(destination, ("img:" + imageUrl).getBytes(StandardCharsets.UTF_8));
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private BackupBatchService newBatchService(FakeKidsnoteApiClient fake, RecordingSleeper sleeper) {
        KidsnoteCollectionService collection = new KidsnoteCollectionService(
                sourceRepository, targetRepository, photoRepository, jobRepository,
                fake, cryptoService, new ExifNormalizer(properties), properties, sleeper, transactionManager(), clock);
        DeliveryChannelRegistry registry = new DeliveryChannelRegistry(
                List.of(new SftpOutboxHandler(properties, new tools.jackson.databind.ObjectMapper())));
        PhotoDeliveryService delivery = new PhotoDeliveryService(
                jobRepository, photoRepository, targetRepository, registry, cryptoService, properties, clock);
        StagingCleanupService cleanup = new StagingCleanupService(photoRepository, jobRepository, properties, clock);
        return new BackupBatchService(collection, delivery, cleanup, clock);
    }

    @Test
    void fullPipelineCollectsDeliversAndCleansUp() {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);

        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        fake.images = List.of(new KidsnoteReportImage("r1", "img1",
                URI.create("https://cdn.example.com/1.jpg"),
                Instant.parse("2026-05-20T06:30:00Z"), "A.jpg"));

        BatchRunSummary summary = newBatchService(fake, new RecordingSleeper()).runBatch();

        assertTrue(summary.executed());
        assertEquals(1, summary.collection().sourcesVisited());
        assertEquals(1, summary.collection().photosCollected());
        assertEquals(1, summary.delivery().processed());
        assertEquals(1, summary.delivery().succeeded());
        assertEquals(1, summary.cleanup().stagingFilesDeleted(), "all jobs SUCCESS -> staging cleaned");

        var photo = photoRepository.findBySourceIdAndImageId(source.sourceId(), "img1").orElseThrow();
        assertNull(photo.stagingPath(), "staging_path cleared after cleanup");
        // H-3: staging file lived under the per-source subdirectory
        assertFalse(Files.exists(stagingDir.resolve("src-" + source.sourceId()).resolve("img1-A.jpg")),
                "staging file deleted");
        assertTrue(Files.isRegularFile(outboxDir.resolve("out").resolve("img1-A.jpg")),
                "delivered into the outbox under the staging file name");
        assertEquals(DeliveryJobStatus.SUCCESS, jobRepository.findByPhotoId(photo.photoId()).get(0).status());
    }

    @Test
    void concurrentRunsAreCollapsedByAtomicBoolean() throws Exception {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);

        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        fake.images = List.of(new KidsnoteReportImage("r1", "img1",
                URI.create("https://cdn.example.com/1.jpg"),
                Instant.parse("2026-05-20T06:30:00Z"), "A.jpg"));
        fake.downloadStarted = new CountDownLatch(1);
        fake.releaseDownload = new CountDownLatch(1);

        BackupBatchService batch = newBatchService(fake, new RecordingSleeper());

        AtomicReference<BatchRunSummary> first = new AtomicReference<>();
        Thread worker = new Thread(() -> first.set(batch.runBatch()));
        worker.start();
        assertTrue(fake.downloadStarted.await(10, TimeUnit.SECONDS), "first batch must reach the download step");

        // while the first batch is still running, a second trigger must be skipped
        BatchRunSummary concurrent = batch.runBatch();
        assertFalse(concurrent.executed(), "duplicate concurrent run must be skipped");

        fake.releaseDownload.countDown();
        worker.join(10_000);
        assertTrue(first.get().executed(), "the first batch completes normally");
        assertEquals(1, first.get().collection().photosCollected());
    }

    /**
     * Phase 5 hardening: when {@code manualExecutor.submit(...)} throws
     * (e.g. {@link java.util.concurrent.RejectedExecutionException} after the
     * executor was shut down), {@code triggerManualRunAsync()} must release the
     * {@code running} lock again before rethrowing, so
     * {@code GET /api/admin/batch/status} never reports a phantom running batch.
     */
    @Test
    void triggerManualRunAsyncRestoresRunningFlagWhenExecutorRejectsSubmission() {
        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        KidsnoteCollectionService collection = new KidsnoteCollectionService(
                sourceRepository, targetRepository, photoRepository, jobRepository,
                fake, cryptoService, new ExifNormalizer(properties), properties, new RecordingSleeper(),
                transactionManager(), clock);
        DeliveryChannelRegistry registry = new DeliveryChannelRegistry(
                List.of(new SftpOutboxHandler(properties, new tools.jackson.databind.ObjectMapper())));
        PhotoDeliveryService delivery = new PhotoDeliveryService(
                jobRepository, photoRepository, targetRepository, registry, cryptoService, properties, clock);
        StagingCleanupService cleanup = new StagingCleanupService(photoRepository, jobRepository, properties, clock);

        // A shut-down executor rejects every submission with RejectedExecutionException.
        java.util.concurrent.ExecutorService rejecting = java.util.concurrent.Executors.newSingleThreadExecutor();
        rejecting.shutdownNow();

        BackupBatchService batch = new BackupBatchService(collection, delivery, cleanup, clock, rejecting);
        assertFalse(batch.status().running(), "must start idle");

        org.junit.jupiter.api.Assertions.assertThrows(
                java.util.concurrent.RejectedExecutionException.class,
                batch::triggerManualRunAsync,
                "the rejection must be rethrown to the caller (-> 500/409 handling upstream)");
        assertFalse(batch.status().running(), "running lock must be released again after the rejection");
        assertNull(batch.status().lastSummary());
    }
}
