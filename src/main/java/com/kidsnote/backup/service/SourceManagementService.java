package com.kidsnote.backup.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.kidsnote.backup.client.KidsnoteApiClient;
import com.kidsnote.backup.client.KidsnoteApiException;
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

    /** Re-authenticates an owned source and reactivates it with the fresh encrypted session. */
    public KidsnoteSource reauthenticate(long ownerUserId, long sourceId, String kidsnoteUsername,
            String kidsnotePassword) {
        requireOwnedSource(sourceId, ownerUserId);
        KidsnoteSession session = loginOnce(kidsnoteUsername, kidsnotePassword);
        String encryptedChildId = CryptoContexts.encrypt(cryptoService, session.childId());
        String encryptedSessionId = CryptoContexts.encrypt(cryptoService, session.sessionId());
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
