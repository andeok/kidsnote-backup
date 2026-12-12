package com.kidsnote.backup.config;

import java.net.CookieManager;
import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The three deliberately separated {@link HttpClient} beans (AGENTS.md 2.2).
 *
 * <p>Only {@code java.net.http.HttpClient} is used for ALL external HTTP
 * traffic (AGENTS.md 1.3: no WebClient/RestTemplate heavy stacks).</p>
 */
@Configuration
public class HttpClientConfig {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Kidsnote API client. {@link HttpClient.Redirect#NEVER} is mandatory:
     * a session-expiry redirect (301/302/303/307/308) must surface immediately
     * as {@code SessionExpiredException} instead of being silently followed.
     * Carries a {@link CookieManager} so the {@code sessionid} cookie is
     * attached to API calls only.
     */
    @Bean
    public HttpClient kidsnoteApiHttpClient() {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(CONNECT_TIMEOUT)
                .cookieHandler(new CookieManager())
                .build();
    }

    /**
     * CDN image download client. Deliberately has NO cookie handler, so a
     * {@code Cookie: sessionid=...} header can never be attached to image
     * requests (AGENTS.md 2.2 cookie isolation). {@code Redirect.NORMAL}
     * allows CDN redirects; without a {@code CookieHandler} no cookie is ever
     * sent, even cross-host.
     */
    @Bean
    public HttpClient cdnDownloadHttpClient() {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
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
