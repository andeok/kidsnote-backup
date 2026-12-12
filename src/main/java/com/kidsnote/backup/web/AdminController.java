package com.kidsnote.backup.web;

import java.time.Clock;
import java.util.List;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.kidsnote.backup.domain.InviteCode;
import com.kidsnote.backup.security.SecurityUtils;
import com.kidsnote.backup.service.BackupBatchService;
import com.kidsnote.backup.service.BatchRunSummary;
import com.kidsnote.backup.service.InviteCodeService;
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

    /** Lists issued invite codes with the stored code masked (front/back 4 chars only). */
    @GetMapping("/invite-codes")
    public List<InviteCodeResponse> listInviteCodes() {
        java.time.Instant now = clock.instant();
        return inviteCodeService.listInviteCodes().stream()
                .map(code -> InviteCodeResponse.masked(code.code(), code.usedBy(), code.expiresAt(), code.createdAt(), now))
                .toList();
    }

    /**
     * Manual batch trigger (H-5): ASYNCHRONOUS — the request thread only grabs
     * the running-lock and returns {@code 202 Accepted} immediately; the batch
     * itself executes on a single background thread (no Tomcat thread is held,
     * no reverse-proxy 504). When a batch is already running the lock is not
     * acquired and this endpoint answers {@code 409 Conflict}.
     */
    @PostMapping("/batch/run")
    public ResponseEntity<BatchTriggerResponse> runBatch() {
        if (!backupBatchService.triggerManualRunAsync()) {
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
                        summary.collection().sourcesExpired()),
                new BatchRunResponse.DeliveryCounters(
                        summary.delivery().processed(), summary.delivery().succeeded(), summary.delivery().failed(),
                        summary.delivery().skippedShortCircuited()),
                new BatchRunResponse.CleanupCounters(
                        summary.cleanup().stagingFilesDeleted(), summary.cleanup().photosForceExpired()));
    }
}
