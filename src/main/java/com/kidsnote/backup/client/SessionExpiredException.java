package com.kidsnote.backup.client;

/**
 * Raised when the kidsnote session is expired or invalid: HTTP
 * 301/302/303/307/308 redirect, 401, 403, or an HTML response instead of
 * JSON (SPEC.md 3.1, AGENTS.md 2.2).
 *
 * <p>Carries a static, non-sensitive message only. Session ids, child ids,
 * request URLs and credentials must NEVER be embedded (AGENTS.md 1.1).
 * This exception never triggers an automatic re-login: the caller marks the
 * source EXPIRED and lets the user re-authenticate via the web UI.</p>
 */
public class SessionExpiredException extends RuntimeException {

    public SessionExpiredException() {
        super("Kidsnote session is expired or invalid; re-authentication is required");
    }

    public SessionExpiredException(String message) {
        super(message);
    }
}
