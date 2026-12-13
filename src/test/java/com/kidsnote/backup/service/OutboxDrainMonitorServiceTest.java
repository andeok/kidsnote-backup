package com.kidsnote.backup.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.kidsnote.backup.domain.ChannelType;
import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.domain.TargetStatus;
import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.service.OutboxDrainMonitorService.OutboxTrackState;

import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link OutboxDrainMonitorService} against a real (temp-file)
 * SQLite DB and temp outbox dir — no network:
 * first-sight never alerts (empty at startup = no false positive, non-empty at
 * startup becomes the peak), drain alerts exactly once per non-empty episode
 * and re-arms on new files, {@code .tmp_} files are ignored, the poll is
 * skipped while a batch runs and when disabled, path traversal / symlinked
 * directories are blocked, undecryptable targets are isolated, and
 * deleted/deactivated targets are evicted from the tracking map.
 */
class OutboxDrainMonitorServiceTest extends ServiceTestSupport {

    /** Records {@code notifyOutboxDrained} calls without any network. */
    static final class RecordingWebhookAlertService extends WebhookAlertService {
        record OutboxCall(long ownerUserId, String targetLabel, int drainedCount) {
        }

        final List<OutboxCall> outboxCalls = new CopyOnWriteArrayList<>();

        RecordingWebhookAlertService() {
            super(null, null, null,
                    HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                    new ObjectMapper());
        }

        @Override
        public void notifyOutboxDrained(long ownerUserId, String targetLabel, int drainedCount) {
            outboxCalls.add(new OutboxCall(ownerUserId, targetLabel, drainedCount));
        }
    }

    private RecordingWebhookAlertService webhook;
    private OutboxDrainMonitorService monitor;

    @BeforeEach
    void setUpMonitor() {
        webhook = new RecordingWebhookAlertService();
        // null batchService -> the batch-running guard is skipped in most tests
        monitor = new OutboxDrainMonitorService(
                targetRepository, cryptoService, properties, null, webhook, new ObjectMapper());
    }

    private Path writeFiles(Path dir, String... names) throws IOException {
        Files.createDirectories(dir);
        for (String name : names) {
            Files.writeString(dir.resolve(name), "x");
        }
        return dir;
    }

    private void deleteAll(Path dir, String... names) throws IOException {
        for (String name : names) {
            Files.deleteIfExists(dir.resolve(name));
        }
    }

    @Test
    void firstObservationOfEmptyOrMissingFolderNeverAlerts() {
        User user = insertUser("o1");
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"box\"}");

        // the directory does not even exist -> treated as empty, never created
        monitor.pollOutboxTargets();
        assertTrue(webhook.outboxCalls.isEmpty());
        assertEquals(new OutboxTrackState(0, true), monitor.tracked.get(target.targetId()));
        assertFalse(Files.exists(outboxDir.resolve("box")), "read-only monitor must not create directories");

        // still empty on the next polls -> still silent
        monitor.pollOutboxTargets();
        monitor.pollOutboxTargets();
        assertTrue(webhook.outboxCalls.isEmpty());
    }

    @Test
    void nonEmptyAtStartupBecomesPeakAndDrainAlertsExactlyOnceThenRearms() throws IOException {
        User user = insertUser("o2");
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"box\"}");
        Path box = writeFiles(outboxDir.resolve("box"), "a.jpg", "b.jpg", "c.jpg");

        // first sight: peak recorded, NO alert (server restart must not fire on an empty folder;
        // here the 3 pre-existing files become the peak)
        monitor.pollOutboxTargets();
        assertTrue(webhook.outboxCalls.isEmpty());
        assertEquals(new OutboxTrackState(3, false), monitor.tracked.get(target.targetId()));

        // partial drain (3 -> 1): no alert, peak kept
        deleteAll(box, "a.jpg", "b.jpg");
        monitor.pollOutboxTargets();
        assertTrue(webhook.outboxCalls.isEmpty());
        assertEquals(new OutboxTrackState(3, false), monitor.tracked.get(target.targetId()));

        // full drain (1 -> 0): exactly one alert carrying the PEAK count
        deleteAll(box, "c.jpg");
        monitor.pollOutboxTargets();
        assertEquals(1, webhook.outboxCalls.size());
        var call = webhook.outboxCalls.get(0);
        assertEquals(user.userId(), call.ownerUserId());
        assertEquals(target.label(), call.targetLabel());
        assertEquals(3, call.drainedCount());
        assertEquals(new OutboxTrackState(0, true), monitor.tracked.get(target.targetId()));

        // repeated empty polls -> no duplicate alert
        monitor.pollOutboxTargets();
        monitor.pollOutboxTargets();
        assertEquals(1, webhook.outboxCalls.size());

        // new files arrive -> new episode, alert re-arms
        writeFiles(box, "d.jpg", "e.jpg");
        monitor.pollOutboxTargets();
        assertEquals(1, webhook.outboxCalls.size());
        assertEquals(new OutboxTrackState(2, false), monitor.tracked.get(target.targetId()));

        deleteAll(box, "d.jpg", "e.jpg");
        monitor.pollOutboxTargets();
        assertEquals(2, webhook.outboxCalls.size());
        assertEquals(2, webhook.outboxCalls.get(1).drainedCount());
    }

    @Test
    void tmpFilesAreIgnoredWhenCounting() throws IOException {
        User user = insertUser("o3");
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"box\"}");
        Path box = writeFiles(outboxDir.resolve("box"), "a.jpg", ".tmp_a.jpg", ".tmp_b.jpg");

        monitor.pollOutboxTargets();
        assertEquals(new OutboxTrackState(1, false), monitor.tracked.get(target.targetId()),
                "only the regular file counts; .tmp_ partial uploads are ignored");

        deleteAll(box, "a.jpg"); // .tmp_ files remain but count as 0
        monitor.pollOutboxTargets();
        assertEquals(1, webhook.outboxCalls.size());
        assertEquals(1, webhook.outboxCalls.get(0).drainedCount());
    }

    @Test
    void blankDirConfigMonitorsTheOutboxBaseDirItself() throws IOException {
        User user = insertUser("o4");
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{}");

        writeFiles(outboxDir, "root.jpg");
        monitor.pollOutboxTargets();
        assertEquals(new OutboxTrackState(1, false), monitor.tracked.get(target.targetId()));
    }

    @Test
    void pollIsSkippedWhileABatchIsRunning() throws IOException {
        User user = insertUser("o5");
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"box\"}");
        Path box = writeFiles(outboxDir.resolve("box"), "a.jpg");

        BackupBatchService runningBatch = new BackupBatchService(null, null, null, clock) {
            @Override
            public BatchStatus status() {
                return new BatchStatus(true, null);
            }
        };
        OutboxDrainMonitorService m = new OutboxDrainMonitorService(
                targetRepository, cryptoService, properties, runningBatch, webhook, new ObjectMapper());

        m.pollOutboxTargets();
        assertTrue(m.tracked.isEmpty(), "no state may be recorded while a batch runs (false-positive guard)");

        deleteAll(box, "a.jpg");
        m.pollOutboxTargets();
        assertTrue(webhook.outboxCalls.isEmpty(), "no drain alert may fire while a batch runs");
    }

    @Test
    void scheduledPollRespectsTheDisabledFlag() throws IOException {
        properties.setOutboxMonitorEnabled(false);
        User user = insertUser("o6");
        insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"box\"}");
        writeFiles(outboxDir.resolve("box"), "a.jpg");

        monitor.scheduledPoll();
        assertTrue(monitor.tracked.isEmpty());
        assertTrue(webhook.outboxCalls.isEmpty());
    }

    @Test
    void pathTraversalConfigIsBlocked() throws IOException {
        User user = insertUser("o7");
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"outboxDir\":\"../outside\"}");
        Path outside = writeFiles(tempDir.resolve("outside"), "a.jpg", "b.jpg");

        monitor.pollOutboxTargets();
        assertFalse(monitor.tracked.containsKey(target.targetId()), "escaping dir must be skipped entirely");

        deleteAll(outside, "a.jpg", "b.jpg");
        monitor.pollOutboxTargets();
        assertTrue(webhook.outboxCalls.isEmpty());
    }

    @Test
    void symlinkedOutboxDirectoryIsBlocked() throws IOException {
        User user = insertUser("o8");
        DeliveryTarget target = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"link\"}");
        Path outside = writeFiles(tempDir.resolve("outside"), "a.jpg");
        Files.createSymbolicLink(outboxDir.resolve("link"), outside);

        monitor.pollOutboxTargets();
        assertFalse(monitor.tracked.containsKey(target.targetId()), "symlinked dir must be rejected");

        deleteAll(outside, "a.jpg");
        monitor.pollOutboxTargets();
        assertTrue(webhook.outboxCalls.isEmpty());
    }

    @Test
    void undecryptableTargetIsIsolatedAndOtherTargetsStillMonitored() throws IOException {
        User user = insertUser("o9");
        DeliveryTarget broken = targetRepository.insert(new DeliveryTarget(
                0, user.userId(), "broken-target", ChannelType.SFTP_OUTBOX, "not-valid-ciphertext",
                TargetStatus.ACTIVE, null));
        DeliveryTarget good = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"box\"}");
        Path box = writeFiles(outboxDir.resolve("box"), "a.jpg", "b.jpg");

        assertDoesNotThrow(() -> monitor.pollOutboxTargets(), "one broken target must not fail the poll");
        assertFalse(monitor.tracked.containsKey(broken.targetId()));
        assertEquals(new OutboxTrackState(2, false), monitor.tracked.get(good.targetId()));

        deleteAll(box, "a.jpg", "b.jpg");
        monitor.pollOutboxTargets();
        assertEquals(1, webhook.outboxCalls.size());
        assertEquals(2, webhook.outboxCalls.get(0).drainedCount());
        assertEquals(user.userId(), webhook.outboxCalls.get(0).ownerUserId());
    }

    @Test
    void deletedOrDeactivatedTargetsAreEvictedFromTracked() throws IOException {
        User user = insertUser("o10");
        DeliveryTarget t1 = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"b1\"}");
        DeliveryTarget t2 = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"b2\"}");
        writeFiles(outboxDir.resolve("b1"), "a.jpg");
        writeFiles(outboxDir.resolve("b2"), "b.jpg");

        monitor.pollOutboxTargets();
        assertEquals(2, monitor.tracked.size());

        targetRepository.deleteById(t1.targetId());
        targetRepository.updateStatus(t2.targetId(), TargetStatus.PAUSED);
        monitor.pollOutboxTargets();

        assertTrue(monitor.tracked.isEmpty(), "deleted/PAUSED targets must be evicted (no memory leak)");
    }

    @Test
    void nonOutboxOrInactiveTargetsAreNotPolled() throws IOException {
        User user = insertUser("o11");
        insertTarget(user.userId(), ChannelType.NAVER_MYBOX, "{\"pat\":\"p\"}"); // wrong channel
        DeliveryTarget paused = insertTarget(user.userId(), ChannelType.SFTP_OUTBOX, "{\"subDir\":\"box\"}");
        targetRepository.updateStatus(paused.targetId(), TargetStatus.PAUSED); // wrong status
        writeFiles(outboxDir.resolve("box"), "a.jpg");

        monitor.pollOutboxTargets();
        assertTrue(monitor.tracked.isEmpty());
        assertTrue(webhook.outboxCalls.isEmpty());
    }
}
