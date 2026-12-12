package com.kidsnote.backup.web;

import java.util.List;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.kidsnote.backup.domain.KidsnoteSource;
import com.kidsnote.backup.security.SecurityUtils;
import com.kidsnote.backup.service.SourceManagementService;
import com.kidsnote.backup.web.dto.SourceCredentialsRequest;
import com.kidsnote.backup.web.dto.SourceResponse;
import com.kidsnote.backup.web.dto.SourceStatusRequest;

/**
 * {@code /api/sources/**}: kidsnote 연동 관리. Zero-credential constraint
 * (AGENTS.md 1.1): request DTOs carry the kidsnote ID/PW only for the single
 * in-memory login call; responses never contain the encrypted child/session
 * ids. All mutations are ownership-checked (IDOR).
 */
@RestController
@RequestMapping("/api/sources")
public class SourceController {

    private final SourceManagementService sourceService;

    public SourceController(SourceManagementService sourceService) {
        this.sourceService = sourceService;
    }

    @GetMapping
    public List<SourceResponse> list() {
        return sourceService.listSources(SecurityUtils.currentUser().getUserId()).stream()
                .map(SourceResponse::of)
                .toList();
    }

    @PostMapping
    public ResponseEntity<SourceResponse> create(@Valid @RequestBody SourceCredentialsRequest request) {
        KidsnoteSource created = sourceService.createSource(SecurityUtils.currentUser().getUserId(),
                request.label(), request.kidsnoteUsername(), request.kidsnotePassword());
        return ResponseEntity.status(HttpStatus.CREATED).body(SourceResponse.of(created));
    }

    @PostMapping("/{sourceId}/reauth")
    public SourceResponse reauth(@PathVariable long sourceId,
            @Valid @RequestBody SourceCredentialsRequest.Reauth request) {
        KidsnoteSource updated = sourceService.reauthenticate(SecurityUtils.currentUser().getUserId(), sourceId,
                request.kidsnoteUsername(), request.kidsnotePassword());
        return SourceResponse.of(updated);
    }

    @PatchMapping("/{sourceId}/status")
    public SourceResponse updateStatus(@PathVariable long sourceId,
            @Valid @RequestBody SourceStatusRequest request) {
        KidsnoteSource updated = sourceService.updateStatus(SecurityUtils.currentUser().getUserId(), sourceId,
                request.status());
        return SourceResponse.of(updated);
    }

    @DeleteMapping("/{sourceId}")
    public ResponseEntity<Void> delete(@PathVariable long sourceId) {
        sourceService.deleteSource(SecurityUtils.currentUser().getUserId(), sourceId);
        return ResponseEntity.noContent().build();
    }
}
