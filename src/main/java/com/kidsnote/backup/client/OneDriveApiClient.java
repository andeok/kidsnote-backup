package com.kidsnote.backup.client;

import java.nio.file.Path;

import com.kidsnote.backup.channel.DeliveryException;

/**
 * OneDrive backup channel client (Microsoft Graph API v1.0, channel 3-B).
 *
 * <p>All failures are wrapped in {@link DeliveryException} with a category
 * (AUTH_FAILED / QUOTA_FULL / RETRYABLE). Tokens are bearer secrets: they are
 * only ever sent in the {@code Authorization} header and must never appear in
 * logs, exception messages or {@code toString()} (AGENTS.md 1.1).</p>
 */
public interface OneDriveApiClient {

    /**
     * Exchanges a refresh token for a fresh access token via
     * {@code POST {oauthTokenUrl}} ({@code application/x-www-form-urlencoded},
     * {@code grant_type=refresh_token}). {@code clientSecret} is only included
     * when non-blank (public clients omit it).
     *
     * @return the parsed token set; {@link OneDriveToken#rotatedRefreshToken()}
     *         carries the new refresh token when Microsoft rotated it
     */
    OneDriveToken refreshAccessToken(String clientId, String clientSecret, String refreshToken);

    /**
     * Uploads one local file to {@code remoteFolderPath}/{@code fileName} in
     * the signed-in user's OneDrive. Files up to 4 MiB use a single
     * {@code PUT .../content}; larger files use an upload session with
     * 320 KiB * 10 = 3,276,800 byte chunks.
     */
    void uploadFile(String accessToken, String remoteFolderPath, String fileName, Path localFile);
}
