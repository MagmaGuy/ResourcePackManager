package com.magmaguy.resourcepackmanager.http.delivery;

import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Remembers which client-claimed addresses were shown to lead to this server's
 * game port, so a player can be sent a pack URL on the address they already
 * reached.
 *
 * <p>A player who connected to {@code play.example.com:25565} can reach that
 * address by construction, which sidesteps public-IP detection and NAT
 * hairpin for them. But the address is only a claim from the client's
 * handshake, so it is used only after a request this server sent to it (or,
 * failing that, one sent by the outside probe) was seen arriving on this
 * server's own game port. An address that fails that check is never put in a
 * URL.</p>
 *
 * <p>Work is bounded: a fixed number of remembered addresses, a fixed number
 * of new checks per window, and one check per address per window.</p>
 */
public final class PlayerHostRoutes {

    static final int MAX_ENTRIES = 64;
    static final int MAX_CHECKS_PER_WINDOW = 20;
    static final int MAX_OUTSIDE_CHECKS_PER_WINDOW = 6;
    static final long WINDOW_MILLIS = 10L * 60L * 1000L;
    /** A confirmed address stays usable this long; it is checked again when used after a window. */
    static final long TRUST_MILLIS = 6L * 60L * 60L * 1000L;
    /** How soon an address that failed its check may be checked again. */
    static final long RETRY_MILLIS = 60L * 1000L;
    private static final int SELF_CHECK_TIMEOUT_MILLIS = 1_500;

    public enum Trust {CHECKING, TRUSTED, UNTRUSTED}

    public record Entry(HostPort address, Trust trust, String detail, long atMillis) {
    }

    private final RouteVerifier verifier;
    private final Executor io;
    private final RouteVerifier.OutsideProbe outsideProbe;
    private final Map<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final ArrayDeque<Long> checks = new ArrayDeque<>();
    private final ArrayDeque<Long> outsideChecks = new ArrayDeque<>();
    private volatile java.util.function.Consumer<Entry> onChecked;

    /**
     * @param outsideProbe used when this server cannot reach the address itself; may be null
     */
    public PlayerHostRoutes(RouteVerifier verifier, Executor io, RouteVerifier.OutsideProbe outsideProbe) {
        this.verifier = verifier;
        this.io = io;
        this.outsideProbe = outsideProbe;
    }

    /** Sets a listener told the outcome of every finished check. Called on the I/O executor. */
    public void setOnChecked(java.util.function.Consumer<Entry> listener) {
        this.onChecked = listener;
    }

    /** Whether a check of this address is still running. */
    public synchronized boolean isChecking(HostPort address) {
        Entry entry = address == null ? null : entries.get(address.authority());
        return entry != null && entry.trust() == Trust.CHECKING;
    }

    /** Starts a check of the address unless one is known or running. Never blocks. */
    public void prepare(HostPort address) {
        if (address == null) return;
        long now = System.currentTimeMillis();
        synchronized (this) {
            Entry known = entries.get(address.authority());
            if (known != null && known.trust() == Trust.CHECKING && now - known.atMillis() < WINDOW_MILLIS) return;
            // A failed check may have been a passing condition, such as a proxy's connection throttle
            // refusing the check itself, so it is tried again sooner than a confirmed address is.
            long recheckAfter = known != null && known.trust() == Trust.UNTRUSTED ? RETRY_MILLIS : WINDOW_MILLIS;
            if (known != null && now - known.atMillis() < recheckAfter) return;
            if (!budget(checks, MAX_CHECKS_PER_WINDOW, now)) return;
            // A confirmed address keeps serving while it is checked again.
            boolean refreshing = known != null && known.trust() == Trust.TRUSTED
                    && now - known.atMillis() < TRUST_MILLIS;
            if (!refreshing) put(new Entry(address, Trust.CHECKING, "check in progress", now));
        }
        try {
            io.execute(() -> check(address));
        } catch (RejectedExecutionException shuttingDown) {
            synchronized (this) {
                entries.remove(address.authority());
            }
        }
    }

    /** The URL prefix for this address when it was shown to reach this server, otherwise null. */
    public synchronized String trustedBase(HostPort address) {
        if (address == null) return null;
        Entry entry = entries.get(address.authority());
        if (entry == null || entry.trust() != Trust.TRUSTED) return null;
        if (System.currentTimeMillis() - entry.atMillis() >= TRUST_MILLIS) return null;
        return address.httpBase();
    }

    public synchronized List<Entry> snapshot() {
        return new ArrayList<>(entries.values());
    }

    private void check(HostPort address) {
        String base = address.httpBase();
        Entry outcome;
        try {
            if (verifier.reachesThisServer(nonce -> base + GamePortPackService.VERIFY_PREFIX + nonce,
                    SELF_CHECK_TIMEOUT_MILLIS)) {
                outcome = entry(address, Trust.TRUSTED, "a request to it arrived on this server");
            } else if (outsideProbe != null && outsideBudget()) {
                RouteVerifier.Result result = verifier.verifyFromOutside(
                        nonce -> base + GamePortPackService.VERIFY_PREFIX + nonce, outsideProbe);
                outcome = entry(address,
                        result.outcome() == RouteVerifier.Outcome.VERIFIED ? Trust.TRUSTED : Trust.UNTRUSTED,
                        result.detail());
            } else {
                outcome = entry(address, Trust.UNTRUSTED, "a request to it did not arrive on this server");
            }
        } catch (RuntimeException failure) {
            outcome = entry(address, Trust.UNTRUSTED, "the check failed");
        }
        synchronized (this) {
            put(outcome);
        }
        java.util.function.Consumer<Entry> listener = onChecked;
        if (listener != null) {
            try {
                listener.accept(outcome);
            } catch (RuntimeException ignored) {
                // A listener failure must not lose the result of the check.
            }
        }
    }

    private synchronized boolean outsideBudget() {
        return budget(outsideChecks, MAX_OUTSIDE_CHECKS_PER_WINDOW, System.currentTimeMillis());
    }

    private static boolean budget(ArrayDeque<Long> window, int limit, long now) {
        while (!window.isEmpty() && now - window.peekFirst() > WINDOW_MILLIS) window.removeFirst();
        if (window.size() >= limit) return false;
        window.addLast(now);
        return true;
    }

    private void put(Entry entry) {
        entries.put(entry.address().authority(), entry);
        while (entries.size() > MAX_ENTRIES) {
            String eldest = entries.keySet().iterator().next();
            entries.remove(eldest);
        }
    }

    private static Entry entry(HostPort address, Trust trust, String detail) {
        return new Entry(address, trust, detail, System.currentTimeMillis());
    }
}
