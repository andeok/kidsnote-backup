package com.kidsnote.backup.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.SourceStatus;
import com.kidsnote.backup.domain.User;

class KidsnoteSourceRepositoryTest extends RepositoryTestSupport {

    @Test
    void insertAndFinders() {
        User alice = insertUser("alice");
        User bob = insertUser("bob");
        KidsnoteSource s1 = insertSource(alice.userId());
        KidsnoteSource s2 = insertSource(alice.userId(), SourceStatus.PAUSED);
        KidsnoteSource s3 = insertSource(bob.userId());

        assertTrue(s1.sourceId() > 0);
        assertNotNull(s1.createdAt());

        KidsnoteSource found = kidsnoteSourceRepository.findById(s1.sourceId()).orElseThrow();
        assertEquals(alice.userId(), found.ownerUserId());
        assertEquals("v1:enc-child", found.encryptedChildId());
        assertEquals("v1:enc-session", found.encryptedSessionId());
        assertEquals(SourceStatus.ACTIVE, found.status());
        assertNull(found.lastCheckedAt());

        assertEquals(List.of(s1.sourceId(), s2.sourceId()),
                kidsnoteSourceRepository.findByOwnerUserId(alice.userId()).stream().map(KidsnoteSource::sourceId).toList());
        assertEquals(List.of(s2.sourceId()),
                kidsnoteSourceRepository.findByStatus(SourceStatus.PAUSED).stream().map(KidsnoteSource::sourceId).toList());
        assertEquals(List.of(s1.sourceId(), s3.sourceId()),
                kidsnoteSourceRepository.findByStatus(SourceStatus.ACTIVE).stream()
                        .map(KidsnoteSource::sourceId).toList());
        assertTrue(kidsnoteSourceRepository.findById(999_999L).isEmpty());
    }

    @Test
    void updateEncryptedSessionAndActivateTransitionsExpiredSourceToActive() {
        assertReactivationToActiveWorks(SourceStatus.EXPIRED);
    }

    @Test
    void updateEncryptedSessionAndActivateTransitionsPausedSourceToActive() {
        assertReactivationToActiveWorks(SourceStatus.PAUSED);
    }

    private void assertReactivationToActiveWorks(SourceStatus initialStatus) {
        User alice = insertUser("alice");
        KidsnoteSource source = insertSource(alice.userId(), initialStatus);
        Instant checkedAt = Instant.parse("2026-06-01T09:30:00.000Z");

        assertEquals(1, kidsnoteSourceRepository.updateEncryptedSessionAndActivate(
                source.sourceId(), "v1:new-child", "v1:new-session", checkedAt),
                initialStatus + " -> ACTIVE must affect exactly 1 row");

        KidsnoteSource reloaded = kidsnoteSourceRepository.findById(source.sourceId()).orElseThrow();
        assertEquals(SourceStatus.ACTIVE, reloaded.status());
        assertEquals("v1:new-child", reloaded.encryptedChildId());
        assertEquals("v1:new-session", reloaded.encryptedSessionId());
        assertEquals(checkedAt, reloaded.lastCheckedAt());

        assertEquals(0, kidsnoteSourceRepository.updateEncryptedSessionAndActivate(
                999_999L, "x", "y", checkedAt), "unknown source affects 0 rows");
    }

    @Test
    void statusTransitionsAndLastCheckedAtAndDelete() {
        User alice = insertUser("alice");
        KidsnoteSource source = insertSource(alice.userId());
        Instant checkedAt = Instant.parse("2026-06-01T15:00:00.000Z");

        // ACTIVE -> EXPIRED (session expired, SPEC.md 3.1)
        assertEquals(1, kidsnoteSourceRepository.updateStatus(source.sourceId(), SourceStatus.EXPIRED));
        assertEquals(SourceStatus.EXPIRED,
                kidsnoteSourceRepository.findById(source.sourceId()).orElseThrow().status());
        // EXPIRED -> PAUSED
        assertEquals(1, kidsnoteSourceRepository.updateStatus(source.sourceId(), SourceStatus.PAUSED));
        assertEquals(SourceStatus.PAUSED,
                kidsnoteSourceRepository.findById(source.sourceId()).orElseThrow().status());

        assertEquals(1, kidsnoteSourceRepository.updateLastCheckedAt(source.sourceId(), checkedAt));
        assertEquals(checkedAt,
                kidsnoteSourceRepository.findById(source.sourceId()).orElseThrow().lastCheckedAt());

        assertEquals(1, kidsnoteSourceRepository.deleteById(source.sourceId()));
        assertTrue(kidsnoteSourceRepository.findById(source.sourceId()).isEmpty());
        assertEquals(0, kidsnoteSourceRepository.deleteById(source.sourceId()), "second delete affects 0 rows");
    }

    @Test
    void updateStatusIfNotExpiredRefusesToLeaveExpiredAtomically() {
        // H-1: the conditional UPDATE must never transition a source OUT of EXPIRED,
        // which also closes the TOCTOU race against batch threads marking EXPIRED.
        User alice = insertUser("alice");
        KidsnoteSource source = insertSource(alice.userId(), SourceStatus.ACTIVE);

        assertEquals(1, kidsnoteSourceRepository.updateStatusIfNotExpired(source.sourceId(), SourceStatus.PAUSED));
        assertEquals(SourceStatus.PAUSED, kidsnoteSourceRepository.findById(source.sourceId()).orElseThrow().status());

        kidsnoteSourceRepository.updateStatus(source.sourceId(), SourceStatus.EXPIRED);
        assertEquals(0, kidsnoteSourceRepository.updateStatusIfNotExpired(source.sourceId(), SourceStatus.ACTIVE));
        assertEquals(0, kidsnoteSourceRepository.updateStatusIfNotExpired(source.sourceId(), SourceStatus.PAUSED));
        assertEquals(0, kidsnoteSourceRepository.updateStatusIfNotExpired(999_999L, SourceStatus.ACTIVE));
        assertEquals(SourceStatus.EXPIRED, kidsnoteSourceRepository.findById(source.sourceId()).orElseThrow().status());
    }
}
