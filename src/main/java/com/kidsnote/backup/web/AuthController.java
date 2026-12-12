package com.kidsnote.backup.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.kidsnote.backup.domain.User;
import com.kidsnote.backup.repository.UserRepository;
import com.kidsnote.backup.security.AuthenticatedUser;
import com.kidsnote.backup.security.SecurityUtils;
import com.kidsnote.backup.security.SessionBoundCookieCsrfTokenRepository;
import com.kidsnote.backup.service.AuthService;
import com.kidsnote.backup.web.dto.AuthResponses.AccountResponse;
import com.kidsnote.backup.web.dto.AuthResponses.CsrfTokenResponse;
import com.kidsnote.backup.web.dto.AuthResponses.MeResponse;
import com.kidsnote.backup.web.dto.LoginRequest;
import com.kidsnote.backup.web.dto.SignupRequest;

/**
 * {@code /api/auth/**}: CSRF token issue, invite-only signup, session login
 * and the current-user lookup. Logout ({@code POST /api/auth/logout}) is
 * handled by the security {@code LogoutFilter} (204 + session invalidation +
 * cookie deletion).
 *
 * <p>SECURITY: login failures surface as a static 401 (see
 * {@link GlobalExceptionHandler}); passwords are never logged or echoed.</p>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final SessionBoundCookieCsrfTokenRepository csrfTokenRepository;
    private final SecurityContextRepository securityContextRepository;
    private final AuthenticationManager authenticationManager;
    private final AuthService authService;
    private final UserRepository userRepository;

    public AuthController(SessionBoundCookieCsrfTokenRepository csrfTokenRepository,
            SecurityContextRepository securityContextRepository,
            AuthenticationManager authenticationManager,
            AuthService authService,
            UserRepository userRepository) {
        this.csrfTokenRepository = csrfTokenRepository;
        this.securityContextRepository = securityContextRepository;
        this.authenticationManager = authenticationManager;
        this.authService = authService;
        this.userRepository = userRepository;
    }

    /**
     * Returns the CSRF token metadata for the SPA. The {@link CsrfToken} argument
     * is the deferred request attribute; evaluating {@link CsrfToken#getToken()}
     * triggers the deferred load/generate/save, so the {@code XSRF-TOKEN} cookie
     * is issued with this response. The returned token value is the
     * BREACH-protected (XOR-masked) variant from the official SPA handler — the
     * plaintext token only ever lives in the {@code XSRF-TOKEN} cookie, which the
     * SPA echoes back in {@code X-XSRF-TOKEN}.
     */
    @GetMapping("/csrf")
    public CsrfTokenResponse csrf(CsrfToken csrfToken) {
        String maskedToken = csrfToken.getToken();
        return new CsrfTokenResponse(csrfToken.getHeaderName(), csrfToken.getParameterName(), maskedToken);
    }

    @PostMapping("/signup")
    public ResponseEntity<AccountResponse> signup(@Valid @RequestBody SignupRequest request) {
        User user = authService.signup(request.username(), request.password(), request.inviteCode());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new AccountResponse(user.userId(), user.username(), user.role().name()));
    }

    /**
     * Session login: authenticate against the {@code users} table only,
     * rotate the session id (session-fixation defense), then explicitly save
     * the security context into the session.
     */
    @PostMapping("/login")
    public AccountResponse login(@Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        Authentication result = authenticationManager.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated(request.username(), request.password()));
        // Session fixation defense (AGENTS.md section 3): ensure a session exists, then rotate its id.
        httpRequest.getSession();
        httpRequest.changeSessionId();
        // CSRF token rotation (M-2): once the session exists it is the authoritative
        // token store, so generating+saving a fresh token here invalidates any
        // PRE-login XSRF-TOKEN cookie/header pair (replayed old pairs get 403).
        CsrfToken rotatedCsrfToken = csrfTokenRepository.generateToken(httpRequest);
        csrfTokenRepository.saveToken(rotatedCsrfToken, httpRequest, httpResponse);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(result);
        securityContextRepository.saveContext(context, httpRequest, httpResponse);
        SecurityContextHolder.setContext(context);
        AuthenticatedUser user = (AuthenticatedUser) result.getPrincipal();
        return new AccountResponse(user.getUserId(), user.getUsername(), user.getRole().name());
    }

    /** Current account; never exposes the password hash or the raw webhook URL. */
    @GetMapping("/me")
    public MeResponse me() {
        AuthenticatedUser current = SecurityUtils.currentUser();
        User user = userRepository.findById(current.getUserId())
                .orElseThrow(() -> ApiException.unauthorized("UNAUTHORIZED", "Authentication is required"));
        boolean hasAlertWebhook = user.alertWebhookUrl() != null && !user.alertWebhookUrl().isBlank();
        return new MeResponse(user.userId(), user.username(), user.role().name(), hasAlertWebhook);
    }
}
