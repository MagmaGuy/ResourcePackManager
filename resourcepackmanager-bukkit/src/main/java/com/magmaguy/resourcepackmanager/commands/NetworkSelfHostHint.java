package com.magmaguy.resourcepackmanager.commands;

import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * What {@code /rspm status} on a backend tells the admin when neither this backend nor the
 * proxy's own port can serve the Java pack, so players fall back to magmaguy.com.
 */
final class NetworkSelfHostHint {

    private NetworkSelfHostHint() {
    }

    /**
     * @param configuredHost {@code selfHostExternalHost}, or null when it is not set
     * @param network        whether this server runs behind a proxy
     * @param selfHostInUse  whether a self-hosted route of this backend passed its checks
     * @param proxyPort      what the proxy last said about its own port
     * @param selfHostPort   the port this backend's pack server listens on, or -1 when none runs
     * @param proxyListed    the host the proxy's server list gives for this backend, or null
     * @return the lines to show, or none when no hint applies
     */
    static List<String> lines(String configuredHost, boolean network, boolean selfHostInUse,
                              BackendAddressMessage.ProxyPort proxyPort, int selfHostPort, String proxyListed) {
        if (!network || selfHostInUse || proxyPort == BackendAddressMessage.ProxyPort.VERIFIED) return List.of();
        boolean hostSet = configuredHost != null && !configuredHost.isBlank();
        String ip = hostSet ? configuredHost.trim() : "<ip>";
        List<String> lines = new ArrayList<>();
        lines.add("&e⚠ Neither this backend nor the proxy's port serves the pack, so players download it from");
        lines.add("&e  magmaguy.com, which can be slow in some regions. To serve it from this backend:");
        int step = 1;
        if (!hostSet) {
            lines.add("&e  " + step++ + ". Set selfHostExternalHost in config.yml to this backend's public IP, as your");
            lines.add("&e     host's panel shows it (the IP players would use to join this server directly).");
        }
        if (selfHostPort > 0) {
            lines.add("&e  " + step++ + ". Give your host this link and ask them to make it download from outside:");
            lines.add("&e     http://" + (ip.indexOf(':') >= 0 && !ip.startsWith("[") ? "[" + ip + "]" : ip)
                    + ":" + selfHostPort + "/rspm.zip");
        } else {
            lines.add("&e  " + step++ + ". Set selfHostPort to a port your host gives this server, and ask your host to");
            lines.add("&e     let web (HTTP) traffic through to it.");
        }
        lines.add("&e  " + step + ". Run /rspm reload. A failed check is retried every few minutes, so opening the");
        lines.add("&e     port later needs no restart.");
        if (proxyListed != null && !proxyListed.isBlank() && !hostSet) {
            if (BackendAddressMessage.selfHostCandidate(proxyListed) != null) {
                lines.add("&7  The proxy reaches this backend at " + proxyListed
                        + "; that address was checked too (see the routes above).");
            } else {
                lines.add("&7  The proxy reaches this backend at " + proxyListed
                        + ", a private address, so it cannot be the pack link.");
            }
        }
        return lines;
    }
}
