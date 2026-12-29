package com.magmaguy.resourcepackmanager.http.delivery;

import java.util.Locale;

/**
 * A host and port a client claims to have connected to, reduced to a form that
 * is safe to put in a URL.
 *
 * <p>The value comes from the client's handshake. Parsing only establishes
 * that it is a well-formed DNS name or IP literal; whether it leads to this
 * server is a separate question answered by {@link RouteVerifier}.</p>
 */
public record HostPort(String host, int port) {

    /**
     * @return the cleaned address, or null when the claim is not a plain host
     * name or IP literal with a valid port
     */
    public static HostPort parse(String rawHost, int port) {
        if (rawHost == null || port < 1 || port > 65535) return null;
        String host = rawHost;
        // Forge and FML append their own data after a NUL; proxies append forwarding data the same way.
        int nul = host.indexOf('\0');
        if (nul >= 0) host = host.substring(0, nul);
        // A 26.4 client appends "?_o=<what the player typed>" when an SRV record or a reverse lookup led it
        // elsewhere, and "?_id=<name>" for name@host. The host before it is the one it is connected to.
        int query = host.indexOf('?');
        if (query >= 0) host = host.substring(0, query);
        host = host.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            host = host.substring(1, host.length() - 1);
        }
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty() || host.length() > 253) return null;
        if (host.indexOf(':') >= 0) return isIpv6Literal(host) ? new HostPort(host, port) : null;
        return isDnsNameOrIpv4(host) ? new HostPort(host, port) : null;
    }

    private static boolean isIpv6Literal(String host) {
        int colons = 0;
        for (int index = 0; index < host.length(); index++) {
            char c = host.charAt(index);
            if (c == ':') colons++;
            else if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || c == '.')) return false;
        }
        return colons >= 2 && host.length() <= 45;
    }

    private static boolean isDnsNameOrIpv4(String host) {
        for (String label : host.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63) return false;
            if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') return false;
            for (int index = 0; index < label.length(); index++) {
                char c = label.charAt(index);
                if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-')) return false;
            }
        }
        return true;
    }

    /** {@code host:port}, with an IPv6 literal in brackets. */
    public String authority() {
        return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
    }

    /** {@code http://host:port}. */
    public String httpBase() {
        return "http://" + authority();
    }
}
