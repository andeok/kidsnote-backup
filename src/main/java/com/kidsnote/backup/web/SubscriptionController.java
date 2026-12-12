package com.kidsnote.backup.web;

import java.util.List;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.kidsnote.backup.security.SecurityUtils;
import com.kidsnote.backup.service.SubscriptionService;
import com.kidsnote.backup.web.dto.MiscResponses.SubscriptionResponse;
import com.kidsnote.backup.web.dto.SubscriptionUpsertRequest;

/**
 * {@code /api/subscriptions/**}: source↔target mapping. An upsert requires
 * BOTH endpoints to be owned by the caller (IDOR defense in the service).
 */
@RestController
@RequestMapping("/api/subscriptions")
public class SubscriptionController {

    private final SubscriptionService subscriptionService;

    public SubscriptionController(SubscriptionService subscriptionService) {
        this.subscriptionService = subscriptionService;
    }

    @GetMapping
    public List<SubscriptionResponse> list() {
        return subscriptionService.listSubscriptions(SecurityUtils.currentUser().getUserId()).stream()
                .map(SubscriptionResponse::of)
                .toList();
    }

    @PutMapping
    public SubscriptionResponse upsert(@Valid @RequestBody SubscriptionUpsertRequest request) {
        return SubscriptionResponse.of(subscriptionService.upsert(SecurityUtils.currentUser().getUserId(),
                request.sourceId(), request.targetId(), request.enabled()));
    }
}
