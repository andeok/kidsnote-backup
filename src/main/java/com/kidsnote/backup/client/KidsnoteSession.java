package com.kidsnote.backup.client;

/**
 * Kidsnote session material: the {@code sessionid} cookie value and the
 * {@code child_id}. Both are secrets, so {@link #toString()} masks them
 * (AGENTS.md 1.1) and they must never appear in logs or exception messages.
 */
public record KidsnoteSession(String sessionId, String childId) {

    @Override
    public String toString() {
        return "KidsnoteSession[sessionId=***, childId=***]";
    }
}
