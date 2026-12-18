package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The addresses proxies list for this backend, from their signed {@link BackendAddressMessage}s.
 *
 * <p>Two load-balanced proxies can list different public hosts for the same backend, and each
 * sends its host on every join. Only a host not seen before counts as new, so alternating
 * messages do not restart the self-host retries. Every host seen stays a candidate, up to
 * {@link #MAX_HOSTS}. A new lifecycle ({@code /rspm reload}) keeps only the latest host.</p>
 */
final class ProxyAddressBook {

    static final int MAX_HOSTS = 4;
    static final int MAX_HELD_CHARS = 2048;

    /** What one message did. */
    enum Outcome {
        /** No network key yet; kept until it arrives. */
        HELD,
        /** Malformed, signed with another key, for another player, too old, or too long to hold. */
        REJECTED,
        /** A host already seen. */
        KNOWN,
        /** A public host not seen before: one more self-host candidate. */
        NEW_CANDIDATE,
        /** A host not seen before that is not public, so never a pack link. */
        NOT_PUBLIC,
        /** A host not seen before, but {@link #MAX_HOSTS} are already kept; it is not used. */
        FULL
    }

    record Held(UUID player, String payload) {
    }

    private Held held;
    /** Hosts seen, as sent, in the order they first arrived. */
    private final Set<String> hosts = new LinkedHashSet<>();
    private String latestHost;
    private BackendAddressMessage.ProxyPort portState = BackendAddressMessage.ProxyPort.UNKNOWN;

    synchronized Outcome offer(UUID player, String payload, String networkKey, long nowMillis) {
        if (networkKey == null || networkKey.isBlank()) {
            if (payload == null || payload.length() > MAX_HELD_CHARS) return Outcome.REJECTED;
            held = new Held(player, payload);
            return Outcome.HELD;
        }
        BackendAddressMessage message = BackendAddressMessage.decode(payload, networkKey, player, nowMillis);
        if (message == null) return Outcome.REJECTED;
        portState = message.proxyPort();
        String host = message.host();
        latestHost = host;
        if (hosts.contains(host)) return Outcome.KNOWN;
        if (hosts.size() >= MAX_HOSTS) return Outcome.FULL;
        hosts.add(host);
        return BackendAddressMessage.selfHostCandidate(host) == null ? Outcome.NOT_PUBLIC : Outcome.NEW_CANDIDATE;
    }

    /** The message that arrived before the key, once; null when none waits. */
    synchronized Held takeHeld() {
        Held taken = held;
        held = null;
        return taken;
    }

    /** The public hosts seen, as self-host candidates, oldest first. */
    synchronized List<String> candidates() {
        List<String> candidates = new ArrayList<>();
        for (String host : hosts) {
            String candidate = BackendAddressMessage.selfHostCandidate(host);
            if (candidate != null && !candidates.contains(candidate)) candidates.add(candidate);
        }
        return List.copyOf(candidates);
    }

    /** Every host seen, public or not, oldest first. */
    synchronized List<String> hosts() {
        return List.copyOf(hosts);
    }

    /** The host in the latest message, or null before one was accepted. */
    synchronized String latestHost() {
        return latestHost;
    }

    synchronized BackendAddressMessage.ProxyPort portState() {
        return portState;
    }

    /** A new lifecycle tries again from the address the proxy named last. */
    synchronized void newLifecycle() {
        hosts.clear();
        if (latestHost != null) hosts.add(latestHost);
    }
}
