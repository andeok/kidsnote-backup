package com.kidsnote.backup.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import com.kidsnote.backup.web.ApiException;

/**
 * Access to the currently authenticated service account. Controllers only
 * reach this inside {@code /api/**} (which requires {@code authenticated()}),
 * so a missing principal is a defensive 401.
 */
public final class SecurityUtils {

    private SecurityUtils() {
    }

    public static AuthenticatedUser currentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof AuthenticatedUser user)) {
            throw ApiException.unauthorized("UNAUTHORIZED", "Authentication is required");
        }
        return user;
    }

    /** @return the authenticated service account's {@code user_id} (401 when unauthenticated) */
    public static long requireCurrentUserId() {
        return currentUser().getUserId();
    }
}
