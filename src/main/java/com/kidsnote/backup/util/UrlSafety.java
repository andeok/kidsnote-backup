package com.kidsnote.backup.util;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * SSRF guard for externally supplied URLs (review H-6): image download URLs
 * and Naver MYBOX one-time upload URLs come from remote API responses and
 * must be validated before any request is issued.
 *
 * <p>When {@code allowLocalUrls=false} (production default) only
 * {@code https} URLs are accepted and the host must not resolve to a
 * loopback / any-local / site-local / link-local / multicast / IPv6
 * unique-local address. When {@code true} (local unit tests only) plain
 * {@code http} and loopback hosts are allowed. Failure messages are static
 * and never echo the URL (it may carry signed tokens).</p>
 */
public final class UrlSafety {

    private UrlSafety() {
    }

    /**
     * @throws IllegalArgumentException with a static, URL-free message when
     *         the URI is not allowed
     */
    public static void requireAllowed(URI uri, boolean allowLocalUrls) {
        if (uri == null) {
            throw new IllegalArgumentException("URL is missing");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("URL has no host");
        }
        if (!allowLocalUrls) {
            if (!"https".equals(scheme)) {
                throw new IllegalArgumentException("Only https URLs are allowed for external requests");
            }
            InetAddress[] addresses;
            try {
                addresses = InetAddress.getAllByName(host);
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("URL host could not be resolved");
            }
            for (InetAddress address : addresses) {
                if (isBlockedAddress(address)) {
                    throw new IllegalArgumentException("URL resolves to a non-public address");
                }
            }
        } else if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new IllegalArgumentException("URL scheme is not allowed");
        }
    }

    static boolean isBlockedAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        // IPv6 unique-local fc00::/7 (Java's isSiteLocalAddress only covers the
        // deprecated fec0::/10 site-local range).
        byte[] bytes = address.getAddress();
        return bytes.length == 16 && (bytes[0] & 0xFE) == 0xFC;
    }
}
