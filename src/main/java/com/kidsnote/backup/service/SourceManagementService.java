package com.kidsnote.backup.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.kidsnote.backup.client.KidsnoteApiClient;
import com.kidsnote.backup.client.KidsnoteApiException;
import com.kidsnote.backup.client.KidsnoteChildInfo;
import com.kidsnote.backup.client.KidsnoteLoginChildren;
import com.kidsnote.backup.client.KidsnoteSession;
import com.kidsnote.backup.client.SessionExpiredException;
import com.kidsnote.backup.config.BackupProperties;
import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.domain.SourceStatus;
import com.kidsnote.backup.repository.CollectedPhotoRepository;
import com.kidsnote.backup.repository.DeliveryJobRepository;
import com.kidsnote.backup.repository.DeliveryTargetRepository;
import com.kidsnote.backup.repository.KidsnoteSourceRepository;
import com.kidsnote.backup.repository.SubscriptionRepository;
import com.kidsnote.backup.util.CryptoContexts;
import com.kidsnote.backup.util.CryptoException;
import com.kidsnote.backup.util.CryptoService;
import com.kidsnote.backup.web.ApiException;

/**
 * Kidsnote source management for the logged-in user (Phase 4 REST API).
 *
 * <p>ZERO-CREDENTIAL (AGENTS.md 1.1): the kidsnote username/password from the
 * request DTO are used ONLY for the single in-memory
 * {@link KidsnoteApiClient#login(String, String)} call; afterwards the local
 * references go out of scope and only the AES-256-GCM encrypted
 * {@code child_id}/{@code session_id} are persisted. Nothing is logged,
 * cached or embedded in exceptions.</p>
 *
 * <p>IDOR defense: every mutation first loads the row and verifies
 * {@code owner_user_id == currentUserId} (404 when absent, 403 when owned by
 * someone else).</p>
 */
@Service
public class SourceManagementService {

    private static final Logger log = LoggerFactory.getLogger(SourceManagementService.class);

    private final KidsnoteSourceRepository sourceRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final CollectedPhotoRepository photoRepository;
    private final DeliveryJobRepository jobRepository;
    private final KidsnoteApiClient kidsnoteApiClient;
    private final CryptoService cryptoService;
    private final TransactionTemplate transactionTemplate;
    private final BackupProperties backupProperties;
    private final Clock clock;
    private final DeliveryTargetRepository targetRepository;
    private final BackupBatchService batchService;

    /** Last time a user-triggered manual backup actually STARTED, per source. */
    private final ConcurrentHashMap<Long, Instant> lastManualTriggerBySource = new ConcurrentHashMap<>();
    /** Guards the cooldown check + batch trigger + timestamp record as one atomic step. */
    private final Object manualTriggerLock = new Object();

    /** TTL of a multi-child preview token (5 minutes). */
    private static final long PREVIEW_TOKEN_TTL_SECONDS = 300;
    /** Hard cap of in-memory preview entries (1GB RAM protection, AGENTS.md 1.3). */
    private static final int MAX_PREVIEW_ENTRIES = 200;
    /** Max length of a user-given source label. */
    private static final int MAX_LABEL_LENGTH = 60;

    /**
     * In-memory, one-time preview tokens for the multi-child linking flow.
     * Key: opaque {@code previewToken}; value: owner-bound pending link.
     *
     * <p>SECURITY (AGENTS.md 1.1): the kidsnote {@code sessionId} is stored ONLY
     * as an AES-256-GCM ciphertext ({@code CryptoContexts.encrypt}); the token is
     * a {@link SecureRandom} 32-byte Base64URL value strictly bound to
     * {@code ownerUserId}; entries expire after 5 minutes and are consumed
     * (removed) exactly once on a successful link.</p>
     */
    private final ConcurrentHashMap<String, PendingChildLink> previewCache = new ConcurrentHashMap<>();
    private final SecureRandom previewTokenRandom = new SecureRandom();

    /** One pending multi-child link: owner-bound, encrypted session, allowed children, expiry. */
    public record PendingChildLink(long ownerUserId, String encryptedSessionId,
            List<KidsnoteChildInfo> children, Instant expiresAt) {
    }

    /** Result of {@link #previewChildren}: the one-time token plus the child list. */
    public record PreviewChildrenResult(String previewToken, List<KidsnoteChildInfo> children) {
    }

    /** One child selection handed to {@link #linkChildren}. */
    public record ChildLinkSelection(String childId, String label) {
    }

    public SourceManagementService(
            KidsnoteSourceRepository sourceRepository,
            SubscriptionRepository subscriptionRepository,
            CollectedPhotoRepository photoRepository,
            DeliveryJobRepository jobRepository,
            KidsnoteApiClient kidsnoteApiClient,
            CryptoService cryptoService,
            TransactionTemplate transactionTemplate,
            BackupProperties backupProperties,
            Clock clock,
            DeliveryTargetRepository targetRepository,
            BackupBatchService batchService) {
        this.sourceRepository = sourceRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.photoRepository = photoRepository;
        this.jobRepository = jobRepository;
        this.kidsnoteApiClient = kidsnoteApiClient;
        this.cryptoService = cryptoService;
        this.transactionTemplate = transactionTemplate;
        this.backupProperties = backupProperties;
        this.clock = clock;
        this.targetRepository = targetRepository;
        this.batchService = batchService;
    }

    /**
     * User self-service manual backup of ONE owned source.
     *
     * <p>Checks, in order: ownership (404 {@code SOURCE_NOT_FOUND} / 403
     * {@code SOURCE_NOT_OWNED}), {@code ACTIVE} status (409
     * {@code SOURCE_NOT_ACTIVE}), at least one enabled subscribed target (400
     * {@code NO_ENABLED_TARGETS}) and the per-source cooldown (429
     * {@code BACKUP_COOLDOWN}). The run shares the global batch lock; when a
     * batch is already running the request answers 409
     * {@code BATCH_ALREADY_RUNNING} WITHOUT consuming the cooldown — the
     * timestamp is recorded only once the run was actually started.</p>
     */
    public void triggerManualBackup(long ownerUserId, long sourceId, Instant sinceInclusive) {
        KidsnoteSource source = requireOwnedSource(sourceId, ownerUserId);
        if (source.status() != SourceStatus.ACTIVE) {
            throw ApiException.conflict("SOURCE_NOT_ACTIVE", "활성 상태인 연동만 수동 백업을 실행할 수 있습니다");
        }
        if (targetRepository.findEnabledBySourceId(sourceId).isEmpty()) {
            throw ApiException.badRequest("NO_ENABLED_TARGETS",
                    "연결된 백업 채널이 없습니다. 먼저 백업 채널과 구독을 연결해 주세요");
        }
        long cooldownSeconds = backupProperties.getManualSourceBackupCooldownSeconds();
        synchronized (manualTriggerLock) {
            Instant now = clock.instant();
            Instant last = lastManualTriggerBySource.get(sourceId);
            if (cooldownSeconds > 0 && last != null && now.isBefore(last.plusSeconds(cooldownSeconds))) {
                throw ApiException.tooManyRequests("BACKUP_COOLDOWN",
                        "최근에 수동 백업을 실행했습니다. 잠시 후 다시 시도해 주세요");
            }
            if (!batchService.triggerManualSourceRunAsync(sourceId, sinceInclusive)) {
                throw ApiException.conflict("BATCH_ALREADY_RUNNING", "A batch run is already in progress");
            }
            lastManualTriggerBySource.put(sourceId, now);
        }
    }

    public List<KidsnoteSource> listSources(long ownerUserId) {
        return sourceRepository.findByOwnerUserId(ownerUserId);
    }

    /**
     * Creates a source: one in-memory kidsnote login, then only the encrypted
     * session material is stored with status {@code ACTIVE}.
     */
    public KidsnoteSource createSource(long ownerUserId, String label, String kidsnoteUsername,
            String kidsnotePassword) {
        KidsnoteSession session = loginOnce(kidsnoteUsername, kidsnotePassword);
        // Zero-credential: kidsnoteUsername/kidsnotePassword are NOT referenced past this
        // point; only the encrypted session/child ids reach the repository.
        String encryptedChildId = CryptoContexts.encrypt(cryptoService, session.childId());
        String encryptedSessionId = CryptoContexts.encrypt(cryptoService, session.sessionId());
        return sourceRepository.insert(new KidsnoteSource(
                0, ownerUserId, label, encryptedChildId, encryptedSessionId,
                SourceStatus.ACTIVE, clock.instant(), null));
    }

    /**
     * Multi-child linking step 1: one in-memory kidsnote login, then cache the
     * (encrypted) session behind a fresh one-time {@code previewToken} bound to
     * {@code ownerUserId} and return the linked children. The kidsnote
     * credentials never leave this method's scope (AGENTS.md 1.1); the session
     * id is stored only as AES-256-GCM ciphertext.
     */
    public PreviewChildrenResult previewChildren(long ownerUserId, String kidsnoteUsername,
            String kidsnotePassword) {
        KidsnoteLoginChildren login = loginWithChildrenOnce(kidsnoteUsername, kidsnotePassword);
        // Zero-credential: kidsnoteUsername/kidsnotePassword are NOT referenced past this
        // point; only the encrypted session id reaches the cache.
        Instant now = clock.instant();
        evictExpiredPreviewEntries(now);
        String encryptedSessionId = CryptoContexts.encrypt(cryptoService, login.sessionId());
        String previewToken = newPreviewToken();
        previewCache.put(previewToken,
                new PendingChildLink(ownerUserId, encryptedSessionId, login.children(),
                        now.plusSeconds(PREVIEW_TOKEN_TTL_SECONDS)));
        return new PreviewChildrenResult(previewToken, login.children());
    }

    /**
     * Multi-child linking step 2: validates the one-time {@code previewToken}
     * atomically ({@link ConcurrentHashMap#compute}) — unknown, expired or
     * foreign-owner tokens all answer 400 {@code INVALID_PREVIEW_TOKEN} without
     * revealing whether the token exists — and that every selected childId is
     * part of the previewed list (400 {@code INVALID_CHILD_SELECTION}, token NOT
     * consumed). Only on full validation is the token removed in the same atomic
     * step (one-time use). Each selected child is then inserted as its own
     * {@code kidsnote_sources} row with a freshly encrypted (new IV) child id and
     * session id.
     */
    public List<KidsnoteSource> linkChildren(long ownerUserId, String previewToken,
            List<ChildLinkSelection> selections) {
        if (previewToken == null || previewToken.isBlank()) {
            throw ApiException.badRequest("INVALID_PREVIEW_TOKEN",
                    "자녀 조회 세션이 만료되었거나 올바르지 않습니다. 다시 조회해 주세요");
        }
        AtomicReference<PendingChildLink> consumedEntry = new AtomicReference<>();
        AtomicReference<List<ChildLinkSelection>> consumedSelections = new AtomicReference<>();
        previewCache.compute(previewToken, (token, entry) -> {
            if (entry == null || entry.ownerUserId() != ownerUserId
                    || !entry.expiresAt().isAfter(clock.instant())) {
                // Same error for unknown / expired / foreign-owner tokens: existence
                // is never revealed (owner binding, AGENTS.md 1.1).
                throw ApiException.badRequest("INVALID_PREVIEW_TOKEN",
                        "자녀 조회 세션이 만료되었거나 올바르지 않습니다. 다시 조회해 주세요");
            }
            LinkedHashMap<String, ChildLinkSelection> deduped = new LinkedHashMap<>();
            if (selections != null) {
                for (ChildLinkSelection selection : selections) {
                    if (selection != null && selection.childId() != null && !selection.childId().isBlank()) {
                        deduped.putIfAbsent(selection.childId(), selection);
                    }
                }
            }
            if (deduped.isEmpty()) {
                throw ApiException.badRequest("INVALID_CHILD_SELECTION", "선택한 자녀 정보가 올바르지 않습니다");
            }
            Set<String> allowed = new HashSet<>();
            for (KidsnoteChildInfo child : entry.children()) {
                allowed.add(child.childId());
            }
            for (String childId : deduped.keySet()) {
                if (!allowed.contains(childId)) {
                    // Validation failure: the exception aborts compute() BEFORE the
                    // remapping is applied, so the token is NOT consumed here.
                    throw ApiException.badRequest("INVALID_CHILD_SELECTION", "선택한 자녀 정보가 올바르지 않습니다");
                }
            }
            consumedEntry.set(entry);
            consumedSelections.set(List.copyOf(deduped.values()));
            return null; // one-time use: remove the token atomically with the validation
        });
        PendingChildLink entry = consumedEntry.get();
        List<ChildLinkSelection> selected = consumedSelections.get();
        // Decrypt the session ONCE into a local variable; it never leaves this scope.
        String sessionId = CryptoContexts.decrypt(cryptoService, entry.encryptedSessionId());
        Map<String, KidsnoteChildInfo> byChildId = new LinkedHashMap<>();
        for (KidsnoteChildInfo child : entry.children()) {
            byChildId.put(child.childId(), child);
        }
        Instant now = clock.instant();
        List<KidsnoteSource> created = new ArrayList<>();
        for (ChildLinkSelection selection : selected) {
            KidsnoteChildInfo child = byChildId.get(selection.childId());
            String label = resolveChildLabel(selection.label(), child);
            String encryptedChildId = CryptoContexts.encrypt(cryptoService, child.childId());
            // Fresh IV per row: encrypt the session id again for every inserted source.
            String encryptedSessionId = CryptoContexts.encrypt(cryptoService, sessionId);
            created.add(sourceRepository.insert(new KidsnoteSource(
                    0, ownerUserId, label, encryptedChildId, encryptedSessionId,
                    SourceStatus.ACTIVE, now, null)));
        }
        return created;
    }

    /**
     * Re-authenticates an owned source and reactivates it with the fresh
     * encrypted session. For multi-child accounts, preserves the source's
     * existing {@code child_id} when it is still present in the account's
     * children list so re-authenticating a 2nd child never overwrites it with
     * child #1.
     */
    public KidsnoteSource reauthenticate(long ownerUserId, long sourceId, String kidsnoteUsername,
            String kidsnotePassword) {
        KidsnoteSource existing = requireOwnedSource(sourceId, ownerUserId);
        KidsnoteLoginChildren loginChildren = loginWithChildrenOnce(kidsnoteUsername, kidsnotePassword);
        String resolvedChildId;
        String resolvedSessionId;
        if (loginChildren != null && loginChildren.children() != null && !loginChildren.children().isEmpty()) {
            resolvedSessionId = loginChildren.sessionId();
            resolvedChildId = loginChildren.children().get(0).childId();
            try {
                String currentChildId = CryptoContexts.decrypt(cryptoService, existing.encryptedChildId());
                boolean stillLinked = loginChildren.children().stream()
                        .anyMatch(c -> currentChildId.equals(c.childId()));
                if (stillLinked) {
                    resolvedChildId = currentChildId;
                }
            } catch (CryptoException ignored) {
                // Unreadable ciphertext: fall back to the first linked child.
            }
        } else {
            KidsnoteSession session = loginOnce(kidsnoteUsername, kidsnotePassword);
            resolvedChildId = session.childId();
            resolvedSessionId = session.sessionId();
        }
        String encryptedChildId = CryptoContexts.encrypt(cryptoService, resolvedChildId);
        String encryptedSessionId = CryptoContexts.encrypt(cryptoService, resolvedSessionId);
        sourceRepository.updateEncryptedSessionAndActivate(sourceId, encryptedChildId, encryptedSessionId,
                clock.instant());
        return sourceRepository.findById(sourceId)
                .orElseThrow(() -> ApiException.notFound("SOURCE_NOT_FOUND", "The source does not exist"));
    }

    /**
     * PATCH status. Only {@code ACTIVE}/{@code PAUSED} are accepted. An
     * {@code EXPIRED} source can NOT change state at all via this endpoint
     * (neither to {@code ACTIVE} nor to {@code PAUSED}) — it must go through
     * {@code /reauth}; this is enforced atomically by
     * {@link KidsnoteSourceRepository#updateStatusIfNotExpired}, whose
     * conditional WHERE also closes the TOCTOU race with the batch threads.
     */
    public KidsnoteSource updateStatus(long ownerUserId, long sourceId, String requestedStatus) {
        requireOwnedSource(sourceId, ownerUserId);
        SourceStatus target;
        try {
            target = SourceStatus.valueOf(requestedStatus);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_STATUS", "The status must be ACTIVE or PAUSED");
        }
        if (target != SourceStatus.ACTIVE && target != SourceStatus.PAUSED) {
            throw ApiException.badRequest("INVALID_STATUS", "The status must be ACTIVE or PAUSED");
        }
        int updated = sourceRepository.updateStatusIfNotExpired(sourceId, target);
        if (updated == 0) {
            // 0 rows = source missing (already excluded above) or currently EXPIRED.
            throw ApiException.conflict("SOURCE_EXPIRED",
                    "Re-authentication is required before an expired source can change state");
        }
        return sourceRepository.findById(sourceId)
                .orElseThrow(() -> ApiException.notFound("SOURCE_NOT_FOUND", "The source does not exist"));
    }

    /**
     * Deletes an owned source in ONE transaction: delivery jobs of its photos,
     * its collected photos, its subscriptions and finally the source row
     * (FK order). Staging files are removed best-effort after commit.
     */
    public void deleteSource(long ownerUserId, long sourceId) {
        requireOwnedSource(sourceId, ownerUserId);
        List<String> stagingPaths = transactionTemplate.execute(status -> {
            List<String> paths = photoRepository.findStagingPathsBySourceId(sourceId);
            jobRepository.deleteBySourceId(sourceId);
            photoRepository.deleteBySourceId(sourceId);
            subscriptionRepository.deleteBySourceId(sourceId);
            int deleted = sourceRepository.deleteById(sourceId);
            if (deleted == 0) {
                throw ApiException.notFound("SOURCE_NOT_FOUND", "The source does not exist");
            }
            return paths;
        });
        deleteStagingFilesBestEffort(stagingPaths);
    }

    private KidsnoteSource requireOwnedSource(long sourceId, long ownerUserId) {
        KidsnoteSource source = sourceRepository.findById(sourceId)
                .orElseThrow(() -> ApiException.notFound("SOURCE_NOT_FOUND", "The source does not exist"));
        if (source.ownerUserId() != ownerUserId) {
            throw ApiException.forbidden("SOURCE_NOT_OWNED", "The source does not belong to the current user");
        }
        return source;
    }

    /**
     * Single in-memory kidsnote login. Credentials never leave this method's
     * scope; failures raise static, non-sensitive API errors.
     */
    private KidsnoteSession loginOnce(String kidsnoteUsername, String kidsnotePassword) {
        try {
            return kidsnoteApiClient.login(kidsnoteUsername, kidsnotePassword);
        } catch (SessionExpiredException e) {
            throw ApiException.unauthorized("KIDSNOTE_AUTH_FAILED",
                    "Kidsnote authentication failed; check the kidsnote account and try again");
        } catch (KidsnoteApiException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "KIDSNOTE_UNAVAILABLE",
                    "Kidsnote could not be reached; try again later");
        }
    }

    /**
     * Single in-memory kidsnote login that resolves ALL linked children. Same
     * static, non-sensitive error mapping as {@link #loginOnce}: session expiry
     * -> 401 {@code KIDSNOTE_AUTH_FAILED}, transport/protocol -> 502
     * {@code KIDSNOTE_UNAVAILABLE}. Credentials never leave this scope.
     */
    private KidsnoteLoginChildren loginWithChildrenOnce(String kidsnoteUsername, String kidsnotePassword) {
        try {
            return kidsnoteApiClient.loginWithChildren(kidsnoteUsername, kidsnotePassword);
        } catch (SessionExpiredException e) {
            throw ApiException.unauthorized("KIDSNOTE_AUTH_FAILED",
                    "Kidsnote authentication failed; check the kidsnote account and try again");
        } catch (KidsnoteApiException e) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "KIDSNOTE_UNAVAILABLE",
                    "Kidsnote could not be reached; try again later");
        }
    }

    /**
     * Preview-cache housekeeping: drop expired entries, then — while the cache
     * would exceed the {@value #MAX_PREVIEW_ENTRIES} cap — evict the oldest
     * entry (by expiry, which is insertion order for the uniform TTL).
     */
    private void evictExpiredPreviewEntries(Instant now) {
        previewCache.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
        while (previewCache.size() >= MAX_PREVIEW_ENTRIES) {
            Map.Entry<String, PendingChildLink> oldest = null;
            for (Map.Entry<String, PendingChildLink> e : previewCache.entrySet()) {
                if (oldest == null || e.getValue().expiresAt().isBefore(oldest.getValue().expiresAt())) {
                    oldest = e;
                }
            }
            if (oldest == null || !previewCache.remove(oldest.getKey(), oldest.getValue())) {
                return; // concurrent modification — the next call cleans up again
            }
        }
    }

    /** {@link SecureRandom} 32-byte Base64URL (no padding) preview token. */
    private String newPreviewToken() {
        byte[] bytes = new byte[32];
        previewTokenRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Label for a linked child: the user-given label (trimmed, max 60 chars)
     * when non-blank, else the child's name, else the fallback "우리 아이".
     */
    private static String resolveChildLabel(String requested, KidsnoteChildInfo child) {
        if (requested != null && !requested.isBlank()) {
            String trimmed = requested.trim();
            return trimmed.length() > MAX_LABEL_LENGTH ? trimmed.substring(0, MAX_LABEL_LENGTH) : trimmed;
        }
        if (child != null && child.name() != null && !child.name().isBlank()) {
            return child.name();
        }
        return "우리 아이";
    }

    private void deleteStagingFilesBestEffort(List<String> stagingPaths) {
        // L-5: only delete files that really live under the configured staging dir.
        Path stagingBase = backupProperties.getStagingDir().toAbsolutePath().normalize();
        for (String stagingPath : stagingPaths) {
            try {
                Path file = Paths.get(stagingPath).toAbsolutePath().normalize();
                if (!file.startsWith(stagingBase)) {
                    log.warn("Skipping staging path outside the staging dir of a deleted source");
                    continue;
                }
                Files.deleteIfExists(file);
            } catch (Exception e) {
                // Never fail the API call because one staging file could not be removed;
                // the 14-day forced cleanup (SPEC.md 5.3) is the safety net. Log the
                // exception class only — messages can embed file contents/paths.
                log.warn("Could not delete a staging file of a deleted source ({})", e.getClass().getSimpleName());
            }
        }
    }
}
