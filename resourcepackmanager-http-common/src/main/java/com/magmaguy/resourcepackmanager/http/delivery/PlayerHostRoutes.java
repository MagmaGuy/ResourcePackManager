package com.magmaguy.resourcepackmanager.http.delivery;

import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/**
 * Decides which client-claimed addresses may be put in a pack URL, so a player
 * can be sent the pack on the address they already reached.
 *
 * <p>A player who connected to {@code play.example.com:25565} can reach that
 * address by construction, which sidesteps public-IP detection and NAT hairpin
 * for them. But the address is only a claim from the client's handshake, and a
 * claim never makes this server open a connection of the claimant's choosing.
 * For each claim exactly one of these applies:</p>
 * <ol>
 *   <li><b>Already trusted.</b> It equals a route the server or its operator
 *       already established. Used without any request.</li>
 *   <li><b>Our own listener.</b> It is an IP literal (or {@code localhost}, or a
 *       local-network name whose every address qualifies) that is one of this
 *       machine's own addresses on a port a listener of this process is bound
 *       to ({@link LocalListeners}). A request is sent to exactly that address
 *       and must be seen arriving. On a listener that uses the PROXY protocol
 *       it is not used: no player reaches that listener without the front-end,
 *       and a request to it, from here or from outside, arrives without a
 *       header and is refused.</li>
 *   <li><b>Public.</b> A public IP literal or a name shaped like a public DNS
 *       name is never contacted from here. The outside checker requests it from
 *       the Internet under its own restrictions, and the request must be seen
 *       arriving.</li>
 *   <li><b>Refused.</b> Anything else, such as a private address that is not
 *       ours, is not contacted, not sent to the outside checker and not used.</li>
 * </ol>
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

    /**
     * @param checked true when a request was actually sent to the address and did not prove it,
     *                false when the address was turned down without one (not usable, not public,
     *                no outside checks left, or this server's own listener)
     */
    public record Entry(HostPort address, Trust trust, String detail, long atMillis, boolean checked) {
        public Entry(HostPort address, Trust trust, String detail, long atMillis) {
            this(address, trust, detail, atMillis, false);
        }
    }

    /** Looks a local-network name up. Only ever given names that are not public DNS names. */
    @FunctionalInterface
    interface LocalNameResolver {
        InetAddress[] resolve(String name) throws UnknownHostException;
    }

    private final RouteVerifier verifier;
    private final Executor io;
    private final RouteVerifier.OutsideProbe outsideProbe;
    private final LocalListeners listeners;
    private final Supplier<? extends Collection<String>> trustedAuthorities;
    private final PinnedTransport transport;
    private final LocalNameResolver resolver;
    private final Map<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    /** When to check a confirmed address again whose last check could not run. */
    private final Map<String, Long> postponed = new java.util.HashMap<>();
    /**
     * Raised by {@link #forgetAll()} and {@link #portUnserved(boolean)}; a check started before it
     * does not record its result.
     */
    private long generation;
    private final ArrayDeque<Long> checks = new ArrayDeque<>();
    private final ArrayDeque<Long> outsideChecks = new ArrayDeque<>();
    private volatile java.util.function.Consumer<Entry> onChecked;
    private volatile java.util.function.BooleanSupplier proxyProtocolListener = () -> false;
    private volatile java.util.function.BooleanSupplier portServed = () -> true;
    /** Addresses whose check a reload made stale while this server's port was not served. */
    private final Map<String, HostPort> waiting = new LinkedHashMap<>();

    /**
     * @param outsideProbe       checks public addresses from the Internet; may be null
     * @param listeners          the sockets this process accepts players on
     * @param trustedAuthorities {@code host:port} of routes already established as this server's
     */
    public PlayerHostRoutes(RouteVerifier verifier, Executor io, RouteVerifier.OutsideProbe outsideProbe,
                            LocalListeners listeners, Supplier<? extends Collection<String>> trustedAuthorities) {
        this(verifier, io, outsideProbe, listeners, trustedAuthorities, PinnedTransport.SOCKET,
                InetAddress::getAllByName);
    }

    PlayerHostRoutes(RouteVerifier verifier, Executor io, RouteVerifier.OutsideProbe outsideProbe,
                     LocalListeners listeners, Supplier<? extends Collection<String>> trustedAuthorities,
                     PinnedTransport transport, LocalNameResolver resolver) {
        this.verifier = verifier;
        this.io = io;
        this.outsideProbe = outsideProbe;
        this.listeners = listeners;
        this.trustedAuthorities = trustedAuthorities;
        this.transport = transport;
        this.resolver = resolver;
    }

    /** Sets a listener told the outcome of every finished check. Called on the I/O executor. */
    public void setOnChecked(java.util.function.Consumer<Entry> listener) {
        this.onChecked = listener;
    }

    /**
     * Says whether this server's listener uses the PROXY protocol. Such a listener only accepts
     * connections that a front-end sends with a PROXY header, so this server never sends a request
     * to it directly: the platform's decoder would refuse it and log the failure. Addresses are
     * then only confirmed by the outside check, whose request goes through the front-end, and this
     * server's own addresses are not used.
     */
    public void setProxyProtocolListener(java.util.function.BooleanSupplier listener) {
        this.proxyProtocolListener = listener == null ? () -> false : listener;
    }

    private boolean proxyProtocol() {
        try {
            return proxyProtocolListener.getAsBoolean();
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /**
     * Says whether this server's port serves pack requests right now. A reload can take it away
     * for a moment (BungeeCord binds new listeners, which carry no pack hosting until it attaches
     * again), and a check run then would fail for that reason alone. A check a reload made stale
     * is therefore run again only while the port is served; otherwise its address waits for
     * {@link #portServedAgain()}. Read while this object's lock is held, so the supplier must
     * neither block nor take a lock.
     */
    public void setPortServed(java.util.function.BooleanSupplier served) {
        this.portServed = served == null ? () -> true : served;
    }

    private boolean portServed() {
        try {
            return portServed.getAsBoolean();
        } catch (RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * This server's port stopped serving pack requests, as when its listener closes. A check
     * running now may have reached it without pack hosting, so its result is not recorded and the
     * address is checked again once the port is served.
     *
     * @param givenUp true when the port will not be served again without a restart or reload:
     *                addresses waiting for it are dropped, and their players use their backend's
     *                route as they do already
     */
    public synchronized void portUnserved(boolean givenUp) {
        generation++;
        if (givenUp) waiting.clear();
    }

    /** This server's port serves pack requests again: addresses a reload left waiting are checked. */
    public void portServedAgain() {
        List<HostPort> due;
        synchronized (this) {
            due = new ArrayList<>(waiting.values());
            waiting.clear();
        }
        for (HostPort address : due) start(address, true);
    }

    /** Whether a check of this address is still running. */
    public synchronized boolean isChecking(HostPort address) {
        Entry entry = address == null ? null : entries.get(address.authority());
        return entry != null && entry.trust() == Trust.CHECKING;
    }

    /** Starts a check of the address unless one is known or running. Never blocks. */
    public void prepare(HostPort address) {
        start(address, false);
    }

    /**
     * @param report true when an offer may be waiting on this address: a check that cannot start
     *               because none are left is then recorded and reported, so that offer is resent
     */
    private void start(HostPort address, boolean report) {
        if (address == null) return;
        long now = System.currentTimeMillis();
        long startedIn;
        Entry refused = null;
        Entry placeholder = null;
        synchronized (this) {
            Entry known = entries.get(address.authority());
            if (known != null && known.trust() == Trust.CHECKING && now - known.atMillis() < WINDOW_MILLIS) return;
            // A failed check may have been a passing condition, such as a proxy's connection throttle
            // refusing the check itself, so it is tried again sooner than a confirmed address is.
            long recheckAfter = known != null && known.trust() == Trust.UNTRUSTED ? RETRY_MILLIS : WINDOW_MILLIS;
            if (known != null && now - known.atMillis() < recheckAfter) return;
            if (now < postponed.getOrDefault(address.authority(), 0L)) return;
            postponed.remove(address.authority());
            // A confirmed address keeps serving while it is checked again.
            boolean refreshing = known != null && known.trust() == Trust.TRUSTED
                    && now - known.atMillis() < TRUST_MILLIS;
            if (budget(checks, MAX_CHECKS_PER_WINDOW, now)) {
                if (!refreshing) {
                    placeholder = new Entry(address, Trust.CHECKING, "check in progress", now);
                    put(placeholder);
                }
            } else {
                // Without a check its confirmation still stands, and nothing waits on it.
                if (!report || refreshing) return;
                refused = new Entry(address, Trust.UNTRUSTED, "not checked, because too many addresses were"
                        + " checked in the last few minutes; it is checked when a player joins on it later", now);
                put(refused);
            }
            startedIn = generation;
        }
        if (refused != null) {
            tell(refused);
            return;
        }
        Entry ownPlaceholder = placeholder;
        try {
            io.execute(() -> check(address, startedIn, ownPlaceholder));
        } catch (RejectedExecutionException shuttingDown) {
            // Only its own mark goes: a confirmed address being checked again stays confirmed.
            synchronized (this) {
                if (ownPlaceholder != null && entries.get(address.authority()) == ownPlaceholder) {
                    entries.remove(address.authority());
                }
            }
        }
    }

    /**
     * Forgets every address and what its check found, after the platform reloaded settings that
     * decide whether a request can reach this server, such as the PROXY protocol. Each address is
     * checked again the next time a player joins on it.
     */
    public synchronized void forgetAll() {
        entries.clear();
        postponed.clear();
        generation++;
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

    /** What may be done about one claim. Decided before anything is sent anywhere. */
    enum Step {TRUST, LOCAL, OUTSIDE, REFUSE}

    record Plan(Step step, InetSocketAddress ownListener, boolean outsideAllowed, String detail) {
    }

    /**
     * Sorts a claim into what may be done about it. Sends nothing; the only lookup it can make
     * is of a local-network name, whose result is used only if every address is this server's.
     */
    Plan plan(HostPort address) {
        if (isTrustedRoute(address)) {
            return new Plan(Step.TRUST, null, false, "it is a route this server already confirmed");
        }
        String host = address.host();
        switch (NetAddresses.kind(host)) {
            case LITERAL: {
                InetAddress literal = NetAddresses.literal(host);
                boolean isPublic = NetAddresses.isPublic(literal);
                if (owns(literal, address.port())) {
                    return new Plan(Step.LOCAL, new InetSocketAddress(literal, address.port()), isPublic, null);
                }
                if (isPublic) return new Plan(Step.OUTSIDE, null, true, null);
                return new Plan(Step.REFUSE, null, false,
                        "a private address and port this server does not itself listen on; not contacted");
            }
            case LOCALHOST: {
                for (byte[] loopback : new byte[][]{{127, 0, 0, 1},
                        {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1}}) {
                    try {
                        InetAddress candidate = InetAddress.getByAddress(loopback);
                        if (owns(candidate, address.port())) {
                            return new Plan(Step.LOCAL, new InetSocketAddress(candidate, address.port()), false, null);
                        }
                    } catch (UnknownHostException impossible) {
                        // Fixed-length literals.
                    }
                }
                return new Plan(Step.REFUSE, null, false, "this server does not listen on localhost at that port");
            }
            case PRIVATE_NAME: {
                InetAddress[] resolved;
                try {
                    resolved = resolver.resolve(host);
                } catch (UnknownHostException | RuntimeException unknown) {
                    return new Plan(Step.REFUSE, null, false, "a local name this server cannot look up; not contacted");
                }
                if (resolved == null || resolved.length == 0) {
                    return new Plan(Step.REFUSE, null, false, "a local name this server cannot look up; not contacted");
                }
                // Every address the name has must be ours; the request then goes to the address,
                // not to the name, so a second lookup cannot send it elsewhere.
                for (InetAddress candidate : resolved) {
                    if (!owns(candidate, address.port())) {
                        return new Plan(Step.REFUSE, null, false,
                                "a local name that does not lead only to this server; not contacted");
                    }
                }
                return new Plan(Step.LOCAL, new InetSocketAddress(resolved[0], address.port()), false, null);
            }
            case PUBLIC_NAME:
                return new Plan(Step.OUTSIDE, null, true, null);
            default:
                return new Plan(Step.REFUSE, null, false, "not a usable address");
        }
    }

    private boolean owns(InetAddress candidate, int port) {
        return listeners != null && listeners.owns(candidate, port);
    }

    private boolean isTrustedRoute(HostPort address) {
        if (trustedAuthorities == null) return false;
        try {
            Collection<String> trusted = trustedAuthorities.get();
            return trusted != null && trusted.contains(address.authority());
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /** @param placeholder the "check in progress" entry this check put, or null when it put none */
    private void check(HostPort address, long startedIn, Entry placeholder) {
        Entry outcome;
        try {
            outcome = carryOut(address, plan(address));
        } catch (RuntimeException failure) {
            outcome = entry(address, Trust.UNTRUSTED, "the check could not run");
        }
        boolean stale;
        boolean held = false;
        synchronized (this) {
            // Settings changed while it ran (a proxy reload): its answer may no longer hold.
            stale = startedIn != generation;
            if (stale && placeholder != null && entries.get(address.authority()) == placeholder) {
                // Its own "in progress" mark would keep the check it is replaced by from starting.
                entries.remove(address.authority());
            }
            if (!stale) {
                put(outcome);
            } else if (!portServed()) {
                // Checked once the port is served again; a check now would fail for that alone.
                waiting.put(address.authority(), address);
                while (waiting.size() > MAX_ENTRIES) waiting.remove(waiting.keySet().iterator().next());
                held = true;
            }
        }
        if (stale) {
            // Check again under the new settings; that check tells the listener when it finishes.
            if (!held) start(address, true);
            return;
        }
        tell(outcome);
    }

    private void tell(Entry outcome) {
        java.util.function.Consumer<Entry> listener = onChecked;
        if (listener != null) {
            try {
                listener.accept(outcome);
            } catch (RuntimeException ignored) {
                // A listener failure must not lose the result of the check.
            }
        }
    }

    private Entry carryOut(HostPort address, Plan plan) {
        switch (plan.step()) {
            case TRUST:
                return entry(address, Trust.TRUSTED, plan.detail());
            case REFUSE:
                return entry(address, Trust.UNTRUSTED, plan.detail());
            case LOCAL:
                if (proxyProtocol()) {
                    // No player arrives on this listener without the front-end, and a check sent to it
                    // from outside would arrive without a header too, so neither can pass.
                    return entry(address, Trust.UNTRUSTED, "this server's own listener, which only accepts"
                            + " connections that carry a PROXY header from a front-end, so it is not requested"
                            + " directly");
                }
                if (verifier.reachesThisServer(plan.ownListener(), GamePortPackService.VERIFY_PREFIX, transport,
                        SELF_CHECK_TIMEOUT_MILLIS)) {
                    return entry(address, Trust.TRUSTED, "a request to this server's own listener arrived");
                }
                if (!plan.outsideAllowed()) {
                    return new Entry(address, Trust.UNTRUSTED,
                            "a request to this server's own listener was not answered as a pack request",
                            System.currentTimeMillis(), true);
                }
                // This server's own request did not arrive, so an earlier confirmation is not kept.
                return outside(address, false);
            case OUTSIDE:
                return outside(address, true);
            default:
                return entry(address, Trust.UNTRUSTED, "not a usable address");
        }
    }

    /**
     * Has the outside checker request a public address. This server sends nothing to it itself.
     *
     * @param keepConfirmed whether an earlier confirmation stands when this check cannot run
     */
    private Entry outside(HostPort address, boolean keepConfirmed) {
        if (outsideProbe == null) {
            return entry(address, Trust.UNTRUSTED, "a public address, and no outside check is available");
        }
        if (!outsideBudget()) {
            Entry unchecked = entry(address, Trust.UNTRUSTED, "a public address; outside checks are used up for now");
            return keepConfirmed ? notRun(unchecked) : unchecked;
        }
        String base = address.httpBase();
        RouteVerifier.Result result = verifier.verifyFromOutside(
                nonce -> base + GamePortPackService.VERIFY_PREFIX + nonce, outsideProbe, proxyProtocol());
        boolean verified = result.outcome() == RouteVerifier.Outcome.VERIFIED;
        // Checked only when the request got as far as the address: a name that does not resolve, an
        // address that is not public, or an outside checker that could not run says nothing about it.
        Entry found = new Entry(address, verified ? Trust.TRUSTED : Trust.UNTRUSTED, result.detail(),
                System.currentTimeMillis(), !verified && result.reachedAddress());
        return keepConfirmed && result.outcome() == RouteVerifier.Outcome.UNKNOWN ? notRun(found) : found;
    }

    /**
     * A check that could not run says nothing against an address, so what an earlier one confirmed
     * stands for as long as it would have anyway.
     *
     * @param otherwise what to record for an address that was not confirmed
     */
    private synchronized Entry notRun(Entry otherwise) {
        String authority = otherwise.address().authority();
        Entry known = entries.get(authority);
        long now = System.currentTimeMillis();
        if (known == null || known.trust() != Trust.TRUSTED || now - known.atMillis() >= TRUST_MILLIS) return otherwise;
        postponed.put(authority, Math.min(now + WINDOW_MILLIS, known.atMillis() + TRUST_MILLIS));
        return known;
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
            postponed.remove(eldest);
        }
    }

    private static Entry entry(HostPort address, Trust trust, String detail) {
        return new Entry(address, trust, detail, System.currentTimeMillis());
    }
}
