package com.kidsnote.backup.client;

import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * External kidsnote (어린이집 알림장) API client. Implementations must use
 * the separated {@code HttpClient} beans: API calls go through the
 * {@code Redirect.NEVER} client, image downloads through the cookie-less
 * CDN client (AGENTS.md 2.2).
 */
public interface KidsnoteApiClient {

    /**
     * One-shot kidsnote login. {@code username}/{@code password} are used
     * ONLY to build this single request and must never be stored in a field,
     * log or exception; after this method returns the references are out of
     * scope (zero-credential storage, AGENTS.md 1.1). Phase 4 wiring only.
     *
     * @return the session material (sessionid + child_id)
     * @throws SessionExpiredException on 401/403/redirect/HTML auth failures
     * @throws KidsnoteApiException    on transport or protocol errors
     */
    KidsnoteSession login(String username, String password);

    /**
     * One-shot kidsnote login that resolves ALL children linked to the
     * account (multi-child linking). Like {@link #login(String, String)} the
     * credentials are used ONLY to build the single login request and are
     * never stored, logged or echoed.
     *
     * <p>Default implementation delegates to {@link #login(String, String)}
     * and wraps its single child, so existing mock/stub implementations stay
     * 100% source- and binary-compatible.</p>
     *
     * @return the session material plus every linked child
     * @throws SessionExpiredException on 401/403/redirect/HTML auth failures
     * @throws KidsnoteApiException    when the account has no linked child or
     *                                on transport/protocol errors
     */
    default KidsnoteLoginChildren loginWithChildren(String username, String password) {
        KidsnoteSession s = login(username, password);
        return new KidsnoteLoginChildren(s.sessionId(),
                List.of(new KidsnoteChildInfo(s.childId(), "", null, null)));
    }

    /**
     * Fetches the report image list for a child.
     *
     * @param sessionId kidsnote {@code sessionid} cookie value (secret)
     * @param childId   kidsnote child id (secret)
     * @throws SessionExpiredException on 301/302/303/307/308, 401, 403 or a
     *                                   {@code text/html} response (never followed/never retried)
     * @throws KidsnoteApiException     on transport/protocol errors
     */
    List<KidsnoteReportImage> fetchReportImages(String sessionId, String childId);

    /**
     * Fetches the report image list for a child, optionally restricted to
     * entries taken at or after {@code sinceInclusive} (inclusive lower
     * bound). A {@code null} {@code sinceInclusive} means "incremental":
     * identical to {@link #fetchReportImages(String, String)}.
     *
     * <p>Default implementation delegates to the two-argument method so
     * existing mock/stub implementations stay 100% source- and
     * binary-compatible.</p>
     *
     * @param sessionId       kidsnote {@code sessionid} cookie value (secret)
     * @param childId         kidsnote child id (secret)
     * @param sinceInclusive  inclusive lower bound for the entry timestamp, or
     *                        {@code null} for the legacy incremental behavior
     * @throws SessionExpiredException on 301/302/303/307/308, 401, 403 or a
     *                                   {@code text/html} response (never followed/never retried)
     * @throws KidsnoteApiException     on transport/protocol errors
     */
    default List<KidsnoteReportImage> fetchReportImages(String sessionId, String childId, Instant sinceInclusive) {
        return fetchReportImages(sessionId, childId);
    }

    /**
     * Downloads one CDN image into {@code destination} atomically: bytes
     * stream into a {@code .part} sibling first and are moved onto the
     * destination only on success; on any failure the {@code .part} file is
     * removed and the destination is left untouched.
     *
     * <p>The request MUST NOT carry any {@code Cookie} header (in particular
     * no {@code sessionid}).</p>
     */
    void downloadImage(URI imageUrl, Path destination);
}
