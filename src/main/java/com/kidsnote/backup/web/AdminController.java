package com.kidsnote.backup.web;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.kidsnote.backup.domain.InviteCode;
import com.kidsnote.backup.repository.InviteCodeRepository.InviteCodeRow;
import com.kidsnote.backup.security.SecurityUtils;
import com.kidsnote.backup.service.BackupBatchService;
import com.kidsnote.backup.service.BatchRunSummary;
import com.kidsnote.backup.service.InviteCodeService;
import com.kidsnote.backup.web.dto.BatchRunRequest;
import com.kidsnote.backup.web.dto.InviteCodeCreateRequest;
import com.kidsnote.backup.web.dto.MiscResponses.BatchRunResponse;
import com.kidsnote.backup.web.dto.MiscResponses.BatchStatusResponse;
import com.kidsnote.backup.web.dto.MiscResponses.BatchTriggerResponse;
import com.kidsnote.backup.web.dto.MiscResponses.InviteCodeCreatedResponse;
import com.kidsnote.backup.web.dto.MiscResponses.InviteCodeResponse;

/**
 * {@code /api/admin/**} — restricted to {@code ROLE_ADMIN} by the security
 * filter chain. Invite-code management and the manual batch trigger.
 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final InviteCodeService inviteCodeService;
    private final BackupBatchService backupBatchService;
    private final Clock clock;

    public AdminController(InviteCodeService inviteCodeService, BackupBatchService backupBatchService, Clock clock) {
        this.inviteCodeService = inviteCodeService;
        this.backupBatchService = backupBatchService;
        this.clock = clock;
    }

    /** Issues a high-entropy invite code; the plaintext code is returned exactly once. */
    @PostMapping("/invite-codes")
    public ResponseEntity<InviteCodeCreatedResponse> createInviteCode(
            @Valid @RequestBody(required = false) InviteCodeCreateRequest request) {
        Integer expiresInHours = request == null ? null : request.expiresInHours();
        InviteCode created = inviteCodeService.createInviteCode(SecurityUtils.currentUser().getUserId(), expiresInHours);
        return ResponseEntity.status(HttpStatus.CREATED).body(new InviteCodeCreatedResponse(
                created.code(),
                created.expiresAt() == null ? null : created.expiresAt().toString(),
                created.createdAt() == null ? null : created.createdAt().toString()));
    }

    /**
     * Lists issued invite codes with the stored code masked (front/back 4 chars
     * only) and the opaque rowid {@code id} for admin delete operations. The
     * plaintext code is NEVER included (AGENTS.md 1.1) — it was returned exactly
     * once by {@code POST /api/admin/invite-codes}.
     */
    @GetMapping("/invite-codes")
    public List<InviteCodeResponse> listInviteCodes() {
        java.time.Instant now = clock.instant();
        return inviteCodeService.listInviteCodesWithId().stream()
                .map((InviteCodeRow row) -> {
                    InviteCode code = row.inviteCode();
                    return InviteCodeResponse.masked(
                            row.id(), code.code(), code.usedBy(), code.expiresAt(), code.createdAt(), now);
                })
                .toList();
    }

    /**
     * Revokes (deletes) an unused invite code by its opaque id.
     * Answers {@code 204 No Content} on success, {@code 404 INVITE_CODE_NOT_FOUND}
     * for unknown ids and {@code 409 INVITE_CODE_ALREADY_USED} for consumed codes.
     * ROLE_ADMIN + CSRF protection are applied by the security filter chain.
     */
    @DeleteMapping("/invite-codes/{id}")
    public ResponseEntity<Void> deleteInviteCode(@PathVariable long id) {
        inviteCodeService.deleteUnusedInviteCode(id);
        return ResponseEntity.noContent().build();
    }

    /**
     * Manual batch trigger (H-5): ASYNCHRONOUS — the request thread only grabs
     * the running-lock and returns {@code 202 Accepted} immediately; the batch
     * itself executes on a single background thread (no Tomcat thread is held,
     * no reverse-proxy 504). When a batch is already running the lock is not
     * acquired and this endpoint answers {@code 409 Conflict}.
     *
     * <p>The body is OPTIONAL (backward compatible): a missing body or a
     * null/blank {@code sinceDate} triggers the legacy incremental run. A
     * non-blank {@code sinceDate} must be an ISO {@code YYYY-MM-DD} date and is
     * interpreted as the start of that day in {@code Asia/Seoul} (KST); the
     * batch then backfills every report/album entry taken at or after that
     * instant. An unparseable value answers {@code 400 INVALID_SINCE_DATE}.</p>
     */
    @PostMapping("/batch/run")
    public ResponseEntity<BatchTriggerResponse> runBatch(
            @RequestBody(required = false) BatchRunRequest request) {
        Instant sinceInclusive = null;
        if (request != null && request.sinceDate() != null && !request.sinceDate().isBlank()) {
            LocalDate sinceDate;
            try {
                sinceDate = LocalDate.parse(request.sinceDate().trim());
            } catch (DateTimeParseException e) {
                // Static message (AGENTS.md 1.1): the rejected value is never echoed.
                throw ApiException.badRequest("INVALID_SINCE_DATE", "수집 시작일은 YYYY-MM-DD 형식이어야 합니다");
            }
            sinceInclusive = sinceDate.atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant();
        }
        if (!backupBatchService.triggerManualRunAsync(sinceInclusive)) {
            throw ApiException.conflict("BATCH_ALREADY_RUNNING", "A batch run is already in progress");
        }
        return ResponseEntity.accepted().body(new BatchTriggerResponse("STARTED"));
    }

    /** Current batch state: whether a run is in progress plus the last summary (if any). */
    @GetMapping("/batch/status")
    public BatchStatusResponse batchStatus() {
        BackupBatchService.BatchStatus status = backupBatchService.status();
        return new BatchStatusResponse(status.running(),
                status.lastSummary() == null ? null : toRunResponse(status.lastSummary()));
    }

    private static BatchRunResponse toRunResponse(BatchRunSummary summary) {
        return new BatchRunResponse(
                summary.executed(),
                summary.startedAt() == null ? null : summary.startedAt().toString(),
                summary.finishedAt() == null ? null : summary.finishedAt().toString(),
                new BatchRunResponse.CollectionCounters(
                        summary.collection().sourcesVisited(), summary.collection().photosCollected(),
                        summary.collection().sourcesExpired(), summary.collection().sourcesFailed()),
                new BatchRunResponse.DeliveryCounters(
                        summary.delivery().processed(), summary.delivery().succeeded(), summary.delivery().failed(),
                        summary.delivery().skippedShortCircuited()),
                new BatchRunResponse.CleanupCounters(
                        summary.cleanup().stagingFilesDeleted(), summary.cleanup().photosForceExpired()));
    }
}
