package com.kidsnote.backup.web.dto;

/**
 * Response bodies of {@code /api/auth/**}. None of them ever contains a
 * password hash or a webhook URL (AGENTS.md 1.1).
 */
public final class AuthResponses {

    private AuthResponses() {
    }

    /** {@code GET /api/auth/csrf} — forces the {@code XSRF-TOKEN} cookie issue. */
    public record CsrfTokenResponse(String headerName, String parameterName, String token) {

        @Override
        public String toString() {
            return "CsrfTokenResponse[headerName=" + headerName + ", parameterName=" + parameterName + ", token=***]";
        }
    }

    /** {@code POST /api/auth/login} / signup result. */
    public record AccountResponse(long userId, String username, String role) {

        @Override
        public String toString() {
            return "AccountResponse[userId=" + userId + ", username=" + username + ", role=" + role + "]";
        }
    }

    /** {@code GET /api/auth/me} — {@code hasAlertWebhook} only, never the URL itself. */
    public record MeResponse(long userId, String username, String role, boolean hasAlertWebhook) {

        @Override
        public String toString() {
            return "MeResponse[userId=" + userId + ", username=" + username + ", role=" + role
                    + ", hasAlertWebhook=" + hasAlertWebhook + "]";
        }
    }
}
