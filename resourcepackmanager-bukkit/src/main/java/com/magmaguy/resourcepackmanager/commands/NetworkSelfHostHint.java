package com.magmaguy.resourcepackmanager.commands;

import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * What {@code /rspm status} on a backend tells the admin about serving the Java pack from the
 * backend itself: the hint when its own check failed and magmaguy.com serves the pack, the line
 * naming the addresses the proxy lists for it, and when a failed check runs again.
 */
final class NetworkSelfHostHint {

    private NetworkSelfHostHint() {
    }

    /**
     * @param network             whether this server runs behind a proxy
     * @param servedFromMagmaguy  whether delivery is done and magmaguy.com is the route in use
     * @param selfHostCheckFailed whether this backend's self-host check ran and found no route
     * @param proxyPort           what the proxies say about their own ports: NOT_VERIFIED when any failed,
     *                            VERIFIED when every one with a result passed, UNKNOWN when none has one
     * @param configuredHost      {@code selfHostExternalHost}, or null when it is not set
     * @param selfHostPort        the port this backend's pack server listens on, or -1 when none runs
     * @param proxyHosts          the hosts the proxies list for this backend, oldest first
     * @param retryPlanned        whether a failed check is going to run again by itself
     */
    record State(boolean network, boolean servedFromMagmaguy, boolean selfHostCheckFailed,
                 BackendAddressMessage.ProxyPort proxyPort, String configuredHost, int selfHostPort,
                 List<String> proxyHosts, boolean retryPlanned) {
    }

    /** The lines to show, or none when no hint applies. */
    static List<String> lines(State state) {
        if (!state.network() || !state.servedFromMagmaguy() || !state.selfHostCheckFailed()) return List.of();
        if (state.proxyPort() == BackendAddressMessage.ProxyPort.VERIFIED) return List.of();
        if (state.proxyPort() != BackendAddressMessage.ProxyPort.NOT_VERIFIED) {
            // An older proxy, no player joined yet, or java-pack-delivery off on the proxy: nothing is known.
            return List.of("&7Self-hosting from this backend failed its check, and the proxy has not reported its own"
                    + " port check yet. /rspm status on the proxy shows whether it serves the pack.");
        }
        String configuredHost = state.configuredHost();
        boolean hostSet = configuredHost != null && !configuredHost.isBlank();
        String ip = hostSet ? configuredHost.trim() : "<ip>";
        List<String> lines = new ArrayList<>();
        lines.add("&e⚠ Neither this backend nor the proxy's port passed its check, so players without a proxy");
        lines.add("&e  address confirmed for them download the pack from magmaguy.com, which can be slow in some");
        lines.add("&e  regions. To serve it from this backend:");
        int step = 1;
        if (!hostSet) {
            lines.add("&e  " + step++ + ". Set selfHostExternalHost in config.yml to this backend's public IP, as your");
            lines.add("&e     host's panel shows it (the IP players would use to join this server directly).");
        }
        if (state.selfHostPort() > 0) {
            lines.add("&e  " + step++ + ". Give your host this link and ask them to make it download from outside:");
            lines.add("&e     http://" + (ip.indexOf(':') >= 0 && !ip.startsWith("[") ? "[" + ip + "]" : ip)
                    + ":" + state.selfHostPort() + "/rspm.zip");
        } else {
            lines.add("&e  " + step++ + ". Set selfHostPort to a port your host gives this server, and ask your host to");
            lines.add("&e     let web (HTTP) traffic through to it.");
        }
        if (state.retryPlanned()) {
            lines.add("&e  " + step + ". Run /rspm reload. A failed check is retried every few minutes, so opening the");
            lines.add("&e     port later needs no restart.");
        } else {
            lines.add("&e  " + step + ". Run /rspm reload.");
        }
        if (!hostSet) {
            for (String listed : state.proxyHosts()) {
                if (listed == null || listed.isBlank()) continue;
                if (BackendAddressMessage.selfHostCandidate(listed) != null) {
                    lines.add("&7  The proxy reaches this backend at " + listed
                            + "; that address was checked too (see the routes above).");
                } else {
                    lines.add("&7  The proxy reaches this backend at " + listed
                            + ", a private address, so it cannot be the pack link.");
                }
            }
        }
        return lines;
    }

    /** The status line for the next self-host check, or null when none will run. */
    static String nextCheckLine(long nextCheckMillis, long nowMillis) {
        if (nextCheckMillis < 0) return null;
        long minutes = Math.max(0L, (nextCheckMillis - nowMillis + 59_999L) / 60_000L);
        return "&7Next self-host check: &fin " + (minutes == 0 ? "under a minute" : minutes + " min")
                + " &8(a failed check is retried, so opening a port needs no restart)";
    }

    /** Whether, and when, the self-host check tries an address a proxy lists for this backend. */
    static String proxyHostNote(String host, boolean autoHost, boolean selfHostEnabled, boolean selfHostForce,
                                boolean preferSelfHost, boolean externalHostSet, boolean externalUrlSet) {
        if (BackendAddressMessage.selfHostCandidate(host) == null) return "&8(private, not used as the pack link)";
        if (!selfHostEnabled) return "&8(not tried: selfHostEnabled is false)";
        if (selfHostForce) return "&8(not tried: selfHostForce uses its one address)";
        if (!autoHost) return "&8(not tried: autoHost is false)";
        if (externalUrlSet) return "&8(not tried: selfHostExternalUrl is set)";
        if (externalHostSet) return "&8(not tried: selfHostExternalHost is set)";
        if (!preferSelfHost) return "&8(tried only when magmaguy.com cannot host the pack, as preferSelfHost is false)";
        return "&8(tried by the self-host check)";
    }
}
