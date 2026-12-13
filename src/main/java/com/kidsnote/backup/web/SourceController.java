package com.kidsnote.backup.web;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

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
import com.kidsnote.backup.service.SourceManagementService.ChildLinkSelection;
import com.kidsnote.backup.service.SourceManagementService.PreviewChildrenResult;
import com.kidsnote.backup.web.dto.BatchRunRequest;
import com.kidsnote.backup.web.dto.LinkChildrenRequest;
import com.kidsnote.backup.web.dto.PreviewChildrenRequest;
import com.kidsnote.backup.web.dto.PreviewChildrenResponse;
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

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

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

    /**
     * Multi-child linking step 1: one in-memory kidsnote login, returns the
     * linked children behind a one-time, owner-bound {@code previewToken}.
     * The kidsnote {@code sessionid} is NEVER part of the response
     * (AGENTS.md 1.1); the credentials are never stored.
     */
    @PostMapping("/preview-children")
    public PreviewChildrenResponse previewChildren(@Valid @RequestBody PreviewChildrenRequest request) {
        PreviewChildrenResult result = sourceService.previewChildren(SecurityUtils.currentUser().getUserId(),
                request.kidsnoteUsername(), request.kidsnotePassword());
        List<PreviewChildrenResponse.ChildOption> children = result.children().stream()
                .map(c -> new PreviewChildrenResponse.ChildOption(c.childId(), c.name(), c.centerName(), c.className()))
                .toList();
        return new PreviewChildrenResponse(result.previewToken(), children);
    }

    /**
     * Multi-child linking step 2: consumes the one-time {@code previewToken}
     * (400 {@code INVALID_PREVIEW_TOKEN} when unknown/expired/foreign-owner,
     * 400 {@code INVALID_CHILD_SELECTION} for children outside the preview)
     * and creates one source per selected child (201). Only encrypted
     * child/session ids are persisted.
     */
    @PostMapping("/link-children")
    public ResponseEntity<List<SourceResponse>> linkChildren(@Valid @RequestBody LinkChildrenRequest request) {
        List<KidsnoteSource> created = sourceService.linkChildren(SecurityUtils.currentUser().getUserId(),
                request.previewToken(),
                request.children().stream()
                        .map(s -> new ChildLinkSelection(s.childId(), s.label()))
                        .toList());
        return ResponseEntity.status(HttpStatus.CREATED).body(created.stream()
                .map(SourceResponse::of)
                .toList());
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

    /**
     * User self-service manual backup of ONE owned {@code ACTIVE} source.
     * ASYNCHRONOUS: answers {@code 202 Accepted} once the run was handed to
     * the shared single batch thread. The body is optional; a non-blank
     * {@code sinceDate} ({@code YYYY-MM-DD}) is interpreted as the start of
     * that day in {@code Asia/Seoul} (KST), exactly like the admin batch run.
     */
    @PostMapping("/{sourceId}/backup")
    public ResponseEntity<Map<String, String>> backup(@PathVariable long sourceId,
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
            sinceInclusive = sinceDate.atStartOfDay(KST).toInstant();
        }
        sourceService.triggerManualBackup(SecurityUtils.currentUser().getUserId(), sourceId, sinceInclusive);
        return ResponseEntity.accepted().body(Map.of("status", "ACCEPTED"));
    }
}
