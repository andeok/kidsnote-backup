package com.kidsnote.backup.client;

/**
 * Transport-level or protocol-level kidsnote API failure that is NOT a
 * session expiry (network error, unexpected status, malformed JSON).
 *
 * <p>Messages are static and non-sensitive: session ids, child ids, request
 * URLs and credentials must never be embedded (AGENTS.md 1.1). Causes from
 * {@link java.net.http.HttpClient} are deliberately not propagated because
 * their messages can contain the request URI.</p>
 */
public class KidsnoteApiException extends RuntimeException {

    public KidsnoteApiException(String message) {
        super(message);
    }
}
