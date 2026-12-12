package com.kidsnote.backup.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;

/**
 * Returns a JSON {@code 401 Unauthorized} body for unauthenticated requests
 * instead of the default 302 redirect to a login page (SPA-friendly,
 * AGENTS.md section 3). The body is a static message: the
 * {@link AuthenticationException} message is never echoed because it can
 * contain internal details.
 */
public final class JsonAuthenticationEntryPoint implements AuthenticationEntryPoint {

    static final String BODY = "{\"code\":\"UNAUTHORIZED\",\"message\":\"Authentication is required\"}";

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
            AuthenticationException authException) throws IOException {
        writeJson(response, HttpServletResponse.SC_UNAUTHORIZED, BODY);
    }

    static void writeJson(HttpServletResponse response, int status, String body) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(body);
    }
}
