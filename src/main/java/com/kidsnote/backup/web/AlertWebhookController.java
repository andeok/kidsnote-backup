package com.kidsnote.backup.web;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.kidsnote.backup.security.SecurityUtils;
import com.kidsnote.backup.service.WebhookAlertService;
import com.kidsnote.backup.service.WebhookAlertService.AlertWebhookStatus;
import com.kidsnote.backup.service.WebhookAlertService.AlertWebhookTestResult;
import com.kidsnote.backup.web.dto.AlertWebhookDtos.AlertWebhookStatusResponse;
import com.kidsnote.backup.web.dto.AlertWebhookDtos.AlertWebhookTestResponse;
import com.kidsnote.backup.web.dto.AlertWebhookDtos.AlertWebhookUpdateRequest;

/**
 * {@code /api/me/alert-webhook/**}: per-user multi-messenger alert webhook
 * (Discord / Slack / Telegram / generic). Only the authenticated user's own
 * webhook is reachable — the user id always comes from
 * {@link SecurityUtils#currentUser()}, and the existing {@code /api/**}
 * authentication + CSRF rules apply automatically.
 *
 * <p>SECURITY: responses never contain the webhook URL (it embeds a token) —
 * only {@code configured} + {@code provider}; the URL is stored encrypted and
 * every save/dispatch passes the SSRF guard.</p>
 */
@RestController
@RequestMapping("/api/me/alert-webhook")
public class AlertWebhookController {

    private final WebhookAlertService webhookAlertService;

    public AlertWebhookController(WebhookAlertService webhookAlertService) {
        this.webhookAlertService = webhookAlertService;
    }

    /** Current alert webhook status (never the URL). */
    @GetMapping
    public AlertWebhookStatusResponse status() {
        return toResponse(webhookAlertService.getStatus(SecurityUtils.currentUser().getUserId()));
    }

    /** Saves a webhook URL (null/blank clears it) and returns the refreshed status. */
    @PutMapping
    public AlertWebhookStatusResponse update(@Valid @RequestBody AlertWebhookUpdateRequest request) {
        return toResponse(webhookAlertService.updateWebhookUrl(SecurityUtils.currentUser().getUserId(),
                request.webhookUrl()));
    }

    /** Sends a test alert through the configured webhook. */
    @PostMapping("/test")
    public AlertWebhookTestResponse test() {
        AlertWebhookTestResult result = webhookAlertService.sendTestAlert(SecurityUtils.currentUser().getUserId());
        return new AlertWebhookTestResponse(result.status(), result.provider());
    }

    private static AlertWebhookStatusResponse toResponse(AlertWebhookStatus status) {
        return new AlertWebhookStatusResponse(status.configured(), status.provider());
    }
}
