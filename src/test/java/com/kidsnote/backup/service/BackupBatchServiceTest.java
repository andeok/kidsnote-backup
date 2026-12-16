package com.kidsnote.backup.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
import com.kidsnote.backup.domain.SourceStatus;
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
        /** Records every sinceInclusive passed to the 3-arg fetch (per-source runs). */
        final List<Instant> sinceValues = new CopyOnWriteArrayList<>();

        @Override
        public KidsnoteSession login(String username, String password) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<KidsnoteReportImage> fetchReportImages(String sessionId, String childId) {
            return images;
        }

        @Override
        public List<KidsnoteReportImage> fetchReportImages(String sessionId, String childId, Instant sinceInclusive) {
            sinceValues.add(sinceInclusive);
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
        return newBatchService(fake, sleeper, null);
    }

    private BackupBatchService newBatchService(
            KidsnoteApiClient fake, RecordingSleeper sleeper, WebhookAlertService webhookAlertService) {
        return newBatchService(fake, sleeper, webhookAlertService, Executors.newSingleThreadExecutor());
    }

    private BackupBatchService newBatchService(
            KidsnoteApiClient fake,
            RecordingSleeper sleeper,
            WebhookAlertService webhookAlertService,
            ExecutorService executor) {
        KidsnoteCollectionService collection = new KidsnoteCollectionService(
                sourceRepository, targetRepository, photoRepository, jobRepository,
                fake, cryptoService, new ExifNormalizer(properties), properties, sleeper, transactionManager(), clock);
        DeliveryChannelRegistry registry = new DeliveryChannelRegistry(
                List.of(new SftpOutboxHandler(properties, new tools.jackson.databind.ObjectMapper())));
        PhotoDeliveryService delivery = new PhotoDeliveryService(
                jobRepository, photoRepository, targetRepository, registry, cryptoService, properties, clock);
        StagingCleanupService cleanup = new StagingCleanupService(photoRepository, jobRepository, properties, clock);
        return new BackupBatchService(collection, delivery, cleanup, clock, executor, webhookAlertService);
    }

    /**
     * Executor that runs every submitted task immediately on the calling
     * thread, so {@code triggerManualSourceRunAsync(...)} is deterministic in
     * tests (the work is done when the call returns).
     */
    static final class SameThreadExecutor extends java.util.concurrent.AbstractExecutorService {
        private boolean shutdown;

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }

    /** Records {@code notifyBackupCompleted} and {@code notifyBackupNoNewMedia} calls without any network. */
    static class RecordingWebhookAlertService extends WebhookAlertService {
        record BackupCall(long ownerUserId, String sourceSummary, int photosCollected) {
        }

        record NoNewMediaCall(long ownerUserId, String sourceSummary, String checkedTimeKst) {
        }

        final List<BackupCall> backupCalls = new CopyOnWriteArrayList<>();
        final List<NoNewMediaCall> noNewMediaCalls = new CopyOnWriteArrayList<>();

        RecordingWebhookAlertService() {
            super(null, null, null,
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                    new tools.jackson.databind.ObjectMapper());
        }

        @Override
        public void notifyBackupCompleted(long ownerUserId, String sourceSummary, int photosCollected) {
            backupCalls.add(new BackupCall(ownerUserId, sourceSummary, photosCollected));
        }

        @Override
        public void notifyBackupNoNewMedia(long ownerUserId, String sourceSummary, String checkedTimeKst) {
            noNewMediaCalls.add(new NoNewMediaCall(ownerUserId, sourceSummary, checkedTimeKst));
        }
    }

    /** Always throws — verifies the batch summary is unaffected by alert failures. */
    static final class ThrowingWebhookAlertService extends RecordingWebhookAlertService {
        @Override
        public void notifyBackupCompleted(long ownerUserId, String sourceSummary, int photosCollected) {
            throw new IllegalStateException("boom");
        }
    }

    private static KidsnoteReportImage image(String reportId, String imageId, String fileName) {
        return new KidsnoteReportImage(reportId, imageId,
                URI.create("https://cdn.example.com/" + imageId + ".jpg"),
                Instant.parse("2026-05-20T06:30:00Z"), fileName);
    }

    private KidsnoteSource insertLabeledSource(long ownerUserId, String label, String childId, String sessionId) {
        return sourceRepository.insert(new KidsnoteSource(
                0, ownerUserId, label,
                cryptoService.encrypt(childId), cryptoService.encrypt(sessionId),
                SourceStatus.ACTIVE, null, null));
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

    // ---------- backup-completed webhook alerts (per-owner isolation) ----------

    @Test
    void backupCompletedAlertSentToOwnerAfterDeliveryAndCleanupWhenPhotosCollected() {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);

        var fake = new KidsnoteCollectionServiceTest.FakeKidsnoteApiClient();
        fake.imagesByChild.put("childB", List.of(image("r1", "img1", "A.jpg"), image("r1", "img2", "B.jpg")));

        RecordingWebhookAlertService webhook = new RecordingWebhookAlertService();
        BatchRunSummary summary = newBatchService(fake, new RecordingSleeper(), webhook).runBatch();

        assertTrue(summary.executed());
        assertEquals(2, summary.collection().photosCollected());
        assertEquals(2, summary.delivery().succeeded(), "delivery ran before the alert");
        assertEquals(1, webhook.backupCalls.size());
        var call = webhook.backupCalls.get(0);
        assertEquals(user.userId(), call.ownerUserId());
        assertEquals(2, call.photosCollected());
        assertEquals(source.label(), call.sourceSummary(), "single source -> its label is the summary");
    }

    @Test
    void noBackupCompletedAlertWhenNothingWasCollected() {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);

        var fake = new KidsnoteCollectionServiceTest.FakeKidsnoteApiClient(); // no images
        RecordingWebhookAlertService webhook = new RecordingWebhookAlertService();
        BatchRunSummary summary = newBatchService(fake, new RecordingSleeper(), webhook).runBatch();

        assertTrue(summary.executed());
        assertEquals(0, summary.collection().photosCollected());
        assertTrue(webhook.backupCalls.isEmpty(), "a regular run with 0 new photos must never alert");
    }

    @Test
    void backupCompletedAlertsAreIsolatedPerOwnerAcrossUsers() {
        User userA = insertUser("ua");
        User userB = insertUser("ub");
        KidsnoteSource sourceA = insertSource(userA.userId(), "childA", "sessA");
        KidsnoteSource sourceB = insertSource(userB.userId(), "childB", "sessB");
        DeliveryTarget targetA = insertTarget(userA.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"outA\"}");
        DeliveryTarget targetB = insertTarget(userB.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"outB\"}");
        subscriptionRepository.upsert(sourceA.sourceId(), targetA.targetId(), true);
        subscriptionRepository.upsert(sourceB.sourceId(), targetB.targetId(), true);

        var fake = new KidsnoteCollectionServiceTest.FakeKidsnoteApiClient();
        fake.imagesByChild.put("childA", List.of(image("rA", "a1", "A1.jpg"), image("rA", "a2", "A2.jpg")));
        fake.imagesByChild.put("childB", List.of(
                image("rB", "b1", "B1.jpg"), image("rB", "b2", "B2.jpg"), image("rB", "b3", "B3.jpg")));

        RecordingWebhookAlertService webhook = new RecordingWebhookAlertService();
        BatchRunSummary summary = newBatchService(fake, new RecordingSleeper(), webhook).runBatch();

        assertEquals(5, summary.collection().photosCollected());
        assertEquals(2, webhook.backupCalls.size(), "one alert per owning user");

        var callA = webhook.backupCalls.stream()
                .filter(c -> c.ownerUserId() == userA.userId()).findFirst().orElseThrow();
        assertEquals(2, callA.photosCollected(), "user A must only see A's own 2 collected photos");
        assertEquals(sourceA.label(), callA.sourceSummary());

        var callB = webhook.backupCalls.stream()
                .filter(c -> c.ownerUserId() == userB.userId()).findFirst().orElseThrow();
        assertEquals(3, callB.photosCollected(), "user B must only see B's own 3 collected photos");
        assertEquals(sourceB.label(), callB.sourceSummary());
    }

    @Test
    void multipleSourcesOfOneOwnerAreAggregatedIntoASingleAlert() {
        User user = insertUser("u1");
        KidsnoteSource first = insertLabeledSource(user.userId(), "첫째 아이", "childA", "sessA");
        KidsnoteSource second = insertLabeledSource(user.userId(), "둘째 아이", "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(first.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(second.sourceId(), sftp.targetId(), true);

        var fake = new KidsnoteCollectionServiceTest.FakeKidsnoteApiClient();
        fake.imagesByChild.put("childA", List.of(image("rA", "a1", "A1.jpg"), image("rA", "a2", "A2.jpg")));
        fake.imagesByChild.put("childB", List.of(image("rB", "b1", "B1.jpg")));

        RecordingWebhookAlertService webhook = new RecordingWebhookAlertService();
        BatchRunSummary summary = newBatchService(fake, new RecordingSleeper(), webhook).runBatch();

        assertEquals(3, summary.collection().photosCollected());
        assertEquals(1, webhook.backupCalls.size(), "one aggregated alert for the single owner");
        var call = webhook.backupCalls.get(0);
        assertEquals(user.userId(), call.ownerUserId());
        assertEquals(3, call.photosCollected());
        assertEquals("첫째 아이 2장, 둘째 아이 1장", call.sourceSummary(),
                "multiple sources -> 'label N장, label M장' (source_id order)");
    }

    @Test
    void throwingAlertServiceDoesNotAffectTheBatchSummary() {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);

        var fake = new KidsnoteCollectionServiceTest.FakeKidsnoteApiClient();
        fake.imagesByChild.put("childB", List.of(image("r1", "img1", "A.jpg")));

        BatchRunSummary summary = newBatchService(fake, new RecordingSleeper(), new ThrowingWebhookAlertService())
                .runBatch();

        assertTrue(summary.executed(), "alert failure must not break the batch");
        assertEquals(1, summary.collection().photosCollected());
        assertEquals(1, summary.delivery().succeeded());
    }

    // ---------- per-source manual backup (POST /api/sources/{id}/backup) ----------

    /**
     * The core user self-service flow: {@code triggerManualSourceRunAsync}
     * collects ONLY the given source, then runs delivery + cleanup over the
     * due jobs and finally sends exactly one {@code notifyBackupCompleted}
     * alert to the owner of that source.
     */
    @Test
    void manualSourceRunCollectsOnlyThatSourceThenDeliversCleansUpAndAlertsOwner() {
        User userA = insertUser("ua");
        User userB = insertUser("ub");
        KidsnoteSource sourceA = insertSource(userA.userId(), "childA", "sessA");
        KidsnoteSource sourceB = insertSource(userB.userId(), "childB", "sessB");
        DeliveryTarget targetA = insertTarget(userA.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"outA\"}");
        DeliveryTarget targetB = insertTarget(userB.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"outB\"}");
        subscriptionRepository.upsert(sourceA.sourceId(), targetA.targetId(), true);
        subscriptionRepository.upsert(sourceB.sourceId(), targetB.targetId(), true);

        var fake = new KidsnoteCollectionServiceTest.FakeKidsnoteApiClient();
        fake.imagesByChild.put("childA", List.of(image("rA", "a1", "A1.jpg"), image("rA", "a2", "A2.jpg")));
        fake.imagesByChild.put("childB", List.of(image("rB", "b1", "B1.jpg"), image("rB", "b2", "B2.jpg"),
                image("rB", "b3", "B3.jpg")));

        RecordingWebhookAlertService webhook = new RecordingWebhookAlertService();
        BackupBatchService batch = newBatchService(fake, new RecordingSleeper(), webhook, new SameThreadExecutor());

        assertTrue(batch.triggerManualSourceRunAsync(sourceA.sourceId(), null), "run must be accepted");

        BatchRunSummary summary = batch.status().lastSummary();
        assertNotNull(summary, "the async run must update lastSummary");
        assertTrue(summary.executed());
        assertEquals(1, summary.collection().sourcesVisited(), "only the triggered source is collected");
        assertEquals(2, summary.collection().photosCollected());
        assertEquals(2, summary.delivery().processed(), "delivery runs after collection");
        assertEquals(2, summary.delivery().succeeded());
        assertEquals(2, summary.cleanup().stagingFilesDeleted(), "cleanup runs after delivery");

        // The OTHER source was not collected at all.
        assertTrue(photoRepository.findBySourceIdAndImageId(sourceB.sourceId(), "b1").isEmpty(),
                "source B must stay untouched");

        var photo = photoRepository.findBySourceIdAndImageId(sourceA.sourceId(), "a1").orElseThrow();
        assertNull(photo.stagingPath(), "staging_path cleared after cleanup");
        assertFalse(Files.exists(stagingDir.resolve("src-" + sourceA.sourceId()).resolve("a1-A1.jpg")),
                "staging file deleted");
        assertTrue(Files.isRegularFile(outboxDir.resolve("outA").resolve("a1-A1.jpg")),
                "delivered into the outbox under the staging file name");
        assertEquals(DeliveryJobStatus.SUCCESS, jobRepository.findByPhotoId(photo.photoId()).get(0).status());

        // Exactly one backup-completed alert, for the triggered source's owner only.
        assertEquals(1, webhook.backupCalls.size());
        var call = webhook.backupCalls.get(0);
        assertEquals(userA.userId(), call.ownerUserId());
        assertEquals(2, call.photosCollected());
        assertEquals(sourceA.label(), call.sourceSummary());
    }

    /** The {@code sinceInclusive} bound (KST day 00:00) is passed down to collection. */
    @Test
    void manualSourceRunPassesSinceInclusiveDownToCollection() {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);

        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        fake.images = List.of(image("r1", "img1", "A.jpg"));
        BackupBatchService batch = newBatchService(fake, new RecordingSleeper(), null, new SameThreadExecutor());

        Instant since = Instant.parse("2026-03-31T15:00:00Z"); // == 2026-04-01 00:00:00 KST
        assertTrue(batch.triggerManualSourceRunAsync(source.sourceId(), since));
        assertEquals(List.of(since), fake.sinceValues, "sinceInclusive must reach the kidsnote fetch");
        assertEquals(1, batch.status().lastSummary().collection().photosCollected());

        assertTrue(batch.triggerManualSourceRunAsync(source.sourceId(), null));
        assertEquals(java.util.Arrays.asList(since, null), fake.sinceValues, "null means incremental collection");
    }

    /** A missing or non-ACTIVE source collects nothing and sends no alert. */
    @Test
    void manualSourceRunOnMissingOrNonActiveSourceCollectsNothingAndSendsNoAlert() {
        User user = insertUser("u1");
        KidsnoteSource paused = insertSource(user.userId(), "childB", "sessB");
        sourceRepository.updateStatus(paused.sourceId(), SourceStatus.PAUSED);
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(paused.sourceId(), sftp.targetId(), true);

        var fake = new KidsnoteCollectionServiceTest.FakeKidsnoteApiClient();
        fake.imagesByChild.put("childB", List.of(image("r1", "img1", "A.jpg")));

        RecordingWebhookAlertService webhook = new RecordingWebhookAlertService();
        BackupBatchService batch = newBatchService(fake, new RecordingSleeper(), webhook, new SameThreadExecutor());

        assertTrue(batch.triggerManualSourceRunAsync(paused.sourceId(), null));
        BatchRunSummary summary = batch.status().lastSummary();
        assertTrue(summary.executed(), "the run itself still executes (delivery/cleanup)");
        assertEquals(0, summary.collection().sourcesVisited(), "PAUSED source is skipped");
        assertTrue(webhook.backupCalls.isEmpty(), "nothing collected -> no alert");

        assertTrue(batch.triggerManualSourceRunAsync(999_999L, null));
        assertEquals(0, batch.status().lastSummary().collection().sourcesVisited(), "missing source is skipped");
        assertTrue(webhook.backupCalls.isEmpty());
    }

    /** The per-source trigger shares the SAME running lock as every other batch trigger. */
    @Test
    void manualSourceRunIsRejectedWhileAnotherBatchIsRunning() throws Exception {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);

        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        fake.images = List.of(image("r1", "img1", "A.jpg"));
        fake.downloadStarted = new CountDownLatch(1);
        fake.releaseDownload = new CountDownLatch(1);

        BackupBatchService batch = newBatchService(fake, new RecordingSleeper());

        AtomicReference<BatchRunSummary> first = new AtomicReference<>();
        Thread worker = new Thread(() -> first.set(batch.runBatch()));
        worker.start();
        assertTrue(fake.downloadStarted.await(10, TimeUnit.SECONDS), "first batch must reach the download step");

        assertFalse(batch.triggerManualSourceRunAsync(source.sourceId(), null),
                "per-source trigger must be rejected while a batch runs (-> 409 upstream)");
        assertFalse(batch.triggerManualRunAsync(null),
                "admin trigger must be rejected as well: one shared lock");

        fake.releaseDownload.countDown();
        worker.join(10_000);
        assertTrue(first.get().executed());
        // After the first batch finished, the lock is free again.
        assertTrue(batch.triggerManualSourceRunAsync(source.sourceId(), null));
        // Wait for the background run to finish so it cannot race the @TempDir cleanup.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (batch.status().running() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(batch.status().running(), "the accepted per-source run must finish");
        assertTrue(batch.status().lastSummary().executed());
    }

    // ---------- weekday scheduled "no new media" heartbeat alerts ----------

    @Test
    void scheduledWeekdayRunWithZeroNewMediaSendsNoNewMediaAlertPerOwner() {
        // 2026-12-16T06:00:00Z == 2026-12-16 15:00 KST (Wednesday)
        clock.set(Instant.parse("2026-12-16T06:00:00Z"));

        User userA = insertUser("ua");
        User userB = insertUser("ub");
        KidsnoteSource a1 = insertLabeledSource(userA.userId(), "첫째 아이", "childA1", "sessA1");
        KidsnoteSource a2 = insertLabeledSource(userA.userId(), "둘째 아이", "childA2", "sessA2");
        KidsnoteSource b1 = insertLabeledSource(userB.userId(), "B 아이", "childB1", "sessB1");
        DeliveryTarget tA = insertTarget(userA.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"outA\"}");
        DeliveryTarget tB = insertTarget(userB.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"outB\"}");
        subscriptionRepository.upsert(a1.sourceId(), tA.targetId(), true);
        subscriptionRepository.upsert(a2.sourceId(), tA.targetId(), true);
        subscriptionRepository.upsert(b1.sourceId(), tB.targetId(), true);

        // userA has 0 new media across both sources; userB gets 1 new photo.
        var fake = new KidsnoteCollectionServiceTest.FakeKidsnoteApiClient();
        fake.imagesByChild.put("childB1", List.of(image("rB", "b1", "B1.jpg")));

        RecordingWebhookAlertService webhook = new RecordingWebhookAlertService();
        BackupBatchService batch = newBatchService(fake, new RecordingSleeper(), webhook);
        batch.scheduledBatchAfternoon();

        // userB receives BACKUP_COMPLETED only (no duplicate no-new-media alert).
        assertEquals(1, webhook.backupCalls.size());
        assertEquals(userB.userId(), webhook.backupCalls.get(0).ownerUserId());

        // userA receives one aggregated BACKUP_NO_NEW_MEDIA heartbeat with KST time 15:00.
        assertEquals(1, webhook.noNewMediaCalls.size());
        var call = webhook.noNewMediaCalls.get(0);
        assertEquals(userA.userId(), call.ownerUserId());
        assertEquals("첫째 아이, 둘째 아이", call.sourceSummary());
        assertEquals("15:00", call.checkedTimeKst());
    }

    @Test
    void noNewMediaAlertNotSentOnWeekendOrManualRunOrWhenSourceSkippedOrExpired() {
        User user = insertUser("u1");
        KidsnoteSource source = insertLabeledSource(user.userId(), "우리 아이", "child1", "sess1");
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(source.sourceId(), target.targetId(), true);

        var fake = new KidsnoteCollectionServiceTest.FakeKidsnoteApiClient();
        RecordingWebhookAlertService webhook = new RecordingWebhookAlertService();

        // 1) Manual runBatch() on weekday with 0 new media -> no heartbeat alert
        clock.set(Instant.parse("2026-12-16T06:00:00Z"));
        newBatchService(fake, new RecordingSleeper(), webhook).runBatch();
        assertTrue(webhook.noNewMediaCalls.isEmpty(), "manual runBatch must not send scheduled heartbeat");

        // 2) Scheduled run on Saturday (2026-12-19 15:00 KST) -> no heartbeat alert
        clock.set(Instant.parse("2026-12-19T06:00:00Z"));
        newBatchService(fake, new RecordingSleeper(), webhook).scheduledBatchAfternoon();
        assertTrue(webhook.noNewMediaCalls.isEmpty(), "weekend run must not send weekday heartbeat");

        // 3) Weekday scheduled run where source has no enabled target -> not checked -> no heartbeat
        clock.set(Instant.parse("2026-12-16T06:30:00Z"));
        subscriptionRepository.upsert(source.sourceId(), target.targetId(), false);
        newBatchService(fake, new RecordingSleeper(), webhook).scheduledBatchHalfPast();
        assertTrue(webhook.noNewMediaCalls.isEmpty(), "unchecked source (no enabled target) must not send heartbeat");
    }
}
