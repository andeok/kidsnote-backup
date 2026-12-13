package com.kidsnote.backup.web.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Body of {@code POST /api/sources/preview-children} (multi-child linking
 * step 1: fetch the account's linked children).
 *
 * <p>ZERO-CREDENTIAL (AGENTS.md 1.1): these kidsnote credentials are used ONLY
 * for the single in-memory {@code KidsnoteApiClient.loginWithChildren(...)}
 * call and are then dropped; they are never stored, logged or printed —
 * {@link #toString()} masks both completely.</p>
 */
public record PreviewChildrenRequest(
        @NotBlank String kidsnoteUsername,
        @NotBlank String kidsnotePassword) {

    @Override
    public String toString() {
        return "PreviewChildrenRequest[kidsnoteUsername=***, kidsnotePassword=***]";
    }
}
