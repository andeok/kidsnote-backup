package com.kidsnote.backup.web.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * {@code POST /api/admin/invite-codes} body. {@code expiresInHours} is
 * optional (default 72) and bounded to 1..720 hours.
 */
public record InviteCodeCreateRequest(
        @Min(1) @Max(720) Integer expiresInHours) {

    @Override
    public String toString() {
        return "InviteCodeCreateRequest[expiresInHours=" + expiresInHours + "]";
    }
}
