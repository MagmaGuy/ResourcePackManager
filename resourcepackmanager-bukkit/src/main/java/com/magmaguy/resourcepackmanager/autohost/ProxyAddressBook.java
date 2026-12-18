package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The addresses proxies list for this backend, from their signed {@link BackendAddressMessage}s.
 *
 * <p>Two load-balanced proxies can list different public hosts for the same backend, and each
 * sends its host on every join. Only a host not seen before counts as new, so alternating
 * messages do not restart the self-host retries; two spellings of one host are one host. Every host
 * seen stays a candidate, up to {@link #MAX_HOSTS}, with what its latest message said about the
 * proxy's port. A new lifecycle ({@code /rspm reload}) keeps only the latest host.</p>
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

    /** One host as a proxy first sent it, and what the latest message naming it said about the proxy's port. */
    private record Listed(String host, BackendAddressMessage.ProxyPort port) {
    }

    private Held held;
    /**
     * Hosts seen, in the order they first arrived, keyed by their self-host candidate form, or the lowercased
     * host when they are not public, so two spellings of one host share a slot.
     */
    private final Map<String, Listed> hosts = new LinkedHashMap<>();
    private String latestHost;
    private BackendAddressMessage.ProxyPort latestPort = BackendAddressMessage.ProxyPort.UNKNOWN;

    synchronized Outcome offer(UUID player, String payload, String networkKey, long nowMillis) {
        if (networkKey == null || networkKey.isBlank()) {
            if (payload == null || payload.length() > MAX_HELD_CHARS) return Outcome.REJECTED;
            held = new Held(player, payload);
            return Outcome.HELD;
        }
        BackendAddressMessage message = BackendAddressMessage.decode(payload, networkKey, player, nowMillis);
        if (message == null) return Outcome.REJECTED;
        String host = message.host();
        latestHost = host;
        latestPort = message.proxyPort();
        String key = key(host);
        Listed known = hosts.get(key);
        if (known != null) {
            hosts.put(key, new Listed(known.host(), message.proxyPort()));
            return Outcome.KNOWN;
        }
        if (hosts.size() >= MAX_HOSTS) return Outcome.FULL;
        hosts.put(key, new Listed(host, message.proxyPort()));
        return BackendAddressMessage.selfHostCandidate(host) == null ? Outcome.NOT_PUBLIC : Outcome.NEW_CANDIDATE;
    }

    private static String key(String host) {
        String candidate = BackendAddressMessage.selfHostCandidate(host);
        return candidate != null ? candidate : String.valueOf(host).trim().toLowerCase(Locale.ROOT);
    }

    /** Forgets a message still waiting for the key; the plugin is shutting down. */
    synchronized void dropHeld() {
        held = null;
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
        for (Listed listed : hosts.values()) {
            String candidate = BackendAddressMessage.selfHostCandidate(listed.host());
            if (candidate != null && !candidates.contains(candidate)) candidates.add(candidate);
        }
        return List.copyOf(candidates);
    }

    /** Every host seen, public or not, oldest first. */
    synchronized List<String> hosts() {
        return hosts.values().stream().map(Listed::host).toList();
    }

    /** The host in the latest message, or null before one was accepted. */
    synchronized String latestHost() {
        return latestHost;
    }

    /**
     * What the proxies say about their own ports: NOT_VERIFIED when any proxy's check failed, VERIFIED when every
     * proxy with a check result passed, and UNKNOWN when none has a result yet. Kept per host, so the answer does
     * not depend on which proxy's player joined last.
     */
    synchronized BackendAddressMessage.ProxyPort portState() {
        boolean verified = false;
        for (Listed listed : hosts.values()) {
            if (listed.port() == BackendAddressMessage.ProxyPort.NOT_VERIFIED) return BackendAddressMessage.ProxyPort.NOT_VERIFIED;
            if (listed.port() == BackendAddressMessage.ProxyPort.VERIFIED) verified = true;
        }
        return verified ? BackendAddressMessage.ProxyPort.VERIFIED : BackendAddressMessage.ProxyPort.UNKNOWN;
    }

    /** A new lifecycle tries again from the address the proxy named last. */
    synchronized void newLifecycle() {
        if (latestHost == null) return;
        String key = key(latestHost);
        // A host that came when the book was full was never kept; the new lifecycle starts from it all the same.
        Listed latest = hosts.getOrDefault(key, new Listed(latestHost, latestPort));
        hosts.clear();
        hosts.put(key, latest);
    }
}
