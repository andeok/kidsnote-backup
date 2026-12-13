package com.kidsnote.backup.web.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * {@code PUT /api/me/password} body (service account only — never a Kidsnote
 * credential). SECURITY (AGENTS.md 1.1): both passwords are masked in
 * {@link #toString()}. The new-password length policy is enforced in
 * {@code AuthService#changePassword} so that it surfaces as
 * {@code INVALID_PASSWORD}.
 */
public record PasswordChangeRequest(
        @NotBlank String currentPassword,
        @NotBlank String newPassword) {

    @Override
    public String toString() {
        return "PasswordChangeRequest[currentPassword=***, newPassword=***]";
    }
}
