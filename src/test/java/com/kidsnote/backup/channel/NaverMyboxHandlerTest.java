package com.kidsnote.backup.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.kidsnote.backup.client.NaverMyboxApiClient;
import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.CollectedPhoto;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.service.ServiceTestSupport;

import tools.jackson.databind.ObjectMapper;

/**
 * P0-3: unit tests for {@link NaverMyboxHandler} with a recording fake
 * {@link NaverMyboxApiClient}: missing/invalid config -> AUTH_FAILED without
 * PAT leakage, KST month boundary, takenAt/createdAt/clock fallback chain, and
 * file-name fallback to the staging file.
 */
class NaverMyboxHandlerTest {

    @TempDir
    Path tempDir;

    private RecordingMyboxClient myboxClient;
    private NaverMyboxHandler handler;
    private ServiceTestSupport.MutableClock clock;
    private DeliveryTarget target;

    /** Records the arguments of every call; no network. */
    static final class RecordingMyboxClient implements NaverMyboxApiClient {
        long lastTargetId = -1;
        String lastPat;
        String lastRootFolderId;
        String lastYearMonth;
        String lastUploadFolderId;
        String lastUploadFileName;
        Path lastUploadFile;

        @Override
        public String ensureMonthlyFolder(long targetId, String pat, String rootFolderId, String yearMonth) {
            this.lastTargetId = targetId;
            this.lastPat = pat;
            this.lastRootFolderId = rootFolderId;
            this.lastYearMonth = yearMonth;
            return "folder-of-" + yearMonth;
        }

        @Override
        public void uploadFile(String pat, String folderId, Path file, String fileName) {
            this.lastPat = pat;
            this.lastUploadFolderId = folderId;
            this.lastUploadFile = file;
            this.lastUploadFileName = fileName;
        }

        @Override
        public void clearCache() {
        }
    }

    @BeforeEach
    void setUp() {
        myboxClient = new RecordingMyboxClient();
        clock = new ServiceTestSupport.MutableClock(Instant.parse("2026-05-20T07:00:00Z"));
        handler = new NaverMyboxHandler(myboxClient, new ObjectMapper(), clock);
        target = new DeliveryTarget(42, 1, "mybox", ChannelType.NAVER_MYBOX, "v1:enc", TargetStatus.ACTIVE, null);
    }

    private CollectedPhoto photo(Instant takenAt, Instant createdAt, String fileName) {
        return new CollectedPhoto(1, 1, "r1", "img1", takenAt, fileName,
                tempDir.resolve("staging").resolve("img1-staged.jpg").toString(), createdAt);
    }

    @Test
    void missingPatOrRootFolderIdRaisesAuthFailedWithoutLeakingValues() throws Exception {
        Path staging = tempDir.resolve("staging");
        Files.createDirectories(staging);
        Path stagingFile = staging.resolve("img1-staged.jpg");
        Files.write(stagingFile, new byte[] {1});

        DeliveryException noPat = assertThrows(DeliveryException.class, () -> handler.deliver(target,
                "{\"rootFolderId\":\"root-1\"}", photo(Instant.now(), null, "a.jpg"), stagingFile));
        assertEquals(ErrorCategory.AUTH_FAILED, noPat.category());
        assertFalse(noPat.getMessage().contains("root-1"));

        DeliveryException noRoot = assertThrows(DeliveryException.class, () -> handler.deliver(target,
                "{\"pat\":\"PAT-SECRET-999\"}", photo(Instant.now(), null, "a.jpg"), stagingFile));
        assertEquals(ErrorCategory.AUTH_FAILED, noRoot.category());
        assertFalse(noRoot.getMessage().contains("PAT-SECRET-999"), "PAT must never leak into the exception");

        DeliveryException garbage = assertThrows(DeliveryException.class, () -> handler.deliver(target,
                "{not json", photo(Instant.now(), null, "a.jpg"), stagingFile));
        assertEquals(ErrorCategory.AUTH_FAILED, garbage.category());
    }

    @Test
    void kstMonthBoundaryRollsOverToNextMonth() throws Exception {
        Path staging = tempDir.resolve("staging");
        Files.createDirectories(staging);
        Path stagingFile = staging.resolve("img1-staged.jpg");
        Files.write(stagingFile, new byte[] {1});

        // 2026-04-30T15:30:00Z == 2026-05-01 00:30:00 KST -> "2026-05"
        handler.deliver(target, "{\"pat\":\"p\",\"rootFolderId\":\"root\"}",
                photo(Instant.parse("2026-04-30T15:30:00Z"), null, "a.jpg"), stagingFile);
        assertEquals("2026-05", myboxClient.lastYearMonth);
        assertEquals(42, myboxClient.lastTargetId, "targetId must scope the monthly folder cache (C-2)");
        assertEquals("folder-of-2026-05", myboxClient.lastUploadFolderId);
    }

    @Test
    void takenAtNullFallsBackToCreatedAtThenClock() throws Exception {
        Path staging = tempDir.resolve("staging");
        Files.createDirectories(staging);
        Path stagingFile = staging.resolve("img1-staged.jpg");
        Files.write(stagingFile, new byte[] {1});
        String config = "{\"pat\":\"p\",\"rootFolderId\":\"root\"}";

        // takenAt null -> createdAt 2026-01-31T16:00:00Z == 2026-02-01 01:00 KST -> "2026-02"
        handler.deliver(target, config,
                photo(null, Instant.parse("2026-01-31T16:00:00Z"), "a.jpg"), stagingFile);
        assertEquals("2026-02", myboxClient.lastYearMonth);

        // both null -> clock fallback (2026-05-20T07:00:00Z == 16:00 KST -> "2026-05")
        handler.deliver(target, config, photo(null, null, "a.jpg"), stagingFile);
        assertEquals("2026-05", myboxClient.lastYearMonth);
    }

    @Test
    void fileNameFallsBackToStagingFileName() throws Exception {
        Path staging = tempDir.resolve("staging");
        Files.createDirectories(staging);
        Path stagingFile = staging.resolve("img9-staged.jpg");
        Files.write(stagingFile, new byte[] {1});

        handler.deliver(target, "{\"pat\":\"p\",\"rootFolderId\":\"root\"}",
                photo(Instant.parse("2026-05-20T06:30:00Z"), null, null), stagingFile);
        assertEquals("img9-staged.jpg", myboxClient.lastUploadFileName);
        assertEquals(stagingFile, myboxClient.lastUploadFile);
    }
}
