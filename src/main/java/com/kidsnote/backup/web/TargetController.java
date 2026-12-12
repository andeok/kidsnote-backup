package com.kidsnote.backup.web;

import java.util.List;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.kidsnote.backup.domain.DeliveryTarget;
import com.kidsnote.backup.security.SecurityUtils;
import com.kidsnote.backup.service.TargetManagementService;
import com.kidsnote.backup.web.dto.TargetRequest;
import com.kidsnote.backup.web.dto.TargetResponse;

/**
 * {@code /api/targets/**}: backup channel management. Responses expose only a
 * non-sensitive config summary ({@code outboxSubDir} / {@code hasPat} /
 * {@code folderPath} / {@code hasCredentials}) — never the PAT, never the
 * OneDrive credentials, never {@code encryptedConfigJson} (AGENTS.md 1.1). All
 * mutations are ownership-checked (IDOR).
 */
@RestController
@RequestMapping("/api/targets")
public class TargetController {

    private final TargetManagementService targetService;

    public TargetController(TargetManagementService targetService) {
        this.targetService = targetService;
    }

    @GetMapping
    public List<TargetResponse> list() {
        long ownerUserId = SecurityUtils.currentUser().getUserId();
        return targetService.listTargets(ownerUserId).stream()
                .map(this::toResponse)
                .toList();
    }

    @PostMapping
    public ResponseEntity<TargetResponse> create(@Valid @RequestBody TargetRequest request) {
        DeliveryTarget created = targetService.createTarget(SecurityUtils.currentUser().getUserId(),
                request.label(), request.channelType(), request.sftpSubDir(), request.naverPat(),
                request.naverRootFolderId(), request.oneDriveClientId(), request.oneDriveClientSecret(),
                request.oneDriveRefreshToken(), request.oneDriveFolderPath());
        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(created));
    }

    @PutMapping("/{targetId}")
    public TargetResponse update(@PathVariable long targetId, @Valid @RequestBody TargetRequest request) {
        DeliveryTarget updated = targetService.updateTarget(SecurityUtils.currentUser().getUserId(), targetId,
                request.label(), request.channelType(), request.sftpSubDir(), request.naverPat(),
                request.naverRootFolderId(), request.oneDriveClientId(), request.oneDriveClientSecret(),
                request.oneDriveRefreshToken(), request.oneDriveFolderPath());
        return toResponse(updated);
    }

    @DeleteMapping("/{targetId}")
    public ResponseEntity<Void> delete(@PathVariable long targetId) {
        targetService.deleteTarget(SecurityUtils.currentUser().getUserId(), targetId);
        return ResponseEntity.noContent().build();
    }

    private TargetResponse toResponse(DeliveryTarget target) {
        TargetManagementService.TargetSummary summary = targetService.summarize(target);
        return TargetResponse.of(target, summary.outboxSubDir(), summary.hasPat(),
                summary.folderPath(), summary.hasCredentials());
    }
}
