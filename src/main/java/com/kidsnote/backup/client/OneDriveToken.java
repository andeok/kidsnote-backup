package com.kidsnote.backup.client;

import java.time.Instant;

/**
 * Microsoft Graph access token set returned by the OAuth token endpoint
 * (channel 3-B).
 *
 * <p>SECURITY (AGENTS.md 1.1): {@code accessToken}, {@code rotatedRefreshToken}
 * are bearer secrets — {@link #toString()} masks ALL of them as {@code ***}
 * and they must never appear in logs or exception messages.</p>
 *
 * @param accessToken         short-lived Graph API access token
 * @param expiresAt           absolute expiry computed from {@code expires_in}
 * @param rotatedRefreshToken refresh token rotated by the token endpoint
 *                            (may be {@code null} when the endpoint did not
 *                            return a new one)
 */
public record OneDriveToken(String accessToken, Instant expiresAt, String rotatedRefreshToken) {

    @Override
    public String toString() {
        return "OneDriveToken[accessToken=***, expiresAt=" + expiresAt + ", rotatedRefreshToken=***]";
    }
}
