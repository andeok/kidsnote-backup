package com.kidsnote.backup.security;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Official Spring Security SPA pattern companion filter: forces the deferred
 * {@link CsrfToken} to be evaluated on EVERY request (registered right after
 * the {@code CsrfFilter}), so the {@code XSRF-TOKEN} cookie is issued even on
 * plain GET requests (initial SPA entry) and not only on state-changing ones.
 */
public final class CsrfCookieFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        CsrfToken csrfToken = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        if (csrfToken != null) {
            // Triggers the deferred load/generate/save -> Set-Cookie: XSRF-TOKEN=...
            csrfToken.getToken();
        }
        filterChain.doFilter(request, response);
    }
}
