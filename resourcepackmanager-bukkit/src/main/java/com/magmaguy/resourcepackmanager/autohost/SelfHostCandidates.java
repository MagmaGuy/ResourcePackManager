package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The hosts this server's pack link is checked on, best first.
 *
 * <p>Auto-detection reports the address this server's outgoing traffic leaves from. On rented
 * hosts the address players and the proxy use to reach the server can be a different one, and a
 * proxy's server list holds that one. Every host returned here still has to pass the outside
 * check before it is used, so a wrong one costs a failed check and nothing more.</p>
 */
final class SelfHostCandidates {

    private SelfHostCandidates() {
    }

    /** {@link #fromProxies} with at most one proxy-listed host. */
    static List<String> hosts(String configuredHost, String detectedHost, String proxyListed) {
        return fromProxies(configuredHost, detectedHost, proxyListed == null ? List.of() : List.of(proxyListed));
    }

    /**
     * @param configuredHost {@code selfHostExternalHost}; when set it is the only host, as the admin asked
     * @param detectedHost   the auto-detected public address, or null
     * @param proxyListed    the hosts the proxies' server lists give for this backend, oldest first
     */
    static List<String> fromProxies(String configuredHost, String detectedHost, List<String> proxyListed) {
        if (configuredHost != null && !configuredHost.isBlank()) return List.of(configuredHost.trim());
        List<String> hosts = new ArrayList<>();
        if (detectedHost != null && !AutoHost.isNonRoutableHost(detectedHost)) hosts.add(detectedHost.trim());
        for (String host : proxyListed) {
            String listed = BackendAddressMessage.selfHostCandidate(host);
            if (listed != null && hosts.stream().noneMatch(known -> known.toLowerCase(Locale.ROOT).equals(listed))) {
                hosts.add(listed);
            }
        }
        return List.copyOf(hosts);
    }
}
