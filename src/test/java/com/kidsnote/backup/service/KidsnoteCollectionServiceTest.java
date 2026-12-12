package com.kidsnote.backup.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.client.KidsnoteApiClient;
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
import com.kidsnote.backup.util.ExifNormalizer;

/**
 * Tests for {@link KidsnoteCollectionService}, incl. AGENTS.md 4장 시나리오 #1:
 * a session-expired source flips to EXPIRED while the failure stays isolated
 * and the next source is still collected (photos + per-target PENDING jobs);
 * pacing jitter ranges; and duplicate (source_id, image_id) skipping.
 * All external calls go through a fake client — zero network.
 */
class KidsnoteCollectionServiceTest extends ServiceTestSupport {

    /** Fake kidsnote client: scripted per child id, no network. */
    static final class FakeKidsnoteApiClient implements KidsnoteApiClient {
        final Map<String, List<KidsnoteReportImage>> imagesByChild = new HashMap<>();
        final Set<String> expiredChildren = new HashSet<>();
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

    private KidsnoteCollectionService newService(FakeKidsnoteApiClient fake, RecordingSleeper sleeper) {
        return new KidsnoteCollectionService(
                sourceRepository, targetRepository, photoRepository, jobRepository,
                fake, cryptoService, new ExifNormalizer(), properties, sleeper,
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
}
