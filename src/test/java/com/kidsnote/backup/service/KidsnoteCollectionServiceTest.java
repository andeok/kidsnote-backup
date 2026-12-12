package com.kidsnote.backup.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.client.KidsnoteApiClient;
import com.kidsnote.backup.client.KidsnoteApiException;
import com.kidsnote.backup.client.KidsnoteReportImage;
import com.kidsnote.backup.client.KidsnoteSession;
import com.kidsnote.backup.client.SessionExpiredException;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryJobStatus;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.SourceStatus;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.repository.CollectedPhotoRepository;
import com.kidsnote.backup.util.BatchInterruptedException;
import com.kidsnote.backup.util.ExifNormalizer;

/**
 * Tests for {@link KidsnoteCollectionService}, incl. AGENTS.md 4장 시나리오 #1:
 * a session-expired source flips to EXPIRED while the failure stays isolated
 * and the next source is still collected (photos + per-target PENDING jobs);
 * pacing jitter ranges; duplicate (source_id, image_id) skipping; per-source
 * staging isolation (H-3 / P0-5); DB failure orphan cleanup; interrupt abort
 * (H-5); zero-target skip (M-11). All external calls go through a fake client.
 */
class KidsnoteCollectionServiceTest extends ServiceTestSupport {

    /** Fake kidsnote client: scripted per child id, no network. */
    static final class FakeKidsnoteApiClient implements KidsnoteApiClient {
        final Map<String, List<KidsnoteReportImage>> imagesByChild = new HashMap<>();
        final Set<String> expiredChildren = new HashSet<>();
        final Set<String> apiFailingChildren = new HashSet<>();
        final List<String> downloads = new CopyOnWriteArrayList<>();

        @Override
        public KidsnoteSession login(String username, String password) {
            throw new UnsupportedOperationException("not used in these tests");
        }

        @Override
        public List<KidsnoteReportImage> fetchReportImages(String sessionId, String childId) {
            if (expiredChildren.contains(childId)) {
                throw new SessionExpiredException();
            }
            if (apiFailingChildren.contains(childId)) {
                // static, safe message like the real client produces
                throw new KidsnoteApiException("Kidsnote reports feed returned HTTP 500");
            }
            return imagesByChild.getOrDefault(childId, List.of());
        }

        @Override
        public void downloadImage(URI imageUrl, Path destination) {
            downloads.add(imageUrl.toString());
            try {
                Files.createDirectories(destination.getParent());
                Files.write(destination, ("img:" + imageUrl).getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private KidsnoteCollectionService newService(FakeKidsnoteApiClient fake, Sleeper sleeper) {
        return new KidsnoteCollectionService(
                sourceRepository, targetRepository, photoRepository, jobRepository,
                fake, cryptoService, new ExifNormalizer(properties), properties, sleeper,
                transactionManager(), clock);
    }

    private KidsnoteCollectionService newService(FakeKidsnoteApiClient fake, Sleeper sleeper,
            CollectedPhotoRepository photoRepoOverride) {
        return new KidsnoteCollectionService(
                sourceRepository, targetRepository, photoRepoOverride, jobRepository,
                fake, cryptoService, new ExifNormalizer(properties), properties, sleeper,
                transactionManager(), clock);
    }

    @Test
    void sessionExpiredSourceIsMarkedExpiredAndIsolatedWhileOtherSourceIsCollected() {
        User user = insertUser("u1");
        KidsnoteSource sourceA = insertSource(user.userId(), "childA", "sessA");
        KidsnoteSource sourceB = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        DeliveryTarget mybox = insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\",\"rootFolderId\":\"r\"}");
        subscriptionRepository.upsert(sourceA.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(sourceA.sourceId(), mybox.targetId(), true);
        subscriptionRepository.upsert(sourceB.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(sourceB.sourceId(), mybox.targetId(), true);

        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        fake.expiredChildren.add("childA");
        fake.imagesByChild.put("childB", List.of(
                new KidsnoteReportImage("r1", "img1", URI.create("https://cdn.example.com/1.jpg"),
                        Instant.parse("2026-05-20T06:30:00Z"), "A.jpg"),
                new KidsnoteReportImage("r1", "img2", URI.create("https://cdn.example.com/2.jpg"),
                        Instant.parse("2026-05-20T06:31:00Z"), "B.jpg")));

        RecordingSleeper sleeper = new RecordingSleeper();
        CollectionSummary summary = newService(fake, sleeper).collectActiveSources();

        assertEquals(2, summary.sourcesVisited());
        assertEquals(1, summary.sourcesExpired());
        assertEquals(2, summary.photosCollected());

        // AGENTS.md 4장 시나리오 #1: source A -> EXPIRED, exception isolated
        assertEquals(SourceStatus.EXPIRED,
                sourceRepository.findById(sourceA.sourceId()).orElseThrow().status());
        assertEquals(SourceStatus.ACTIVE,
                sourceRepository.findById(sourceB.sourceId()).orElseThrow().status());
        assertTrue(photoRepository.findBySourceIdAndImageId(sourceA.sourceId(), "img1").isEmpty());

        // source B collected both photos, each with one PENDING job per subscribed target
        List<CollectedPhoto> photosB = List.of(
                photoRepository.findBySourceIdAndImageId(sourceB.sourceId(), "img1").orElseThrow(),
                photoRepository.findBySourceIdAndImageId(sourceB.sourceId(), "img2").orElseThrow());
        for (CollectedPhoto photo : photosB) {
            var jobs = jobRepository.findByPhotoId(photo.photoId());
            assertEquals(2, jobs.size(), "one PENDING job per enabled subscribed target");
            assertTrue(jobs.stream().allMatch(j -> j.status() == DeliveryJobStatus.PENDING));
            assertTrue(jobs.stream().anyMatch(j -> j.targetId() == sftp.targetId()));
            assertTrue(jobs.stream().anyMatch(j -> j.targetId() == mybox.targetId()));
            assertTrue(Files.isRegularFile(Path.of(photo.stagingPath())), "staging file must exist");
            // H-3: staging path is isolated per source
            assertTrue(photo.stagingPath().contains("src-" + sourceB.sourceId() + java.io.File.separator),
                    "staging path must live under staging/src-{sourceId}/ but was " + photo.stagingPath());
        }

        // pacing: one source delay in [15000,45000] (between A and B), then one
        // image jitter in [500,1500] before each of the two downloads
        assertEquals(3, sleeper.sleeps.size());
        assertTrue(sleeper.sleeps.get(0) >= 15_000 && sleeper.sleeps.get(0) <= 45_000,
                "source delay must be within [15000,45000]ms but was " + sleeper.sleeps.get(0));
        for (int i = 1; i <= 2; i++) {
            long jitter = sleeper.sleeps.get(i);
            assertTrue(jitter >= 500 && jitter <= 1_500,
                    "image jitter must be within [500,1500]ms but was " + jitter);
        }
        assertEquals(2, fake.downloads.size());
    }

    @Test
    void p0_5_sameImageIdFromTwoSourcesUsesSeparatedStagingPaths() throws IOException {
        User user = insertUser("u1");
        KidsnoteSource sourceA = insertSource(user.userId(), "childA", "sessA");
        KidsnoteSource sourceB = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(sourceA.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(sourceB.sourceId(), sftp.targetId(), true);

        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        KidsnoteReportImage shared = new KidsnoteReportImage("r", "imgSHARED",
                URI.create("https://cdn.example.com/shared.jpg"),
                Instant.parse("2026-05-20T06:30:00Z"), "shared.jpg");
        fake.imagesByChild.put("childA", List.of(shared));
        fake.imagesByChild.put("childB", List.of(shared));

        CollectionSummary summary = newService(fake, new RecordingSleeper()).collectActiveSources();
        assertEquals(2, summary.photosCollected(), "both sources collect the same image_id independently");

        CollectedPhoto photoA = photoRepository.findBySourceIdAndImageId(sourceA.sourceId(), "imgSHARED").orElseThrow();
        CollectedPhoto photoB = photoRepository.findBySourceIdAndImageId(sourceB.sourceId(), "imgSHARED").orElseThrow();
        assertNotEquals(photoA.stagingPath(), photoB.stagingPath(), "staging paths must differ per source");
        assertTrue(photoA.stagingPath().contains("src-" + sourceA.sourceId() + java.io.File.separator));
        assertTrue(photoB.stagingPath().contains("src-" + sourceB.sourceId() + java.io.File.separator));
        assertTrue(Files.isRegularFile(Path.of(photoA.stagingPath())));
        assertTrue(Files.isRegularFile(Path.of(photoB.stagingPath())));

        // removing source A's staging file (e.g. its cleanup) must not touch B's
        Files.delete(Path.of(photoA.stagingPath()));
        assertTrue(Files.isRegularFile(Path.of(photoB.stagingPath())), "source B staging file must be preserved");
    }

    @Test
    void alreadyCollectedImageIdsAreSkippedWithoutNewDownloads() {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);

        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        fake.imagesByChild.put("childB", List.of(
                new KidsnoteReportImage("r1", "img1", URI.create("https://cdn.example.com/1.jpg"),
                        Instant.parse("2026-05-20T06:30:00Z"), "A.jpg")));
        RecordingSleeper sleeper = new RecordingSleeper();
        KidsnoteCollectionService service = newService(fake, sleeper);

        assertEquals(1, service.collectActiveSources().photosCollected());
        assertEquals(1, fake.downloads.size());

        // second run: same image id is already in the DB -> skipped, no new download
        CollectionSummary second = service.collectActiveSources();
        assertEquals(1, second.sourcesVisited());
        assertEquals(0, second.photosCollected(), "duplicate (source_id, image_id) must be skipped");
        assertEquals(1, fake.downloads.size(), "no new download for an already collected image");
        assertEquals(1, jobRepository.findByPhotoId(
                photoRepository.findBySourceIdAndImageId(source.sourceId(), "img1").orElseThrow().photoId()).size());
    }

    @Test
    void undecryptableSourceCredentialsAreTreatedAsExpiredAndIsolated() {
        User user = insertUser("u1");
        KidsnoteSource broken = insertSourceWithRawEncrypted(user.userId(), "not-a-valid-token", "also-not-valid");
        KidsnoteSource good = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        // both sources need an enabled target, otherwise the zero-target skip (M-11) fires first
        subscriptionRepository.upsert(broken.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(good.sourceId(), sftp.targetId(), true);

        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        fake.imagesByChild.put("childB", List.of(
                new KidsnoteReportImage("r1", "img9", URI.create("https://cdn.example.com/9.jpg"),
                        Instant.parse("2026-05-20T06:30:00Z"), "C.jpg")));

        CollectionSummary summary = newService(fake, new RecordingSleeper()).collectActiveSources();

        assertEquals(1, summary.sourcesExpired());
        assertEquals(1, summary.photosCollected());
        assertEquals(SourceStatus.EXPIRED,
                sourceRepository.findById(broken.sourceId()).orElseThrow().status());
        assertEquals(SourceStatus.ACTIVE,
                sourceRepository.findById(good.sourceId()).orElseThrow().status());
    }

    @Test
    void m11_sourceWithoutEnabledTargetsIsSkippedWithoutStagingFiles() {
        User user = insertUser("u1");
        KidsnoteSource lonely = insertSource(user.userId(), "childA", "sessA");
        // no subscriptions at all
        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        fake.imagesByChild.put("childA", List.of(
                new KidsnoteReportImage("r1", "img1", URI.create("https://cdn.example.com/1.jpg"),
                        Instant.parse("2026-05-20T06:30:00Z"), "A.jpg")));

        CollectionSummary summary = newService(fake, new RecordingSleeper()).collectActiveSources();
        assertEquals(1, summary.sourcesVisited());
        assertEquals(0, summary.photosCollected(), "no enabled targets -> no collection, no orphan staging files");
        assertEquals(0, fake.downloads.size(), "must not even download");
        assertTrue(photoRepository.findBySourceIdAndImageId(lonely.sourceId(), "img1").isEmpty());
        try (var stream = Files.list(stagingDir)) {
            assertEquals(0, stream.count(), "staging dir must stay empty");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void dbFailureAfterDownloadDeletesOrphanStagingFile() {
        User user = insertUser("u1");
        KidsnoteSource source = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(source.sourceId(), sftp.targetId(), true);

        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        fake.imagesByChild.put("childB", List.of(
                new KidsnoteReportImage("r1", "img1", URI.create("https://cdn.example.com/1.jpg"),
                        Instant.parse("2026-05-20T06:30:00Z"), "A.jpg")));

        // repository that fails on insert -> transaction rolls back -> orphan file removed
        CollectedPhotoRepository failingRepo = new CollectedPhotoRepository(jdbcTemplate) {
            @Override
            public Optional<CollectedPhoto> insertOrIgnore(CollectedPhoto photo) {
                throw new IllegalStateException("simulated DB failure");
            }
        };

        CollectionSummary summary = newService(fake, new RecordingSleeper(), failingRepo).collectActiveSources();
        assertEquals(0, summary.photosCollected());
        assertEquals(1, fake.downloads.size(), "download happened before the DB failure");
        assertTrue(photoRepository.findBySourceIdAndImageId(source.sourceId(), "img1").isEmpty());
        try (var stream = Files.walk(stagingDir)) {
            assertEquals(0, stream.filter(Files::isRegularFile).count(),
                    "the orphaned staging file must be deleted after the DB failure");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void kidsnoteApiExceptionOfOneSourceIsCountedAsFailedAndOtherSourcesStayIsolated() {
        User user = insertUser("u1");
        KidsnoteSource broken = insertSource(user.userId(), "childA", "sessA");
        KidsnoteSource good = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(broken.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(good.sourceId(), sftp.targetId(), true);

        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        fake.apiFailingChildren.add("childA");
        fake.imagesByChild.put("childB", List.of(
                new KidsnoteReportImage("r1", "img1", URI.create("https://cdn.example.com/1.jpg"),
                        Instant.parse("2026-05-20T06:30:00Z"), "A.jpg")));

        CollectionSummary summary = newService(fake, new RecordingSleeper()).collectActiveSources();

        assertEquals(2, summary.sourcesVisited());
        assertEquals(1, summary.sourcesFailed(), "the KidsnoteApiException source must be counted as failed");
        assertEquals(0, summary.sourcesExpired(), "an API error is not a session expiry");
        assertEquals(1, summary.photosCollected(), "the other source must still be collected");
        assertEquals(SourceStatus.ACTIVE,
                sourceRepository.findById(broken.sourceId()).orElseThrow().status(),
                "a KidsnoteApiException must not flip the source to EXPIRED");
        assertEquals(SourceStatus.ACTIVE,
                sourceRepository.findById(good.sourceId()).orElseThrow().status());
        assertTrue(photoRepository.findBySourceIdAndImageId(good.sourceId(), "img1").isPresent());
    }

    @Test
    void h5_interruptedBatchAbortsImmediatelyAndIsNotSwallowed() {
        User user = insertUser("u1");
        KidsnoteSource sourceA = insertSource(user.userId(), "childA", "sessA");
        KidsnoteSource sourceB = insertSource(user.userId(), "childB", "sessB");
        DeliveryTarget sftp = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"out\"}");
        subscriptionRepository.upsert(sourceA.sourceId(), sftp.targetId(), true);
        subscriptionRepository.upsert(sourceB.sourceId(), sftp.targetId(), true);

        FakeKidsnoteApiClient fake = new FakeKidsnoteApiClient();
        fake.imagesByChild.put("childA", List.of(
                new KidsnoteReportImage("r1", "imgA", URI.create("https://cdn.example.com/a.jpg"),
                        Instant.parse("2026-05-20T06:30:00Z"), "A.jpg")));

        // the sleeper interrupts on the SECOND sleep (the source-delay between
        // A and B); the first sleep is A's image jitter and passes normally
        java.util.concurrent.atomic.AtomicInteger sleepCalls = new java.util.concurrent.atomic.AtomicInteger();
        Sleeper interrupting = millis -> {
            if (sleepCalls.incrementAndGet() >= 2) {
                Thread.currentThread().interrupt();
                throw new InterruptedException("simulated interrupt");
            }
        };

        BatchInterruptedException e = assertThrows(BatchInterruptedException.class,
                () -> newService(fake, interrupting).collectActiveSources());
        assertEquals("Batch was interrupted", e.getMessage());
        assertTrue(Thread.interrupted(), "the interrupt flag must stay set"); // clears the flag again
        // source A was processed, source B never started
        assertTrue(photoRepository.findBySourceIdAndImageId(sourceA.sourceId(), "imgA").isPresent());
        assertTrue(photoRepository.findBySourceIdAndImageId(sourceB.sourceId(), "imgA").isEmpty());
    }
}
