package com.kidsnote.backup.web.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * {@code POST /api/auth/login} body. SECURITY (AGENTS.md 1.1): the password
 * is masked in {@link #toString()} and never logged.
 */
public record LoginRequest(
        @NotBlank String username,
        @NotBlank String password) {

    @Override
    public String toString() {
        return "LoginRequest[username=" + username + ", password=***]";
    }
}
