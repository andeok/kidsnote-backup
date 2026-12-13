package com.kidsnote.backup.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.util.BatchInterruptedException;
import com.kidsnote.backup.util.UrlSafety;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@link HttpClient}-based {@link KidsnoteApiClient} (AGENTS.md 2.2).
 *
 * <p>API calls use the injected {@code kidsnoteApiHttpClient}
 * ({@code Redirect.NEVER}, stateless — no cookie jar, review C-1); the
 * {@code sessionid} cookie is attached to API calls only via an explicit
 * per-request {@code Cookie} header. Image downloads use the injected
 * {@code cdnDownloadHttpClient} which also has NO cookie handler, so no
 * {@code Cookie} header is ever attached to CDN requests.</p>
 *
 * <p>SSRF + size guard (review H-6): every download URL (and every manual
 * redirect hop, max 3) is validated by {@link UrlSafety}; downloads larger
 * than {@code app.backup.max-download-bytes} are aborted and the
 * {@code .part} file is removed.</p>
 *
 * <p>SECURITY (AGENTS.md 1.1): sessionId/childId/image URLs never appear in
 * logs or exception messages — all failures raise exceptions with static,
 * non-sensitive text, and transport causes (which may embed request URIs)
 * are deliberately not propagated. {@link #login(String, String)} uses the
 * credentials only to build the single request body; they are never stored
 * in a field and go out of scope when the method returns. A {@code Set-Cookie}
 * {@code sessionid} in the login response is parsed directly from the response
 * headers and never persisted anywhere.</p>
 *
 * <p>Live kidsnote web API contracts (stubbed in tests):
 * <ul>
 *   <li>login: {@code POST /api/web/login} with a JSON body
 *       {@code {"username":..,"password":..}} -> 200 +
 *       {@code Set-Cookie: sessionid=..} (JSON {@code session_id} fallback);
 *       400 (e.g. {@code {"err_code":"invalid_login"}}), redirects, 401/403
 *       or {@code text/html} -> {@link SessionExpiredException}</li>
 *   <li>child id: {@code GET /api/v1/me/info} -> {@code children[0].id}
 *       (fallbacks {@code child_id}, {@code enrollment.child_id}); if absent,
 *       {@code GET /api/v1/children/} -> first element of the root array or
 *       of {@code results}</li>
 *   <li>feeds (DRF paginated): {@code GET /api/v1_2/children/{childId}/reports/?page_size=20}
 *       (ids prefixed {@code report:}) and
 *       {@code GET /api/v1_2/children/{childId}/albums/?page_size=20}
 *       (ids prefixed {@code album:}, 404 tolerated); each page is
 *       {@code {"results":[{"id":..,"created":..,"attached_images":[{"id":..,"original":..,"original_file_name":..}]}],"next":..}}
 *       and — when {@code kidsnote-include-videos} is on — each entry may also carry
 *       {@code attached_video} (single object) or {@code attached_videos} (array)
 *       with {@code id/original/high/url/low/original_file_name}; videos are collected
 *       under their own {@code report_vid_}/{@code album_vid_} id namespaces.
 *       {@code next} is either a URL/relative reference or a BARE
 *       continuation token (page number / cursor / date string), which is
 *       re-attached to the initial page URL as {@code ?page=...}; either
 *       form is followed only while it resolves to the SAME
 *       scheme/host/port as the configured base URL (max
 *       {@code kidsnoteMaxPagesPerFeed} pages per feed, and never the same
 *       page twice) — otherwise the {@code sessionid} cookie would leak to
 *       a foreign origin (SSRF)</li>
 * </ul></p>
 */
@Component
public class HttpKidsnoteApiClient implements KidsnoteApiClient {

    private static final Set<Integer> SESSION_EXPIRED_STATUSES = Set.of(301, 302, 303, 307, 308, 401, 403);
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);
    private static final int MAX_REDIRECT_HOPS = 3;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final String LOGIN_PATH = "/api/web/login";
    private static final String ME_INFO_PATH = "/api/v1/me/info";
    private static final String CHILDREN_PATH = "/api/v1/children/";
    private static final String CHILD_FEED_PREFIX = "/api/v1_2/children/";
    private static final String REPORTS_SUFFIX = "/reports/?page_size=20";
    private static final String ALBUMS_SUFFIX = "/albums/?page_size=20";
    private static final String REPORT_ID_PREFIX = "report:";
    private static final String ALBUM_ID_PREFIX = "album:";
    // Filesystem-safe image-id namespaces (M-1): '_' instead of ':' so the id
    // stays usable in staging/SFTP/Android/MYBOX file names and cannot collide
    // with the other feed in the DB UNIQUE(source_id, image_id) key.
    private static final String REPORT_IMAGE_ID_PREFIX = "report_";
    private static final String ALBUM_IMAGE_ID_PREFIX = "album_";
    // Video-id namespaces: dedicated prefixes so a video id can NEVER collide
    // with an image id (report_/album_) in the DB UNIQUE(source_id, image_id) key.
    private static final String REPORT_VIDEO_ID_PREFIX = "report_vid_";
    private static final String ALBUM_VIDEO_ID_PREFIX = "album_vid_";
    /** Child-id whitelist (M-2): a safe URL path segment, nothing else. */
    private static final Pattern CHILD_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+$");
    /** URI scheme detector (RFC 3986): {@code scheme = ALPHA *( ALPHA / DIGIT / "+" / "-" / "." ) ":"}. */
    private static final Pattern URI_SCHEME_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:");
    /** Feed label for the static, non-sensitive HTTP status error message. */
    private static final String REPORTS_FEED_LABEL = "reports";
    private static final String ALBUMS_FEED_LABEL = "albums";

    private final HttpClient apiClient;
    private final HttpClient cdnClient;
    private final String baseUrl;
    private final URI baseUri;
    private final ObjectMapper objectMapper;
    private final boolean allowLocalUrls;
    private final long maxDownloadBytes;
    private final int maxPagesPerFeed;
    private final int backfillMaxPagesPerFeed;
    private final boolean includeVideos;

    public HttpKidsnoteApiClient(
            @Qualifier("kidsnoteApiHttpClient") HttpClient kidsnoteApiHttpClient,
            @Qualifier("cdnDownloadHttpClient") HttpClient cdnDownloadHttpClient,
            BackupProperties properties,
            ObjectMapper objectMapper) {
        this.apiClient = kidsnoteApiHttpClient;
        this.cdnClient = cdnDownloadHttpClient;
        String configured = properties.getKidsnoteBaseUrl();
        this.baseUrl = configured.endsWith("/")
                ? configured.substring(0, configured.length() - 1)
                : configured;
        this.baseUri = URI.create(this.baseUrl);
        this.objectMapper = objectMapper;
        this.allowLocalUrls = properties.isAllowLocalUrls();
        this.maxDownloadBytes = properties.getMaxDownloadBytes();
        this.maxPagesPerFeed = Math.max(1, properties.getKidsnoteMaxPagesPerFeed());
        this.backfillMaxPagesPerFeed = Math.max(1, properties.getKidsnoteBackfillMaxPagesPerFeed());
        this.includeVideos = properties.isKidsnoteIncludeVideos();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Delegates to {@link #loginWithChildren(String, String)} and returns
     * the FIRST linked child — 100% behavior-compatible with the historical
     * single-child login (including the "no linked child" error).</p>
     */
    @Override
    public KidsnoteSession login(String username, String password) {
        KidsnoteLoginChildren result = loginWithChildren(username, password);
        return new KidsnoteSession(result.sessionId(), result.children().get(0).childId());
    }

    /**
     * {@inheritDoc}
     *
     * <p>Reuses the exact login call / {@code Set-Cookie: sessionid} parsing
     * of the historical {@code login(...)}, then resolves ALL children from
     * {@code GET /api/v1/me/info} ({@code children[]}); when that array is
     * absent/empty, the legacy root-level {@code child_id} /
     * {@code enrollment.child_id} fallbacks of {@code me/info} are tried, and
     * only then {@code GET /api/v1/children/} (root array or
     * {@code results} array). Each entry's child id is read from
     * {@code id} / {@code child_id} / {@code enrollment.child_id} /
     * {@code enrollment[0].child_id}, must pass {@link #validateChildId(String)}
     * (malformed ids are skipped, never echoed) and is deduplicated in encounter
     * order. Zero children -> {@link KidsnoteApiException} with a static message.</p>
     */
    @Override
    public KidsnoteLoginChildren loginWithChildren(String username, String password) {
        String sessionId = performLogin(username, password);
        List<KidsnoteChildInfo> children = resolveChildren(sessionId);
        if (children.isEmpty()) {
            throw new KidsnoteApiException("Kidsnote account has no linked child");
        }
        return new KidsnoteLoginChildren(sessionId, children);
    }

    /**
     * Performs the single login request and returns only the freshly parsed
     * {@code sessionid} (never stored anywhere). The credentials exist only
     * in this method's local scope (zero-credential storage, AGENTS.md 1.1).
     */
    private String performLogin(String username, String password) {
        // Zero-credential storage (AGENTS.md 1.1): username/password are
        // validated, used ONLY to build this single request body, and are
        // never stored in a field, log or exception. They become GC-eligible
        // as soon as this method returns.
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            // Message deliberately does not echo the input values (M-11).
            throw new IllegalArgumentException("Kidsnote login requires a non-blank username and password");
        }
        // Live web API: JSON body {"username":..,"password":..}. The credentials
        // exist only in this local variable and in the single request body.
        String body;
        try {
            body = objectMapper.writeValueAsString(Map.of("username", username, "password", password));
        } catch (Exception e) {
            throw new KidsnoteApiException("Kidsnote login request could not be serialized");
        }
        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(baseUrl + LOGIN_PATH))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
        } catch (IllegalArgumentException e) {
            throw new KidsnoteApiException("Kidsnote login request could not be built");
        }

        HttpResponse<String> response = sendApi(request);
        ensureSessionAlive(response);
        if (response.statusCode() == 400) {
            // e.g. {"err_code":"invalid_login"} — bad credentials are an auth
            // failure and map to 401 KIDSNOTE_AUTH_FAILED in the controller.
            throw new SessionExpiredException();
        }
        if (response.statusCode() != 200) {
            // 5xx and other non-200 statuses are transport/protocol failures,
            // not session expiries (M-11).
            throw new KidsnoteApiException("Kidsnote login failed with status " + response.statusCode());
        }
        // C-1: parse the sessionid straight from the Set-Cookie response
        // headers; nothing is stored in any cookie jar. JSON body is only a
        // fallback when no Set-Cookie header was returned.
        String sessionId = parseSessionIdFromSetCookie(response.headers().allValues("Set-Cookie"));
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = textOrNull(parseJson(response.body()), "session_id");
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new KidsnoteApiException("Kidsnote login response is missing session material");
        }
        return sessionId;
    }

    /**
     * Resolves ALL children linked to the freshly issued session:
     * {@code GET /api/v1/me/info} {@code children[]} first; when that array is
     * absent or empty, the legacy root-level {@code child_id} /
     * {@code enrollment.child_id} fallbacks of {@code me/info}; only then
     * {@code GET /api/v1/children/} (root array or {@code {"results":[...]}}).
     * Each entry's child id ({@code id} / {@code child_id} /
     * {@code enrollment.child_id} / {@code enrollment[0].child_id}) must pass
     * the M-2 whitelist; malformed entries are skipped silently (never echoed)
     * and duplicates are removed in encounter order ({@link LinkedHashMap}).
     */
    private List<KidsnoteChildInfo> resolveChildren(String sessionId) {
        HttpResponse<String> meInfo = sendApi(getJson(uri(ME_INFO_PATH), sessionId));
        ensureSessionAlive(meInfo);
        if (meInfo.statusCode() != 200) {
            throw new KidsnoteApiException("Kidsnote me/info request returned an unexpected status");
        }
        JsonNode meRoot = parseJson(meInfo.body());
        JsonNode childrenNode = meRoot.get("children");
        if (childrenNode != null && childrenNode.isArray() && childrenNode.size() > 0) {
            LinkedHashMap<String, KidsnoteChildInfo> byChildId = new LinkedHashMap<>();
            boolean first = true;
            for (JsonNode node : childrenNode) {
                String childId = extractChildIdFromNode(node);
                if (childId == null) {
                    continue; // no usable id on this entry — skip without echoing
                }
                if (first) {
                    // Legacy strict M-2 check on children[0]: a malformed id of the
                    // first child must fail the login loudly (never persisted).
                    validateChildId(childId);
                    first = false;
                }
                collectChild(byChildId, node, childId);
            }
            if (!byChildId.isEmpty()) {
                return List.copyOf(byChildId.values());
            }
            // every children[] entry had no usable id -> legacy fallback chain below
        }
        // Legacy single-child root fallbacks of me/info (root child_id /
        // root enrollment.child_id) — keeps the historical login() contract.
        String rootChildId = firstNonBlank(textOrNull(meRoot, "child_id"),
                textOrNull(meRoot.path("enrollment"), "child_id"));
        if (rootChildId != null) {
            validateChildId(rootChildId); // legacy strict M-2 check
            LinkedHashMap<String, KidsnoteChildInfo> single = new LinkedHashMap<>();
            collectChild(single, meRoot, rootChildId);
            return List.copyOf(single.values());
        }
        // Final fallback: GET /api/v1/children/ — root array or {"results":[...]}.
        HttpResponse<String> children = sendApi(getJson(uri(CHILDREN_PATH), sessionId));
        ensureSessionAlive(children);
        if (children.statusCode() != 200) {
            throw new KidsnoteApiException("Kidsnote children request returned an unexpected status");
        }
        JsonNode root = parseJson(children.body());
        List<JsonNode> nodes = new ArrayList<>();
        if (root.isArray()) {
            root.forEach(nodes::add);
        } else {
            JsonNode results = root.path("results");
            if (results.isArray()) {
                results.forEach(nodes::add);
            }
        }
        LinkedHashMap<String, KidsnoteChildInfo> byChildId = new LinkedHashMap<>();
        boolean first = true;
        for (JsonNode node : nodes) {
            String childId = extractChildIdFromNode(node);
            if (childId == null) {
                continue;
            }
            if (first) {
                validateChildId(childId); // legacy strict M-2 check on the first entry
                first = false;
            }
            collectChild(byChildId, node, childId);
        }
        return List.copyOf(byChildId.values());
    }

    /**
     * Extracts the child id of one child node: {@code id}, then
     * {@code child_id}, then {@code enrollment.child_id} (object) or
     * {@code enrollment[0].child_id} (array). Blank values yield {@code null}
     * so the next fallback runs (Low-1).
     */
    private static String extractChildIdFromNode(JsonNode node) {
        String id = firstNonBlank(textOrNull(node, "id"), textOrNull(node, "child_id"));
        if (id != null) {
            return id;
        }
        JsonNode enrollment = node.get("enrollment");
        if (enrollment != null && enrollment.isArray() && enrollment.size() > 0) {
            id = textOrNull(enrollment.get(0), "child_id");
        } else {
            id = textOrNull(node.path("enrollment"), "child_id");
        }
        return (id != null && !id.isBlank()) ? id : null;
    }

    /**
     * Validates (M-2 whitelist) and registers one child node. Invalid child
     * ids are skipped — never handed out, never echoed. {@code name} defaults
     * to {@code ""} when absent; {@code centerName} comes from the enrollment
     * (first array element, or the object itself) {@code center_name}, else the
     * root {@code center_name}; {@code className} from the enrollment
     * {@code class_name} / {@code belong_to_class_name}, else the root
     * {@code class_name}.
     */
    private static void collectChild(LinkedHashMap<String, KidsnoteChildInfo> byChildId, JsonNode node,
            String childId) {
        try {
            validateChildId(childId);
        } catch (KidsnoteApiException e) {
            return; // malformed child id: blocked silently (M-2), never echoed
        }
        if (byChildId.containsKey(childId)) {
            return; // duplicate child id — keep the first occurrence only
        }
        String name = textOrNull(node, "name");
        if (name == null || name.isBlank()) {
            name = "";
        }
        JsonNode enrollment = node.get("enrollment");
        JsonNode enrollmentRef = null;
        if (enrollment != null && enrollment.isArray() && enrollment.size() > 0) {
            enrollmentRef = enrollment.get(0);
        } else if (enrollment != null && enrollment.isObject()) {
            enrollmentRef = enrollment;
        }
        String centerName = enrollmentRef != null ? textOrNull(enrollmentRef, "center_name") : null;
        if (centerName == null) {
            centerName = textOrNull(node, "center_name");
        }
        String className = null;
        if (enrollmentRef != null) {
            className = firstNonBlank(textOrNull(enrollmentRef, "class_name"),
                    textOrNull(enrollmentRef, "belong_to_class_name"));
        }
        if (className == null) {
            className = textOrNull(node, "class_name");
        }
        byChildId.put(childId, new KidsnoteChildInfo(childId, name, centerName, className));
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return (b != null && !b.isBlank()) ? b : null;
    }

    @Override
    public List<KidsnoteReportImage> fetchReportImages(String sessionId, String childId) {
        return fetchReportImages(sessionId, childId, null);
    }

    /**
     * {@inheritDoc}
     *
     * <p>When {@code sinceInclusive} is non-null (admin backfill run) the page
     * cap switches from {@code kidsnoteMaxPagesPerFeed} to
     * {@code kidsnoteBackfillMaxPagesPerFeed}, entries taken strictly before
     * {@code sinceInclusive} are excluded from the result, and — because the
     * feed is newest-first — pagination stops early as soon as a page has
     * dated entries and ALL of them are older than {@code sinceInclusive}.
     * A {@code null} {@code sinceInclusive} keeps the legacy incremental
     * behavior (cap {@code kidsnoteMaxPagesPerFeed}, no filtering, no early
     * stop).</p>
     */
    @Override
    public List<KidsnoteReportImage> fetchReportImages(String sessionId, String childId, Instant sinceInclusive) {
        // sessionId/childId are secrets: they appear only in the request, never
        // in logs or exceptions. The stateless client attaches them solely via
        // this explicit Cookie header (C-1). M-2: the child id must pass the
        // whitelist before it is placed into a URL path segment; whitelist
        // characters are URL-unreserved, so no further encoding is needed.
        validateChildId(childId);
        int maxPages = (sinceInclusive == null)
                ? Math.max(1, maxPagesPerFeed)
                : Math.max(1, backfillMaxPagesPerFeed);
        List<KidsnoteReportImage> result = new ArrayList<>();
        result.addAll(fetchFeed(sessionId, childId, REPORTS_FEED_LABEL, REPORTS_SUFFIX, REPORT_ID_PREFIX,
                REPORT_IMAGE_ID_PREFIX, REPORT_VIDEO_ID_PREFIX, false, sinceInclusive, maxPages));
        // Some institutions do not use the album feature: a 404 there is
        // tolerated as an empty feed (302/401/403/text/html still raise
        // SessionExpiredException inside fetchFeed via ensureSessionAlive).
        result.addAll(fetchFeed(sessionId, childId, ALBUMS_FEED_LABEL, ALBUMS_SUFFIX, ALBUM_ID_PREFIX,
                ALBUM_IMAGE_ID_PREFIX, ALBUM_VIDEO_ID_PREFIX, true, sinceInclusive, maxPages));
        return result;
    }

    /**
     * Fetches one DRF-paginated feed ({@code results} + {@code next}) with the
     * {@code sessionid} cookie. {@code next} is either a URL/relative
     * reference (resolved against the CURRENT page URL, so query-only refs
     * like {@code ?page=2} keep the feed path) or a BARE continuation token
     * (page number, cursor string, date string, ...), which the live
     * {@code www.kidsnote.com} web API returns as well — a bare token is
     * re-attached to the INITIAL page URL as the {@code page} query parameter.
     * Either form is followed only while it stays on the SAME
     * scheme/host/port as the configured base URL and the {@code maxPages} cap
     * is not reached; a foreign origin would leak the session cookie (SSRF), so
     * it aborts before any request is sent. A page URL that was already
     * requested is never requested again (infinite-loop guard). When
     * {@code sinceInclusive} is non-null, pagination additionally stops early
     * on the first page whose dated entries are all older than
     * {@code sinceInclusive} (newest-first feed).
     *
     * @param feedLabel static, non-sensitive feed name ("reports"/"albums")
     *                  used only in the HTTP-status error message
     */
    private List<KidsnoteReportImage> fetchFeed(String sessionId, String childId, String feedLabel,
            String pathSuffix, String reportIdPrefix, String imageIdPrefix, String videoIdPrefix,
            boolean tolerateNotFound, Instant sinceInclusive, int maxPages) {
        List<KidsnoteReportImage> result = new ArrayList<>();
        URI initial = uri(CHILD_FEED_PREFIX + childId + pathSuffix);
        // Infinite-loop guard: a repeated `next` (e.g. the same bare token
        // returned twice) must never cycle pages forever — each page URL is
        // requested at most once.
        Set<URI> seenPages = new HashSet<>();
        URI current = initial;
        for (int page = 1; page <= maxPages && current != null; page++) {
            if (!seenPages.add(current)) {
                break; // this exact page was already fetched — stop instead of looping
            }
            HttpResponse<String> response = sendApi(getJson(current, sessionId));
            ensureSessionAlive(response);
            int status = response.statusCode();
            if (status == 404 && tolerateNotFound) {
                return result; // feed not available for this child/institution
            }
            if (status != 200) {
                // Static message only: no URL, body, token or child id (AGENTS.md 1.1).
                throw new KidsnoteApiException("Kidsnote " + feedLabel + " feed returned HTTP " + status);
            }
            JsonNode root = parseJson(response.body());
            boolean allDatedItemsOlderThanSince =
                    parseFeedPage(root, reportIdPrefix, imageIdPrefix, videoIdPrefix, result, sinceInclusive);
            if (allDatedItemsOlderThanSince) {
                // Backfill early stop: the feed is newest-first, so once a page
                // has dated entries and every one of them is older than
                // sinceInclusive, no later page can contain anything newer.
                break;
            }
            if (page == maxPages) {
                break; // safety cap: never follow `next` beyond maxPages pages
            }
            String next = textOrNull(root, "next");
            if (next == null || next.isBlank()) {
                break;
            }
            current = resolveNextPage(initial, current, next);
        }
        return result;
    }

    /**
     * Resolves the raw {@code next} field of a feed page to the next request
     * URI. URL/relative forms ({@code /path}, {@code ?query}, absolute URLs,
     * scheme-prefixed values) are resolved against the CURRENT page URL
     * (M-3: query-only refs keep the feed path); anything else is a BARE
     * continuation token (page number, opaque cursor, date string, ...) and
     * is appended to the INITIAL page URL as the {@code page} query
     * parameter, URL-encoded. Every resolved candidate passes
     * {@link #requireSameOriginAsBase(URI)} before it is returned, so the
     * session cookie can never leak to a foreign origin (SSRF).
     */
    private URI resolveNextPage(URI initial, URI current, String rawNext) {
        // Reject raw control characters before trim() so leading/trailing CR/LF/NUL
        // cannot be silently stripped away.
        for (int i = 0; i < rawNext.length(); i++) {
            char ch = rawNext.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new KidsnoteApiException("Kidsnote pagination URL is malformed");
            }
        }
        String trimmed = rawNext.trim();
        boolean urlLike = trimmed.startsWith("/") || trimmed.startsWith("?")
                || trimmed.contains("://") || URI_SCHEME_PATTERN.matcher(trimmed).lookingAt();
        URI resolved;
        if (urlLike) {
            try {
                // M-3: resolve against the current page, not the bare base URL.
                resolved = current.resolve(trimmed);
            } catch (IllegalArgumentException e) {
                throw new KidsnoteApiException("Kidsnote pagination URL is malformed");
            }
        } else {
            // Bare continuation token: reject any whitespace before placing into query.
            for (int i = 0; i < trimmed.length(); i++) {
                if (Character.isWhitespace(trimmed.charAt(i))) {
                    throw new KidsnoteApiException("Kidsnote pagination URL is malformed");
                }
            }
            try {
                String sep = initial.getRawQuery() == null ? "?page=" : "&page=";
                resolved = URI.create(initial.toString() + sep + URLEncoder.encode(trimmed, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                throw new KidsnoteApiException("Kidsnote pagination URL is malformed");
            }
        }
        requireSameOriginAsBase(resolved);
        return resolved;
    }

    /**
     * Parses one DRF page: {@code results[]} with {@code attached_images[]} and,
     * when {@code includeVideos} is on, {@code attached_video} (single object)
     * / {@code attached_videos} (array). When {@code sinceInclusive} is
     * non-null, entries whose {@code takenAt} is strictly before the bound are
     * excluded from {@code out} — the filter is item-level ({@code takenAt}),
     * so it applies to videos exactly as it does to images.
     *
     * @return {@code true} when {@code sinceInclusive} is non-null AND the page
     *         had at least one dated entry AND every dated entry is older than
     *         {@code sinceInclusive} (signal for the caller to stop following
     *         {@code next} early)
     */
    private boolean parseFeedPage(JsonNode root, String reportIdPrefix, String imageIdPrefix,
            String videoIdPrefix, List<KidsnoteReportImage> out, Instant sinceInclusive) {
        JsonNode results = root.path("results");
        if (!results.isArray()) {
            return false;
        }
        boolean sawDatedItem = false;
        boolean allDatedItemsBeforeSince = true;
        for (JsonNode item : results) {
            String rawId = textOrNull(item, "id");
            String reportId = (rawId == null || rawId.isBlank()) ? null : reportIdPrefix + rawId;
            String created = textOrNull(item, "created");
            if (created == null || created.isBlank()) {
                created = textOrNull(item, "created_at");
            }
            if (created == null || created.isBlank()) {
                created = textOrNull(item, "date_written");
            }
            Instant takenAt = parseInstant(created);
            if (sinceInclusive != null && takenAt != null) {
                sawDatedItem = true;
                if (!takenAt.isBefore(sinceInclusive)) {
                    allDatedItemsBeforeSince = false;
                }
            }
            // Backfill filter: entries taken strictly before sinceInclusive are
            // excluded from collection (the bound itself is inclusive).
            if (sinceInclusive != null && takenAt != null && takenAt.isBefore(sinceInclusive)) {
                continue;
            }
            JsonNode images = item.path("attached_images");
            if (images.isArray()) {
                for (JsonNode image : images) {
                    String imageId = textOrNull(image, "id"); // number or string
                    if (imageId == null || imageId.isBlank()) {
                        continue; // skip malformed entries without echoing them
                    }
                    String url = textOrNull(image, "original");
                    if (url == null || url.isBlank()) {
                        url = textOrNull(image, "large");
                    }
                    if (url == null || url.isBlank()) {
                        url = textOrNull(image, "high");
                    }
                    if (url == null || url.isBlank()) {
                        url = textOrNull(image, "url");
                    }
                    if (url == null || url.isBlank()) {
                        continue;
                    }
                    URI imageUrl;
                    try {
                        imageUrl = URI.create(url);
                    } catch (IllegalArgumentException e) {
                        continue; // never echo the signed URL
                    }
                    String fileName = textOrNull(image, "original_file_name");
                    if (fileName == null || fileName.isBlank()) {
                        fileName = lastPathSegment(imageUrl);
                    }
                    // M-1: namespaced, filesystem-safe image id (report_ / album_).
                    out.add(new KidsnoteReportImage(reportId, imageIdPrefix + imageId, imageUrl, takenAt, fileName));
                }
            }
            if (includeVideos) {
                collectVideos(item, reportId, videoIdPrefix, takenAt, out);
            }
        }
        return sinceInclusive != null && sawDatedItem && allDatedItemsBeforeSince;
    }

    /**
     * Collects the videos of one feed entry: the single-object
     * {@code attached_video} field and/or the {@code attached_videos} array.
     * {@code seenVideoIds} deduplicates ids within the same item, so an id
     * present in both fields is collected only once.
     */
    private static void collectVideos(JsonNode item, String reportId, String videoIdPrefix,
            Instant takenAt, List<KidsnoteReportImage> out) {
        Set<String> seenVideoIds = new HashSet<>();
        JsonNode singleVideo = item.get("attached_video");
        if (singleVideo != null && singleVideo.isObject()) {
            addVideo(singleVideo, reportId, videoIdPrefix, takenAt, seenVideoIds, out);
        }
        JsonNode videoList = item.get("attached_videos");
        if (videoList != null && videoList.isArray()) {
            for (JsonNode video : videoList) {
                if (video != null && video.isObject()) {
                    addVideo(video, reportId, videoIdPrefix, takenAt, seenVideoIds, out);
                }
            }
        }
    }

    /**
     * Parses one video entry with the same safety rules as images: blank ids
     * and unparseable URLs are skipped silently (signed URLs are never
     * echoed), and the id is namespaced with the video prefix so it cannot
     * collide with image ids.
     */
    private static void addVideo(JsonNode video, String reportId, String videoIdPrefix,
            Instant takenAt, Set<String> seenVideoIds, List<KidsnoteReportImage> out) {
        String videoId = textOrNull(video, "id"); // number or string
        if (videoId == null || videoId.isBlank()) {
            return; // skip malformed entries without echoing them
        }
        if (seenVideoIds.contains(videoId)) {
            return; // duplicate id within the same item (attached_video + attached_videos)
        }
        String url = textOrNull(video, "original");
        if (url == null || url.isBlank()) {
            url = textOrNull(video, "high");
        }
        if (url == null || url.isBlank()) {
            url = textOrNull(video, "url");
        }
        if (url == null || url.isBlank()) {
            url = textOrNull(video, "low");
        }
        if (url == null || url.isBlank()) {
            return;
        }
        URI videoUrl;
        try {
            videoUrl = URI.create(url);
        } catch (IllegalArgumentException e) {
            return; // never echo the signed URL
        }
        String fileName = textOrNull(video, "original_file_name");
        if (fileName == null || fileName.isBlank()) {
            fileName = lastPathSegment(videoUrl);
        }
        if (fileName == null || fileName.isBlank()) {
            fileName = "video.mp4";
        }
        if (fileName.indexOf('.') < 0) {
            fileName = fileName + ".mp4"; // no extension at all -> default to mp4
        }
        // Video namespace (report_vid_ / album_vid_): can never collide with image ids.
        seenVideoIds.add(videoId);
        out.add(new KidsnoteReportImage(reportId, videoIdPrefix + videoId, videoUrl, takenAt, fileName));
    }

    /**
     * M-2: whitelist validation — only {@code [A-Za-z0-9_-]+} is a legal child
     * id. This rejects null/blank, lone dots ({@code .}, {@code ..}), path
     * separators ({@code /}, {@code \}), query/fragment markers
     * ({@code ?}, {@code #}), whitespace and control characters
     * ({@code \r}, {@code \n}, {@code \0}, ...), all without echoing the value.
     */
    private static void validateChildId(String childId) {
        if (childId == null || !CHILD_ID_PATTERN.matcher(childId).matches()) {
            throw new KidsnoteApiException("Kidsnote child id is invalid");
        }
    }

    /**
     * Cookie-leak / SSRF guard for pagination (M-3): the {@code sessionid}
     * cookie may only ever be sent to the configured kidsnote origin. Scheme,
     * host and port (with default-port normalization) must match the base URL
     * exactly; candidates with a null host or a {@code userinfo} component are
     * rejected outright. Package-private for direct unit tests.
     */
    void requireSameOriginAsBase(URI candidate) {
        if (baseUri.getHost() == null || candidate.getHost() == null
                || candidate.getRawUserInfo() != null
                || !equalsIgnoreCase(baseUri.getScheme(), candidate.getScheme())
                || !equalsIgnoreCase(baseUri.getHost(), candidate.getHost())
                || effectivePort(baseUri) != effectivePort(candidate)) {
            throw new KidsnoteApiException("Kidsnote pagination URL points outside the configured host");
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        return switch (scheme) {
            case "https" -> 443;
            case "http" -> 80;
            default -> -1;
        };
    }

    private static boolean equalsIgnoreCase(String a, String b) {
        return a == null ? b == null : a.equalsIgnoreCase(b);
    }

    private static String lastPathSegment(URI uri) {
        String path = uri.getPath();
        if (path == null || path.isBlank()) {
            return null;
        }
        int idx = path.lastIndexOf('/');
        String segment = idx >= 0 ? path.substring(idx + 1) : path;
        return segment.isBlank() ? null : segment;
    }

    private URI uri(String path) {
        try {
            return URI.create(baseUrl + path);
        } catch (IllegalArgumentException e) {
            throw new KidsnoteApiException("Kidsnote request URL could not be built");
        }
    }

    private static HttpRequest getJson(URI uri, String sessionId) {
        try {
            return HttpRequest.newBuilder(uri)
                    .timeout(REQUEST_TIMEOUT)
                    .header("Cookie", "sessionid=" + sessionId)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
        } catch (IllegalArgumentException e) {
            throw new KidsnoteApiException("Kidsnote API request could not be built");
        }
    }

    @Override
    public void downloadImage(URI imageUrl, Path destination) {
        // cdnDownloadHttpClient has NO CookieHandler and Redirect.NEVER: no
        // Cookie header (in particular no sessionid) can ever be attached
        // (AGENTS.md 2.2), and redirects are followed MANUALLY below so every
        // hop passes the SSRF guard (H-6) — a redirect can never bypass it.
        Path part = destination.resolveSibling(destination.getFileName() + ".part");
        try {
            URI current = imageUrl;
            for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
                requireAllowedUrl(current);
                HttpRequest request = HttpRequest.newBuilder(current)
                        .timeout(REQUEST_TIMEOUT)
                        .GET()
                        .build();
                HttpResponse<InputStream> response =
                        cdnClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                if (REDIRECT_STATUSES.contains(status)) {
                    String location = response.headers().firstValue("Location").orElse(null);
                    closeQuietly(response.body());
                    if (location == null || location.isBlank()) {
                        throw new KidsnoteApiException("Image download redirect is missing a Location header");
                    }
                    current = current.resolve(location);
                    continue;
                }
                if (status != 200) {
                    closeQuietly(response.body());
                    throw new KidsnoteApiException("Image download failed with status " + status);
                }
                Path parent = destination.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                try (InputStream in = response.body()) {
                    copyWithLimit(in, part, maxDownloadBytes);
                }
                // Atomic publish: only a complete download ever reaches the destination.
                Files.move(part, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            }
            throw new KidsnoteApiException("Image download exceeded the redirect limit");
        } catch (KidsnoteApiException | BatchInterruptedException e) {
            deleteQuietly(part);
            throw e;
        } catch (IOException e) {
            deleteQuietly(part);
            throw new KidsnoteApiException("Image download failed");
        } catch (InterruptedException e) {
            // H-5: never swallow an interrupt — restore the flag and abort the batch.
            Thread.currentThread().interrupt();
            deleteQuietly(part);
            throw new BatchInterruptedException();
        } catch (RuntimeException e) {
            deleteQuietly(part);
            throw e;
        }
    }

    // ---------- helpers (all messages static and non-sensitive) ----------

    private void requireAllowedUrl(URI uri) {
        try {
            UrlSafety.requireAllowed(uri, allowLocalUrls);
        } catch (IllegalArgumentException e) {
            throw new KidsnoteApiException(e.getMessage());
        }
    }

    private static void copyWithLimit(InputStream in, Path part, long maxBytes) throws IOException {
        long total = 0;
        try (OutputStream out = Files.newOutputStream(part,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                java.nio.file.StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new KidsnoteApiException("Image download exceeds the configured size limit");
                }
                out.write(buffer, 0, read);
            }
        }
    }

    private HttpResponse<String> sendApi(HttpRequest request) {
        try {
            return apiClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            // H-5: restore the flag and abort immediately.
            Thread.currentThread().interrupt();
            throw new BatchInterruptedException();
        } catch (IOException e) {
            // Do NOT propagate the cause: HttpClient IOExceptions can embed the request URI.
            throw new KidsnoteApiException("Kidsnote API request failed (network error)");
        }
    }

    /**
     * Session-expiry detector (SPEC.md 3.1): redirect statuses, 401/403, or an
     * HTML content type instead of JSON all mean the session is gone. Never
     * followed, never retried automatically.
     */
    private static void ensureSessionAlive(HttpResponse<String> response) {
        int status = response.statusCode();
        if (SESSION_EXPIRED_STATUSES.contains(status)) {
            throw new SessionExpiredException();
        }
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        if (contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
            throw new SessionExpiredException();
        }
    }

    /**
     * Extracts the {@code sessionid} value from raw {@code Set-Cookie} header
     * values without storing it anywhere. Low-2 (RFC 6265): only the FIRST
     * {@code cookie-pair} of each header is inspected ({@code split(";", 2)}),
     * so attributes like {@code Path=/} or {@code Max-Age=0} can never be
     * mistaken for the cookie value; the name must be {@code sessionid}
     * (case-insensitive) and the trimmed value (surrounding quotes removed)
     * must be non-empty.
     */
    private static String parseSessionIdFromSetCookie(List<String> setCookieHeaders) {
        if (setCookieHeaders == null) {
            return null;
        }
        for (String header : setCookieHeaders) {
            if (header == null) {
                continue;
            }
            String firstPair = header.split(";", 2)[0];
            int eq = firstPair.indexOf('=');
            if (eq < 0) {
                continue;
            }
            String name = firstPair.substring(0, eq).trim();
            if (!"sessionid".equalsIgnoreCase(name)) {
                continue;
            }
            String value = firstPair.substring(eq + 1).trim();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            }
            if (!value.isEmpty()) {
                return value;
            }
        }
        return null;
    }

    private JsonNode parseJson(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            throw new KidsnoteApiException("Kidsnote API returned malformed JSON");
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child == null || child.isNull() ? null : child.asText();
    }

    /**
     * Parses a feed entry timestamp: ISO offset date-time first, then a bare
     * ISO instant, and finally a plain date ({@code yyyy-MM-dd}, e.g. the
     * {@code date_written} field) interpreted as the start of that day in
     * Asia/Seoul (the kidsnote service timezone).
     */
    private static Instant parseInstant(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (RuntimeException e) {
            try {
                return Instant.parse(text);
            } catch (RuntimeException e2) {
                try {
                    return LocalDate.parse(text).atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant();
                } catch (RuntimeException e3) {
                    return null;
                }
            }
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            if (in != null) {
                in.close();
            }
        } catch (IOException ignored) {
            // best effort
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // best effort
        }
    }
}
