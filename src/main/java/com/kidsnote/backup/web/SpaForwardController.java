package com.kidsnote.backup.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * SPA routing fallback (Phase 5): the React build output is packaged under
 * {@code classpath:/static/} (see {@code pom.xml} &lt;resources&gt;), so the
 * client-side routes are served by forwarding them to {@code /index.html}.
 *
 * <p>Deliberately EXPLICIT and narrow:</p>
 * <ul>
 *   <li>Only the known client routes ({@code /}, {@code /login}, {@code /signup},
 *       {@code /sources}, {@code /targets}, {@code /admin}) are forwarded —
 *       {@code /api/**} and {@code /actuator/**} are NEVER matched here, so
 *       missing API paths keep their JSON 401/404 behavior and
 *       {@code /actuator/health} keeps returning {@code {"status":"UP"}}.</li>
 *   <li>Paths that look like static assets (e.g. {@code /assets/missing.js})
 *       are NOT matched either: they keep falling through to the static
 *       resource handler, which answers 404 (never {@code index.html}).</li>
 *   <li>The security filter chain permits these GETs anonymously and the
 *       {@code CsrfCookieFilter} still issues the {@code XSRF-TOKEN} cookie, so
 *       the SPA can bootstrap its CSRF token from any entry route.</li>
 * </ul>
 */
@Controller
public class SpaForwardController {

    @GetMapping({"/", "/login", "/signup", "/sources", "/targets", "/admin"})
    public String forwardToIndexHtml() {
        return "forward:/index.html";
    }
}
