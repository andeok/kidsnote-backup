package com.kidsnote.backup.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.domain.InviteCode;
import com.kidsnote.backup.domain.User;

class InviteCodeRepositoryTest extends RepositoryTestSupport {

    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00.000Z");

    @Test
    void insertAndFindByCodeRoundTrip() {
        User admin = insertUser("admin", com.kidsnote.backup.domain.UserRole.ADMIN);
        Instant expires = Instant.parse("2026-12-31T23:59:59.999Z");

        InviteCode saved = inviteCodeRepository.insert(
                new InviteCode("CODE-A", admin.userId(), null, expires, null));
        assertNotNullTimestamp(saved);

        InviteCode found = inviteCodeRepository.findByCode("CODE-A").orElseThrow();
        assertEquals("CODE-A", found.code());
        assertEquals(admin.userId(), found.createdBy());
        assertNull(found.usedBy());
        assertEquals(expires, found.expiresAt());
        assertEquals(saved.createdAt(), found.createdAt());

        assertTrue(inviteCodeRepository.findByCode("MISSING").isEmpty());
    }

    private static void assertNotNullTimestamp(InviteCode code) {
        org.junit.jupiter.api.Assertions.assertNotNull(code.createdAt(), "created_at DB default must be read back");
    }

    @Test
    void markUsedIfAvailableConsumesCodeAtomically() {
        User admin = insertUser("admin");
        User bob = insertUser("bob");
        inviteCodeRepository.insert(
                new InviteCode("CODE-OK", admin.userId(), null, Instant.parse("2026-12-31T00:00:00.000Z"), null));

        assertTrue(inviteCodeRepository.markUsedIfAvailable("CODE-OK", bob.userId(), NOW),
                "available, unexpired code must be consumable");
        InviteCode used = inviteCodeRepository.findByCode("CODE-OK").orElseThrow();
        assertEquals(bob.userId(), used.usedBy());

        // duplicate consumption must be rejected by the same conditional UPDATE
        assertFalse(inviteCodeRepository.markUsedIfAvailable("CODE-OK", admin.userId(), NOW),
                "already-used code must be rejected (used_by IS NULL fails)");
        assertEquals(bob.userId(), inviteCodeRepository.findByCode("CODE-OK").orElseThrow().usedBy());
    }

    @Test
    void markUsedIfAvailableRejectsExpiredCode() {
        User admin = insertUser("admin");
        User bob = insertUser("bob");
        inviteCodeRepository.insert(
                new InviteCode("CODE-OLD", admin.userId(), null, Instant.parse("2026-01-01T00:00:00.000Z"), null));

        assertFalse(inviteCodeRepository.markUsedIfAvailable("CODE-OLD", bob.userId(), NOW),
                "expired code must be rejected");
        assertNull(inviteCodeRepository.findByCode("CODE-OLD").orElseThrow().usedBy());

        // boundary: expires_at == now is already expired (strict >)
        inviteCodeRepository.insert(
                new InviteCode("CODE-EDGE", admin.userId(), null, NOW, null));
        assertFalse(inviteCodeRepository.markUsedIfAvailable("CODE-EDGE", bob.userId(), NOW));
    }

    @Test
    void markUsedIfAvailableAcceptsNeverExpiringCode() {
        // expires_at IS NULL means "never expires" (nullable column in schema.sql)
        User admin = insertUser("admin");
        User bob = insertUser("bob");
        inviteCodeRepository.insert(new InviteCode("CODE-FOREVER", admin.userId(), null, null, null));

        assertTrue(inviteCodeRepository.markUsedIfAvailable("CODE-FOREVER", bob.userId(), NOW));
        assertEquals(bob.userId(), inviteCodeRepository.findByCode("CODE-FOREVER").orElseThrow().usedBy());
    }

    /** P0-3: 8 threads racing on one code — the single conditional UPDATE must let exactly one win. */
    @Test
    void concurrentMarkUsedIfAvailableLetsExactlyOneCallerWin() throws Exception {
        User admin = insertUser("admin");
        List<User> racers = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            racers.add(insertUser("racer-" + i));
        }
        inviteCodeRepository.insert(new InviteCode("CODE-RACE", admin.userId(), null, null, null));

        int threads = racers.size();
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        // try-with-resources: the pool is shut down even when an assertion fails
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (User racer : racers) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return inviteCodeRepository.markUsedIfAvailable("CODE-RACE", racer.userId(), NOW);
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS), "all racer threads ready");
            go.countDown();

            int wins = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(10, TimeUnit.SECONDS)) {
                    wins++;
                }
            }
            assertEquals(1, wins, "exactly one thread must win the atomic conditional UPDATE");
        }

        InviteCode used = inviteCodeRepository.findByCode("CODE-RACE").orElseThrow();
        assertNotNull(used.usedBy());
        assertTrue(racers.stream().anyMatch(r -> r.userId() == used.usedBy()),
                "the winner's user id must be recorded");
    }

    @Test
    void findAllOrderByCreatedAtDesc() {
        User admin = insertUser("admin");
        // explicit created_at values make the ordering deterministic
        jdbcTemplate.update(
                "INSERT INTO invite_codes (code, created_by, expires_at, created_at) VALUES (?, ?, ?, ?)",
                "C1", admin.userId(), null, "2026-01-01T00:00:00.000Z");
        jdbcTemplate.update(
                "INSERT INTO invite_codes (code, created_by, expires_at, created_at) VALUES (?, ?, ?, ?)",
                "C2", admin.userId(), null, "2026-03-01T00:00:00.000Z");
        jdbcTemplate.update(
                "INSERT INTO invite_codes (code, created_by, expires_at, created_at) VALUES (?, ?, ?, ?)",
                "C3", admin.userId(), null, "2026-02-01T00:00:00.000Z");

        List<InviteCode> all = inviteCodeRepository.findAllOrderByCreatedAtDesc();
        assertEquals(List.of("C2", "C3", "C1"), all.stream().map(InviteCode::code).toList());
    }

    @Test
    void findAllWithIdOrderByCreatedAtDescReturnsRowidsNewestFirst() {
        User admin = insertUser("admin");
        // explicit created_at values make the ordering deterministic
        jdbcTemplate.update(
                "INSERT INTO invite_codes (code, created_by, expires_at, created_at) VALUES (?, ?, ?, ?)",
                "W1", admin.userId(), null, "2026-01-01T00:00:00.000Z");
        jdbcTemplate.update(
                "INSERT INTO invite_codes (code, created_by, expires_at, created_at) VALUES (?, ?, ?, ?)",
                "W2", admin.userId(), null, "2026-03-01T00:00:00.000Z");
        jdbcTemplate.update(
                "INSERT INTO invite_codes (code, created_by, expires_at, created_at) VALUES (?, ?, ?, ?)",
                "W3", admin.userId(), null, "2026-02-01T00:00:00.000Z");
        // same created_at as W2: rowid DESC must break the tie (W4 inserted later wins)
        jdbcTemplate.update(
                "INSERT INTO invite_codes (code, created_by, expires_at, created_at) VALUES (?, ?, ?, ?)",
                "W4", admin.userId(), null, "2026-03-01T00:00:00.000Z");

        List<InviteCodeRepository.InviteCodeRow> all = inviteCodeRepository.findAllWithIdOrderByCreatedAtDesc();
        assertEquals(List.of("W4", "W2", "W3", "W1"),
                all.stream().map(row -> row.inviteCode().code()).toList());
        // ids are the opaque SQLite rowids; W4/W2 share created_at, so the
        // rowid DESC tie-break puts the later-inserted W4 first (4 before 2)
        List<Long> ids = all.stream().map(InviteCodeRepository.InviteCodeRow::id).toList();
        assertEquals(4, ids.stream().distinct().count(), "each row must carry a distinct rowid");
        assertTrue(ids.get(0) > ids.get(1), "rowid DESC must break the created_at tie, got " + ids);
        // findById returns the same row
        InviteCodeRepository.InviteCodeRow byId =
                inviteCodeRepository.findById(ids.get(2)).orElseThrow();
        assertEquals("W3", byId.inviteCode().code());
        assertEquals(ids.get(2), byId.id());
        assertTrue(inviteCodeRepository.findById(-1L).isEmpty());
        assertTrue(inviteCodeRepository.findById(999_999L).isEmpty());
    }

    @Test
    void deleteUnusedByIdDeletesOnlyUnusedCodes() {
        User admin = insertUser("admin");
        User bob = insertUser("bob");
        inviteCodeRepository.insert(new InviteCode("DEL-FREE", admin.userId(), null, null, null));
        inviteCodeRepository.insert(new InviteCode("DEL-USED", admin.userId(), null, null, null));
        inviteCodeRepository.markUsedIfAvailable("DEL-USED", bob.userId(), NOW);
        long freeId = idOf("DEL-FREE");
        long usedId = idOf("DEL-USED");

        // unused code: deleted atomically, exactly one row
        assertTrue(inviteCodeRepository.deleteUnusedById(freeId));
        assertTrue(inviteCodeRepository.findById(freeId).isEmpty());
        assertTrue(inviteCodeRepository.findByCode("DEL-FREE").isEmpty());
        // deleting again -> false (no longer exists)
        assertFalse(inviteCodeRepository.deleteUnusedById(freeId));

        // used code: DELETE ... AND used_by IS NULL matches nothing -> false, row intact
        assertFalse(inviteCodeRepository.deleteUnusedById(usedId));
        assertEquals(bob.userId(), inviteCodeRepository.findById(usedId).orElseThrow().inviteCode().usedBy());

        // non-existent id -> false
        assertFalse(inviteCodeRepository.deleteUnusedById(424_242L));
    }

    private long idOf(String code) {
        return inviteCodeRepository.findAllWithIdOrderByCreatedAtDesc().stream()
                .filter(row -> row.inviteCode().code().equals(code))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("fixture code missing: " + code))
                .id();
    }
}
