package com.kidsnote.backup.client;

import java.nio.file.Path;

import com.kidsnote.backup.channel.DeliveryException;

/**
 * Naver MYBOX delivery API client (SPEC.md 5.2).
 *
 * <p>All failures are wrapped in {@link DeliveryException} with a category
 * (AUTH_FAILED / QUOTA_FULL / RETRYABLE). The PAT is a bearer secret: it is
 * only ever sent in the {@code Authorization} header and must never appear
 * in logs, exception messages or cache keys (AGENTS.md 1.1).</p>
 */
public interface NaverMyboxApiClient {

    /**
     * Returns the folder id of the {@code yyyy-MM} monthly folder below
     * {@code rootFolderId} for the given delivery target, creating it when
     * absent. Results are cached in memory keyed by
     * {@code targetId + ":" + rootFolderId + ":" + yearMonth} so that two
     * targets sharing a root folder never share a cached folder (review C-2);
     * the PAT is deliberately NOT part of the cache key.
     */
    String ensureMonthlyFolder(long targetId, String pat, String rootFolderId, String yearMonth);

    /**
     * Uploads one file: first obtains a one-time {@code uploadUrl} via
     * {@code POST /v1/drive/files}, then uploads the bytes as
     * {@code multipart/form-data} field {@code Filedata} to that URL.
     */
    void uploadFile(String pat, String folderId, Path file, String fileName);

    /** Clears the in-memory monthly folder cache (e.g. after a 404 invalidation or in tests). */
    void clearCache();
}
