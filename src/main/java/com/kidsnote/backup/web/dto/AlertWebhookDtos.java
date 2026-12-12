package com.kidsnote.backup.web.dto;

import jakarta.validation.constraints.Size;

import com.kidsnote.backup.service.WebhookAlertService.AlertProvider;

/**
 * DTOs for {@code /api/me/alert-webhook/**}.
 *
 * <p>SECURITY (AGENTS.md 1.1): the webhook URL embeds a messenger token, so the
 * request DTO masks it in {@link Object#toString()} and NO response DTO ever
 * carries the URL — only {@code configured} + {@code provider}.</p>
 */
public final class AlertWebhookDtos {

    private AlertWebhookDtos() {
    }

    /**
     * {@code GET /api/me/alert-webhook} and {@code PUT /api/me/alert-webhook}
     * result. {@code provider} is {@code null} when no webhook is configured.
     */
    public record AlertWebhookStatusResponse(boolean configured, AlertProvider provider) {
    }

    /**
     * {@code PUT /api/me/alert-webhook} body. A null/blank {@code webhookUrl}
     * clears the webhook.
     */
    public record AlertWebhookUpdateRequest(@Size(max = 2048) String webhookUrl) {

        @Override
        public String toString() {
            return "AlertWebhookUpdateRequest[webhookUrl=***]";
        }
    }

    /** {@code POST /api/me/alert-webhook/test} result. */
    public record AlertWebhookTestResponse(String status, AlertProvider provider) {
    }
}
