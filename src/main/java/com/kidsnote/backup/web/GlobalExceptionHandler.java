package com.kidsnote.backup.web;

import java.util.stream.Collectors;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Global {@code /api/**} exception translation to {@link ApiErrorResponse}.
 *
 * <p>SECURITY (AGENTS.md 1.1): response messages are ALWAYS static strings.
 * Raw exception messages are never returned because some of them can embed
 * request content (e.g. JSON parse errors echo body fragments); the real
 * exception is only logged server-side. Stack traces are never serialized.</p>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiErrorResponse> handleApiException(ApiException e) {
        return respond(e.getStatus(), e.getCode(), e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiErrorResponse> handleValidation(MethodArgumentNotValidException e) {
        // Only field NAMES are reported — never the rejected values (they can be secrets).
        String fields = e.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField())
                .distinct()
                .sorted()
                .collect(Collectors.joining(", "));
        String message = fields.isEmpty()
                ? "Request validation failed"
                : "Request validation failed for field(s): " + fields;
        return respond(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleUnreadableBody(HttpMessageNotReadableException e,
            HttpServletRequest request) {
        // H-3 / AGENTS.md 1.1: a malformed body can contain credentials (kidsnotePassword,
        // naverPat, password, inviteCode) and the exception message can echo body
        // fragments — log ONLY the request path and the exception class name.
        log.debug("Unreadable request body at {} ({})", safePath(request), e.getClass().getSimpleName());
        return respond(HttpStatus.BAD_REQUEST, "MALFORMED_BODY", "The request body is not valid JSON");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return respond(HttpStatus.BAD_REQUEST, "TYPE_MISMATCH", "A request parameter has an invalid type");
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiErrorResponse> handleAuthentication(AuthenticationException e) {
        // Static message: never echo the provider's exception text.
        return respond(HttpStatus.UNAUTHORIZED, "AUTH_FAILED", "Invalid username or password");
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiErrorResponse> handleAccessDenied(AccessDeniedException e) {
        return respond(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access is denied");
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleNoResource(NoResourceFoundException e) {
        return respond(HttpStatus.NOT_FOUND, "NOT_FOUND", "The requested resource does not exist");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        return respond(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "The HTTP method is not supported");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleUnexpected(Exception e, HttpServletRequest request) {
        // H-3 / AGENTS.md 1.1: exception messages/stack traces can embed request content
        // (URLs, tokens, bodies) — log ONLY the request path and the exception class
        // name (same pattern as the Phase 3 batch services); the client gets a static
        // message and never a stack trace.
        log.error("Unhandled {} while processing {}", e.getClass().getSimpleName(), safePath(request));
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "An internal error occurred");
    }

    private ResponseEntity<ApiErrorResponse> respond(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(new ApiErrorResponse(code, message));
    }

    /** Request path only — never the query string (it can carry tokens). */
    private static String safePath(HttpServletRequest request) {
        return request.getMethod() + " " + request.getRequestURI();
    }
}
