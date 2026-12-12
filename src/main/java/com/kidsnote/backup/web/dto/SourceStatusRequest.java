package com.kidsnote.backup.web.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * {@code PATCH /api/sources/{id}/status} body. Only {@code ACTIVE} or
 * {@code PAUSED} are accepted (enforced in the service).
 */
public record SourceStatusRequest(@NotBlank String status) {

    @Override
    public String toString() {
        return "SourceStatusRequest[status=" + status + "]";
    }
}
