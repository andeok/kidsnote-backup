package com.kidsnote.backup.web.dto;

import jakarta.validation.constraints.NotNull;

/**
 * {@code PUT /api/subscriptions} body. Both ids must reference resources
 * owned by the caller (IDOR check in the service).
 */
public record SubscriptionUpsertRequest(
        @NotNull Long sourceId,
        @NotNull Long targetId,
        @NotNull Boolean enabled) {

    @Override
    public String toString() {
        return "SubscriptionUpsertRequest[sourceId=" + sourceId + ", targetId=" + targetId + ", enabled=" + enabled + "]";
    }
}
