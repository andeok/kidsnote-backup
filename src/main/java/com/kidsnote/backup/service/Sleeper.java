package com.kidsnote.backup.service;

/**
 * Pacing hook between collection requests (AGENTS.md 2.2 rate limiting).
 * The default bean is {@code Thread::sleep}; tests inject a recording
 * sleeper so the 15-45s source delay and 500-1500ms image jitter are
 * verified without actually waiting.
 */
@FunctionalInterface
public interface Sleeper {

    void sleepMillis(long millis) throws InterruptedException;
}
