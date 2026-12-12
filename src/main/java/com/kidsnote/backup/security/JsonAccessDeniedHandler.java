package com.kidsnote.backup.security;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.csrf.CsrfException;

/**
 * JSON {@code 403} handler for both authorization failures and CSRF failures
 * (the {@code CsrfFilter} dispatches its {@code CsrfException}s to the
 * access-denied handler configured on {@code exceptionHandling}, which is this
 * one). Bodies are static messages; the exception is never echoed.
 */
public final class JsonAccessDeniedHandler implements AccessDeniedHandler {

    private static final String FORBIDDEN_BODY = "{\"code\":\"FORBIDDEN\",\"message\":\"Access is denied\"}";
    private static final String CSRF_BODY =
            "{\"code\":\"CSRF_REJECTED\",\"message\":\"A valid CSRF token is required for this request\"}";

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response,
            AccessDeniedException accessDeniedException) throws IOException {
        if (accessDeniedException instanceof CsrfException) {
            JsonAuthenticationEntryPoint.writeJson(response, HttpServletResponse.SC_FORBIDDEN, CSRF_BODY);
        } else {
            JsonAuthenticationEntryPoint.writeJson(response, HttpServletResponse.SC_FORBIDDEN, FORBIDDEN_BODY);
        }
    }
}
