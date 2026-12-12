package com.kidsnote.backup.config;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The three deliberately separated {@link HttpClient} beans (AGENTS.md 2.2).
 *
 * <p>Only {@code java.net.http.HttpClient} is used for ALL external HTTP
 * traffic (AGENTS.md 1.3: no WebClient/RestTemplate heavy stacks).</p>
 *
 * <p>ALL THREE clients are STATELESS: none of them has a {@code CookieHandler},
 * so no cookie is ever stored or automatically attached (review C-1). The
 * kidsnote session cookie is attached to API calls only via an explicit
 * per-request {@code Cookie} header, and CDN image downloads never carry any
 * {@code Cookie} header at all.</p>
 */
@Configuration
public class HttpClientConfig {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Kidsnote API client. {@link HttpClient.Redirect#NEVER} is mandatory:
     * a session-expiry redirect (301/302/303/307/308) must surface immediately
     * as {@code SessionExpiredException} instead of being silently followed.
     * Stateless on purpose (C-1): no {@code CookieManager}, so a
     * {@code Set-Cookie} from one user's login can never leak into another
     * user's request — {@code HttpKidsnoteApiClient} attaches the
     * {@code sessionid} cookie explicitly per request.
     */
    @Bean
    public HttpClient kidsnoteApiHttpClient() {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    /**
     * CDN image download client. NO cookie handler, so a
     * {@code Cookie: sessionid=...} header can never be attached to image
     * requests (AGENTS.md 2.2 cookie isolation). {@code Redirect.NEVER}
     * (H-6): redirects are NOT followed automatically; the caller validates
     * every redirect target against the SSRF guard and re-issues the request
     * manually (max 3 hops), so a redirect can never bypass the URL check.
     */
    @Bean
    public HttpClient cdnDownloadHttpClient() {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    /**
     * External API client (Naver MYBOX and future Phase 2 channels).
     * Bearer-token authentication, no cookies, {@code Redirect.NEVER} so
     * auth/quota errors are not masked by redirects.
     */
    @Bean
    public HttpClient externalApiHttpClient() {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }
}
