package com.kidsnote.backup.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.domain.UserRole;

class UserRepositoryTest extends RepositoryTestSupport {

    @Test
    void insertAssignsGeneratedIdAndDbDefaultCreatedAt() {
        User saved = userRepository.insert(
                new User(0, "alice", "hash-a", UserRole.ADMIN, "https://hooks.example/t", null));

        assertTrue(saved.userId() > 0, "generated user_id must be filled in");
        assertNotNull(saved.createdAt(), "created_at DB default must be read back");
        // the raw DB value must use the same fixed-width format as schema.sql defaults
        String rawCreatedAt = jdbcTemplate.queryForObject(
                "SELECT created_at FROM users WHERE user_id = ?", String.class, saved.userId());
        assertTrue(rawCreatedAt != null && rawCreatedAt.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"),
                "created_at must use the schema.sql strftime format: " + rawCreatedAt);

        User found = userRepository.findById(saved.userId()).orElseThrow();
        assertEquals("alice", found.username());
        assertEquals("hash-a", found.passwordHash());
        assertEquals(UserRole.ADMIN, found.role());
        assertEquals("https://hooks.example/t", found.alertWebhookUrl());
        assertEquals(saved.createdAt(), found.createdAt());
    }

    @Test
    void findByUsernameFindAllAndCount() {
        User alice = insertUser("alice", UserRole.ADMIN);
        User bob = insertUser("bob");

        assertEquals(alice.userId(), userRepository.findByUsername("alice").orElseThrow().userId());
        assertTrue(userRepository.findByUsername("nobody").isEmpty());

        List<User> all = userRepository.findAll();
        assertEquals(List.of(alice.userId(), bob.userId()),
                all.stream().map(User::userId).toList());
        assertEquals(2, userRepository.count());
    }

    @Test
    void updateAlertWebhookUrl() {
        User user = insertUser("alice");
        assertNull(userRepository.findById(user.userId()).orElseThrow().alertWebhookUrl());

        assertEquals(1, userRepository.updateAlertWebhookUrl(user.userId(), "https://hooks.example/new"));
        assertEquals("https://hooks.example/new",
                userRepository.findById(user.userId()).orElseThrow().alertWebhookUrl());

        // clearing back to NULL is allowed (nullable column)
        assertEquals(1, userRepository.updateAlertWebhookUrl(user.userId(), null));
        assertNull(userRepository.findById(user.userId()).orElseThrow().alertWebhookUrl());

        assertEquals(0, userRepository.updateAlertWebhookUrl(999_999L, "x"), "unknown id affects 0 rows");
    }

    @Test
    void updatePasswordHash() {
        User alice = insertUser("alice");
        User bob = insertUser("bob");
        String bobHashBefore = userRepository.findById(bob.userId()).orElseThrow().passwordHash();

        assertEquals(1, userRepository.updatePasswordHash(alice.userId(), "new-hash-a"));
        assertEquals("new-hash-a", userRepository.findById(alice.userId()).orElseThrow().passwordHash());
        // other users are untouched
        assertEquals(bobHashBefore, userRepository.findById(bob.userId()).orElseThrow().passwordHash());

        assertEquals(0, userRepository.updatePasswordHash(999_999L, "x"), "unknown id affects 0 rows");
    }
}
