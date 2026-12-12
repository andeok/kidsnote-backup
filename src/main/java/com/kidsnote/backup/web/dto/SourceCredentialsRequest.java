package com.kidsnote.backup.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/sources} and {@code POST /api/sources/{id}/reauth}.
 *
 * <p>ZERO-CREDENTIAL (AGENTS.md 1.1): these kidsnote credentials are used ONLY
 * for the single in-memory {@code KidsnoteApiClient.login(...)} call and are
 * then dropped; they are never stored, logged or printed —
 * {@link #toString()} masks both.</p>
 */
public record SourceCredentialsRequest(
        @NotBlank @Size(max = 100) String label,
        @NotBlank String kidsnoteUsername,
        @NotBlank String kidsnotePassword) {

    /** Reauth variant without a label. */
    public record Reauth(
            @NotBlank String kidsnoteUsername,
            @NotBlank String kidsnotePassword) {

        @Override
        public String toString() {
            return "Reauth[kidsnoteUsername=***, kidsnotePassword=***]";
        }
    }

    @Override
    public String toString() {
        return "SourceCredentialsRequest[label=" + label + ", kidsnoteUsername=***, kidsnotePassword=***]";
    }
}
