package com.kidsnote.backup.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

import com.kidsnote.backup.security.CsrfCookieFilter;
import com.kidsnote.backup.security.JsonAccessDeniedHandler;
import com.kidsnote.backup.security.JsonAuthenticationEntryPoint;
import com.kidsnote.backup.security.SessionBoundCookieCsrfTokenRepository;

/**
 * Spring Security wiring for the service's OWN accounts only (AGENTS.md 1.2:
 * authentication is backed exclusively by the {@code users} table via
 * {@link UserDetailsService} + BCrypt; kidsnote credentials are never
 * involved here).
 *
 * <ul>
 *   <li>Session-based auth (in-memory servlet session — AGENTS.md 1.3 forbids
 *       Spring Session Redis) with session-fixation defense
 *       ({@code changeSessionId}).</li>
 *   <li>SPA CSRF via the official Spring Security 7 {@code csrf.spa()} handler
 *       ({@code XorCsrfTokenRequestAttributeHandler} for BREACH-safe rendering,
 *       plain resolution when the {@code X-XSRF-TOKEN} header is present) plus
 *       a custom {@link SessionBoundCookieCsrfTokenRepository} that mirrors the
 *       token into a JS-readable {@code XSRF-TOKEN} cookie
 *       ({@code SameSite=Lax}, {@code Secure} on https) and binds it to the
 *       session once one exists, so login can strictly rotate it. The
 *       {@link CsrfCookieFilter} (right after the {@code CsrfFilter}) forces
 *       deferred token evaluation on every request, so the initial GET already
 *       issues the cookie. All state-changing requests (POST/PUT/PATCH/DELETE)
 *       require a valid token; CSRF failures get a JSON 403 via the
 *       {@link JsonAccessDeniedHandler} (the {@code CsrfFilter} dispatches its
 *       {@code CsrfException}s to the configured access-denied handler).</li>
 *   <li>Unauthenticated API calls get a JSON 401 (never a 302 redirect),
 *       insufficient authority gets a JSON 403.</li>
 * </ul>
 */
@Configuration
public class SecurityConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        // AGENTS.md 1.2: BCrypt is the ONLY password verifier.
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthenticationManager authenticationManager(
            UserDetailsService userDetailsService, PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        return new ProviderManager(provider);
    }

    /**
     * Explicit session-backed security context repository. Spring Security 6+
     * requires an explicit {@code saveContext} on login, which the auth
     * controller performs after the session-fixation {@code changeSessionId}.
     */
    @Bean
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    /**
     * SPA-readable, session-bound CSRF cookie repository ({@code XSRF-TOKEN},
     * httpOnly=false so the React SPA can read it and echo it in
     * {@code X-XSRF-TOKEN}; {@code SameSite=Lax} like the session cookie).
     */
    @Bean
    public SessionBoundCookieCsrfTokenRepository csrfTokenRepository() {
        return SessionBoundCookieCsrfTokenRepository.withHttpOnlyFalse();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, SecurityContextRepository securityContextRepository,
            SessionBoundCookieCsrfTokenRepository csrfTokenRepository) throws Exception {
        http
                .csrf(csrf -> csrf
                        // Official Spring Security 7 SPA handler (XOR-masked token for
                        // BREACH-safe rendering; plain value accepted when the
                        // X-XSRF-TOKEN header is present) ...
                        .spa()
                        // ... combined with our custom cookie repository so the cookie
                        // carries SameSite=Lax and the token is session-bound.
                        .csrfTokenRepository(csrfTokenRepository))
                // Force the deferred CSRF token to be evaluated on EVERY request, so the
                // XSRF-TOKEN cookie is issued on the initial SPA GET as well.
                .addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class)
                .securityContext(sc -> sc
                        .securityContextRepository(securityContextRepository)
                        .requireExplicitSave(true))
                .sessionManagement(session -> session
                        // Session-fixation defense: rotate the session id on authentication.
                        .sessionFixation(fixation -> fixation.changeSessionId())
                        .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/auth/csrf").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/auth/signup").permitAll()
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        .requestMatchers("/api/**").authenticated()
                        // Every other actuator endpoint is blocked from external exposure.
                        .requestMatchers("/actuator/**").denyAll()
                        .anyRequest().permitAll())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(new JsonAuthenticationEntryPoint())
                        // One handler for both role-denied (403 FORBIDDEN) and CSRF
                        // failures (403 CSRF_REJECTED) — the CsrfFilter dispatches its
                        // CsrfExceptions to this very handler.
                        .accessDeniedHandler(new JsonAccessDeniedHandler()))
                .logout(logout -> logout
                        .logoutRequestMatcher(PathPatternRequestMatcher.pathPattern(HttpMethod.POST, "/api/auth/logout"))
                        .logoutSuccessHandler((request, response, authentication) ->
                                response.setStatus(HttpServletResponse.SC_NO_CONTENT))
                        .invalidateHttpSession(true)
                        // CsrfLogoutHandler (registered automatically) expires XSRF-TOKEN.
                        .deleteCookies("JSESSIONID")
                        .permitAll());
        return http.build();
    }
}
