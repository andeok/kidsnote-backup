package com.kidsnote.backup.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.kidsnote.backup.security.SecurityUtils;
import com.kidsnote.backup.service.AuthService;
import com.kidsnote.backup.web.dto.PasswordChangeRequest;

/**
 * {@code /api/me/password}: the authenticated service account changes its OWN
 * password ({@code users} table only — fully separate from Kidsnote accounts).
 * The user id always comes from the security context; the existing
 * {@code /api/**} session authentication + CSRF rules apply automatically.
 *
 * <p>SECURITY: passwords are never logged or echoed; success is an empty 204.</p>
 */
@RestController
@RequestMapping("/api/me")
public class AccountController {

    private final AuthService authService;

    public AccountController(AuthService authService) {
        this.authService = authService;
    }

    @PutMapping("/password")
    public ResponseEntity<Void> changePassword(@Valid @RequestBody PasswordChangeRequest request,
            HttpServletRequest httpRequest) {
        long userId = SecurityUtils.requireCurrentUserId();
        authService.changePassword(userId, request.currentPassword(), request.newPassword());
        // Session-fixation defense: rotate the session id while keeping the session
        // (security context + session-bound CSRF token stay valid).
        if (httpRequest.getSession(false) != null) {
            httpRequest.changeSessionId();
        }
        return ResponseEntity.noContent().build();
    }
}
