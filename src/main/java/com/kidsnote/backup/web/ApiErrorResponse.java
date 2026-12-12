package com.kidsnote.backup.web;

/**
 * Uniform JSON error body for every {@code /api/**} failure:
 * {@code {"code": "...", "message": "..."}}. {@code message} is always a
 * static, non-sensitive string (AGENTS.md 1.1: no passwords, session ids,
 * PATs, invite codes or stack traces ever appear here).
 */
public record ApiErrorResponse(String code, String message) {
}
