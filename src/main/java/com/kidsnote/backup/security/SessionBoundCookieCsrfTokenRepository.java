package com.kidsnote.backup.security;

import java.security.SecureRandom;
import java.util.Base64;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.DefaultCsrfToken;

/**
 * SPA CSRF token repository (AGENTS.md section 3): the token is mirrored into
 * a JS-readable {@code XSRF-TOKEN} cookie ({@code HttpOnly=false},
 * {@code SameSite=Lax}, {@code Secure} when the request is secure — honored
 * via {@code server.forward-headers-strategy=framework} and
 * {@code X-Forwarded-Proto}) AND, once a session exists, bound to the
 * {@code HttpSession} attribute as the AUTHORITATIVE value.
 *
 * <p>Session binding is what makes login-time CSRF rotation strict: after
 * login the session attribute holds the NEW token, so a replayed PRE-login
 * {@code XSRF-TOKEN} cookie+header pair no longer matches and is rejected with
 * 403. Before any session exists (anonymous SPA bootstrap), the cookie value
 * is the fallback, and no session is created just to store the token — the
 * Docker healthcheck therefore does not leak sessions.</p>
 *
 * <p>The cookie is written on every response that passes the
 * {@code CsrfCookieFilter} (deferred token evaluation), so the SPA gets its
 * initial {@code XSRF-TOKEN} on the first GET.</p>
 */
public final class SessionBoundCookieCsrfTokenRepository implements CsrfTokenRepository {

    public static final String DEFAULT_COOKIE_NAME = "XSRF-TOKEN";
    public static final String DEFAULT_PARAMETER_NAME = "_csrf";
    public static final String DEFAULT_HEADER_NAME = "X-XSRF-TOKEN";

    private static final String SESSION_ATTRIBUTE =
            SessionBoundCookieCsrfTokenRepository.class.getName() + ".CSRF_TOKEN";

    private final SecureRandom secureRandom = new SecureRandom();

    private String cookieName = DEFAULT_COOKIE_NAME;
    private String parameterName = DEFAULT_PARAMETER_NAME;
    private String headerName = DEFAULT_HEADER_NAME;
    private String cookiePath;
    private boolean cookieHttpOnly = false;
    private Boolean cookieSecure;

    /** SPA variant: the cookie must be readable by JavaScript. */
    public static SessionBoundCookieCsrfTokenRepository withHttpOnlyFalse() {
        SessionBoundCookieCsrfTokenRepository repository = new SessionBoundCookieCsrfTokenRepository();
        repository.cookieHttpOnly = false;
        return repository;
    }

    public void setCookieName(String cookieName) {
        this.cookieName = cookieName;
    }

    public void setParameterName(String parameterName) {
        this.parameterName = parameterName;
    }

    public void setHeaderName(String headerName) {
        this.headerName = headerName;
    }

    public void setCookiePath(String cookiePath) {
        this.cookiePath = cookiePath;
    }

    public void setCookieHttpOnly(boolean cookieHttpOnly) {
        this.cookieHttpOnly = cookieHttpOnly;
    }

    public void setCookieSecure(Boolean cookieSecure) {
        this.cookieSecure = cookieSecure;
    }

    @Override
    public CsrfToken generateToken(HttpServletRequest request) {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return new DefaultCsrfToken(headerName, parameterName,
                Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
    }

    @Override
    public void saveToken(CsrfToken token, HttpServletRequest request, HttpServletResponse response) {
        String tokenValue = token != null ? token.getToken() : "";
        long maxAge = token != null ? -1 : 0; // -1 = session cookie; 0 = delete
        // Session (when one exists) is authoritative; never create a session here.
        HttpSession session = request.getSession(false);
        if (token == null) {
            if (session != null) {
                session.removeAttribute(SESSION_ATTRIBUTE);
            }
        } else if (session != null) {
            session.setAttribute(SESSION_ATTRIBUTE, token);
        }
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(cookieName, tokenValue)
                .httpOnly(cookieHttpOnly)
                // SameSite=Lax, consistent with the JSESSIONID cookie (M-2).
                .sameSite("Lax")
                // Secure when the (possibly forwarded) request is https.
                .secure(cookieSecure != null ? cookieSecure : request.isSecure())
                .path(resolveCookiePath(request))
                .maxAge(maxAge);
        response.addHeader(HttpHeaders.SET_COOKIE, builder.build().toString());
    }

    @Override
    public CsrfToken loadToken(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            Object attribute = session.getAttribute(SESSION_ATTRIBUTE);
            if (attribute instanceof CsrfToken token) {
                return token;
            }
        }
        // No session yet (anonymous SPA bootstrap): fall back to the cookie value.
        String cookieValue = readCookieValue(request);
        if (cookieValue != null && !cookieValue.isEmpty()) {
            return new DefaultCsrfToken(headerName, parameterName, cookieValue);
        }
        return null;
    }

    private String resolveCookiePath(HttpServletRequest request) {
        if (cookiePath != null) {
            return cookiePath;
        }
        String contextPath = request.getContextPath();
        return contextPath == null || contextPath.isEmpty() ? "/" : contextPath;
    }

    private String readCookieValue(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (cookieName.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }
}
