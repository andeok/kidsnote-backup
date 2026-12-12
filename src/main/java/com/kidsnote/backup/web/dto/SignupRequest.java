package com.kidsnote.backup.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * {@code POST /api/auth/signup} body. SECURITY (AGENTS.md 1.1): the password
 * and the invite code are masked in {@link #toString()}.
 */
public record SignupRequest(
        @NotBlank @Size(min = 3, max = 50)
        @Pattern(regexp = "^[A-Za-z0-9._-]+$")
        String username,
        @NotBlank @Size(min = 8, max = 100)
        String password,
        @NotBlank
        String inviteCode) {

    @Override
    public String toString() {
        return "SignupRequest[username=" + username + ", password=***, inviteCode=***]";
    }
}
