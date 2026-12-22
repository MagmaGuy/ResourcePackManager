package com.magmaguy.resourcepackmanager.http.delivery;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Owns each player's resource pack delivery: which route the pack went out on, what the client
 * reported, and what to send next. It is the only place that decides a send.
 *
 * <p>Every route in a player's list serves the same pack with the same SHA-1, so moving a client
 * from one route to another never changes what it ends up with. A route that failed for a client is
 * not offered to that client again in the same session; the last route left gets a bounded number of
 * plain retries. A client that declined is not asked again for the same pack, and a client whose
 * resource reload failed is not sent the same bytes again.</p>
 *
 * <p>A send that follows a failure is not carried out on the spot: the session enters
 * {@link Phase#PENDING_SEND} and the caller gets a {@link Pending} with the session's current
 * attempt. Likewise, when every route has failed the session enters
 * {@link Phase#AWAITING_ALTERNATE} and the caller gets an {@link Exhausted} with its attempt. The
 * caller comes back later with {@link #dispatch} or {@link #resume}, passing that attempt and the
 * routes as they are then; anything that happened to the session in between (a success, a decline,
 * another send, a new pack, the player leaving) changed the attempt, and the late call does
 * nothing. Attempts come from one sequence for every session, so a token never matches a later
 * session either.</p>
 *
 * <p>Pure state: no scheduling and no I/O. The caller feeds it the client's status reports, the
 * routes available and the clock, and carries out the decisions.</p>
 */
public final class ClientDeliveries {

    /** Sends per player session, across all routes. */
    public static final int MAX_SENDS = 6;
    /** Plain retries of the only route left. */
    public static final int MAX_SAME_ROUTE_RETRIES = 2;
    private static final long STALL_BASE_MILLIS = 60_000L;
    private static final long STALL_BYTES_PER_SECOND = 40L * 1024L;
    private static final long STALL_MAX_MILLIS = 20L * 60L * 1000L;
    /** After a self-served download broke off, how long the client gets to report or reconnect. */
    private static final long ABORTED_GRACE_MILLIS = 45_000L;
    private static final int RECENT_EVENTS = 12;

    /** One way of fetching the pack. {@code selfServed} routes report download progress. */
    public record Route(String id, String label, String url, boolean selfServed) {
    }

    public sealed interface Decision permits Send, Pending, Exhausted, Stop, NoAction {
    }

    /** Send the pack on this route now. The session already counts it as sent. */
    public record Send(Route route, int sendNumber, String reason) implements Decision {
    }

    /**
     * A send is decided but not yet carried out: the client just reported a failure and is not ready
     * for the next push on the same tick. Call {@link #dispatch} with this attempt after a delay.
     */
    public record Pending(long attempt, String reason) implements Decision {
    }

    /**
     * Every route offered so far has failed for this client and sends remain. The caller may prepare
     * another route; either way it calls {@link #resume} with this attempt once it is done.
     */
    public record Exhausted(long attempt, String lastFailure) implements Decision {
    }

    /** Stop sending to this player. {@code warn} marks an outcome an admin should hear about. */
    public record Stop(String reason, boolean warn) implements Decision {
    }

    /** Nothing to do. */
    public record NoAction() implements Decision {
    }

    /** Per-route counters for {@code /rspm status}. */
    public record RouteStats(String label, int offered, int loaded, int failed, int stalled, int declined) {
    }

    /** Where a player's delivery stands. */
    public enum Phase {
        /** Sent; the client has not answered yet. */
        OFFERED,
        /** The client accepted and is downloading: the only phase checked for stalls. */
        ACCEPTED,
        /** Downloaded; the client is loading it. */
        DOWNLOADED,
        LOADED,
        DECLINED,
        /** Downloaded but the client failed to load it. */
        RELOAD_FAILED,
        /** Every send this session allows was used, or the download stalled twice. */
        GAVE_UP,
        /** A send is decided and waits for {@link #dispatch}. */
        PENDING_SEND,
        /** Every route failed; the caller is preparing another and will {@link #resume}. */
        AWAITING_ALTERNATE
    }

    private static final class Session {
        final String sha1;
        long packSize;
        List<Route> routes = List.of();
        final Set<String> failedRoutes = new HashSet<>();
        /** URLs of the routes that failed: the same endpoint under another route id has failed as well. */
        final Set<String> failedUrls = new HashSet<>();
        Route current;
        Phase phase = Phase.OFFERED;
        long phaseSinceMillis;
        /** When the download was first seen broken off, or -1 while it is not. */
        long brokenOffSinceMillis = -1L;
        long attempt;
        int sends;
        int sameRouteRetries;
        boolean stalledOnce;
        boolean askedForAlternate;
        /** What {@link Phase#PENDING_SEND} decided: this route, as a plain retry or as the next route. */
        Route pendingRoute;
        boolean pendingRetry;
        String pendingReason;
        /**
         * The route a retry is owed on, when that route was not there at the moment the retry was due. The
         * server's own address is withdrawn while an unchanged pack is verified again; the retry goes out when
         * the route is back.
         */
        Route owedRetry;

        Session(String sha1) {
            this.sha1 = sha1;
        }
    }

    private static final class Counters {
        int offered, loaded, failed, stalled, declined;
    }

    private enum ChoiceKind {ROUTE, EXHAUST, WAIT, STOP}

    private record Choice(ChoiceKind kind, Route route, boolean retry, String stopReason) {
    }

    private final Map<UUID, Session> sessions = new HashMap<>();
    /** Pack hash each player declined this session. */
    private final Map<UUID, String> declined = new HashMap<>();
    private final Map<String, Counters> counters = new LinkedHashMap<>();
    private final ArrayDeque<String> recentEvents = new ArrayDeque<>();
    private long attemptSequence;

    /**
     * Offers the pack to a player.
     *
     * <p>A new pack, or a player with no delivery yet, starts a session and is sent the pack on the first
     * route. For the pack already being delivered, an automatic offer works like {@link #refresh}, except
     * that a download whose route disappeared moves to another route at once.</p>
     *
     * @param automatic false when someone asked for the pack: a fresh session whatever this client
     *                  reported before, including a decline
     */
    public synchronized Decision offer(UUID player, String sha1, long packSize, List<Route> routes,
                                       boolean automatic, long nowMillis) {
        if (player == null || sha1 == null || routes == null || routes.isEmpty()) return new NoAction();
        if (!automatic) declined.remove(player);
        else if (sha1.equals(declined.get(player))) {
            return new Stop("declined this pack earlier in the session", false);
        }
        Session session = sessions.get(player);
        if (!automatic || session == null || !sha1.equals(session.sha1)) {
            session = new Session(sha1);
            sessions.put(player, session);
            session.routes = List.copyOf(routes);
            session.packSize = packSize;
            return first(session, nowMillis);
        }
        return update(session, routes, packSize, nowMillis, true);
    }

    /**
     * The routes to this player's pack changed. Updates the list the next fallback is chosen from,
     * without pushing anything to a client that has the pack or is fetching it. A session that is
     * waiting for a route ({@link Phase#AWAITING_ALTERNATE}, or {@link Phase#GAVE_UP} with sends left)
     * gets a {@link Pending} send on a route it has not tried. Starts no session: a player without one is
     * the caller's to {@link #offer}.
     */
    public synchronized Decision refresh(UUID player, String sha1, long packSize, List<Route> routes,
                                         long nowMillis) {
        Session session = live(player, sha1);
        if (session == null || routes == null) return new NoAction();
        return update(session, routes, packSize, nowMillis, false);
    }

    /** Feeds a client status report. Names are those of Bukkit's resource pack status enum. */
    public synchronized Decision status(UUID player, String playerName, String status, String sha1,
                                        List<Route> routes, long nowMillis) {
        Session session = live(player, sha1);
        if (session == null || session.current == null || status == null) return new NoAction();
        if (routes != null) session.routes = List.copyOf(routes);
        Phase phase = session.phase;
        switch (status) {
            case "ACCEPTED" -> {
                if (phase != Phase.OFFERED) return new NoAction();
                enter(session, Phase.ACCEPTED, nowMillis);
                return new NoAction();
            }
            case "DOWNLOADED" -> {
                if (!in(phase, Phase.OFFERED, Phase.ACCEPTED, Phase.PENDING_SEND, Phase.AWAITING_ALTERNATE,
                        Phase.GAVE_UP)) return new NoAction();
                enter(session, Phase.DOWNLOADED, nowMillis);
                return new NoAction();
            }
            case "SUCCESSFULLY_LOADED" -> {
                if (!in(phase, Phase.OFFERED, Phase.ACCEPTED, Phase.DOWNLOADED, Phase.PENDING_SEND,
                        Phase.AWAITING_ALTERNATE, Phase.GAVE_UP)) return new NoAction();
                enter(session, Phase.LOADED, nowMillis);
                counter(session.current).loaded++;
                return new NoAction();
            }
            case "DECLINED" -> {
                if (phase != Phase.OFFERED) return new NoAction();
                enter(session, Phase.DECLINED, nowMillis);
                declined.put(player, session.sha1);
                counter(session.current).declined++;
                return new Stop("declined", false);
            }
            case "FAILED_RELOAD" -> {
                if (!in(phase, Phase.OFFERED, Phase.ACCEPTED, Phase.DOWNLOADED, Phase.PENDING_SEND,
                        Phase.AWAITING_ALTERNATE, Phase.GAVE_UP)) return new NoAction();
                enter(session, Phase.RELOAD_FAILED, nowMillis);
                counter(session.current).failed++;
                remember(playerName + ": resource reload failed after download via " + session.current.label());
                return new Stop("the client downloaded the pack but failed to load it;"
                        + " its latest.log has the reload error", true);
            }
            case "FAILED_DOWNLOAD", "INVALID_URL" -> {
                if (!in(phase, Phase.OFFERED, Phase.ACCEPTED)) return new NoAction();
                counter(session.current).failed++;
                remember(playerName + ": " + status + " via " + session.current.label());
                return routeFailed(session, nowMillis, status);
            }
            case "DISCARDED" -> {
                // Another pack push replaced ours; the route is not at fault.
                if (!in(phase, Phase.OFFERED, Phase.ACCEPTED, Phase.DOWNLOADED)) return new NoAction();
                if (session.sameRouteRetries >= MAX_SAME_ROUTE_RETRIES || session.sends >= MAX_SENDS) {
                    enter(session, Phase.GAVE_UP, nowMillis);
                    return new Stop("the client keeps discarding the pack", true);
                }
                session.sameRouteRetries++;
                return pending(session, session.current, true, "DISCARDED", nowMillis);
            }
            default -> {
                return new NoAction();
            }
        }
    }

    /**
     * Checks one player for a download that stopped moving.
     *
     * @param progressing whether a self-served download by this player moved bytes recently
     * @param aborted     whether this player's latest self-served download ended incomplete
     */
    public synchronized Decision tick(UUID player, String playerName, String sha1, List<Route> routes,
                                      long nowMillis, boolean progressing, boolean aborted) {
        Session session = live(player, sha1);
        if (session == null || session.current == null || session.phase != Phase.ACCEPTED) return new NoAction();
        long waited = nowMillis - session.phaseSinceMillis;
        boolean stalled;
        if (session.current.selfServed()) {
            if (progressing || !aborted) session.brokenOffSinceMillis = -1L;
            else if (session.brokenOffSinceMillis < 0) session.brokenOffSinceMillis = nowMillis;
            if (progressing) return new NoAction();
            stalled = aborted ? nowMillis - session.brokenOffSinceMillis > ABORTED_GRACE_MILLIS
                    : waited > stallLimit(session);
        } else {
            stalled = waited > stallLimit(session);
        }
        if (!stalled) return new NoAction();
        if (routes != null) session.routes = List.copyOf(routes);
        counter(session.current).stalled++;
        remember(playerName + ": download stalled via " + session.current.label());
        if (session.stalledOnce) {
            enter(session, Phase.GAVE_UP, nowMillis);
            return new Stop("the download stalled twice", true);
        }
        session.stalledOnce = true;
        return routeFailed(session, nowMillis, "STALLED");
    }

    /**
     * Carries out a {@link Pending} send. Does nothing unless that decision is still the session's
     * current one. The route is chosen again from {@code routes}: one that failed or disappeared
     * meanwhile is not used, and a route that turned up beats a plain retry.
     */
    public synchronized Decision dispatch(UUID player, long attempt, String sha1, List<Route> routes,
                                          long nowMillis) {
        Session session = live(player, sha1);
        if (session == null || session.attempt != attempt || session.phase != Phase.PENDING_SEND) {
            return new NoAction();
        }
        if (routes != null) session.routes = List.copyOf(routes);
        String reason = session.pendingReason;
        if (session.sends >= MAX_SENDS) {
            enter(session, Phase.GAVE_UP, nowMillis);
            return new Stop("delivery failed " + session.sends + " times", true);
        }
        // The route as it is listed at this moment: it can have come back under another id, or with another URL.
        Route planned = listedNow(session, session.pendingRoute);
        Route usable = firstUsable(session);
        if (session.pendingRetry) {
            if (usable != null && (planned == null || !usable.id().equals(planned.id()))) {
                return send(session, usable, nowMillis, reason);
            }
            if (planned != null) return send(session, planned, nowMillis, reason);
        } else {
            if (planned != null && !failed(session, planned)) return send(session, planned, nowMillis, reason);
            if (usable != null) return send(session, usable, nowMillis, reason);
        }
        // What was decided is no longer possible: decide again, now. A retry that did not go out was counted
        // when it was decided and is given back.
        if (session.pendingRetry) session.sameRouteRetries = Math.max(0, session.sameRouteRetries - 1);
        Choice choice = choose(session, reason);
        return switch (choice.kind()) {
            case ROUTE -> {
                if (choice.retry()) session.sameRouteRetries++;
                yield send(session, choice.route(), nowMillis, reason);
            }
            case EXHAUST -> exhaust(session, reason, nowMillis);
            case WAIT -> awaitRoute(session, choice.route(), nowMillis);
            case STOP -> giveUp(session, choice.stopReason(), nowMillis);
        };
    }

    /**
     * The caller is back from an {@link Exhausted}, with or without a new route. Does nothing unless the
     * session is still waiting on that attempt. Otherwise the fallback is chosen from {@code routes}: a
     * route not yet tried, else a bounded retry of the last one; it is {@link Pending} like any send
     * after a failure.
     */
    public synchronized Decision resume(UUID player, long attempt, String sha1, List<Route> routes,
                                        long nowMillis) {
        Session session = live(player, sha1);
        if (session == null || session.attempt != attempt || session.phase != Phase.AWAITING_ALTERNATE) {
            return new NoAction();
        }
        if (routes != null) session.routes = List.copyOf(routes);
        return decide(session, "no other route", nowMillis);
    }

    /** Players whose download is in progress, for the stall check. */
    public synchronized List<UUID> downloading() {
        List<UUID> result = new ArrayList<>();
        for (Map.Entry<UUID, Session> session : sessions.entrySet()) {
            if (session.getValue().phase == Phase.ACCEPTED) result.add(session.getKey());
        }
        return result;
    }

    /** The route a player's pack was last sent on, or null. */
    public synchronized Route currentRoute(UUID player) {
        Session session = sessions.get(player);
        return session == null ? null : session.current;
    }

    /** Where a player's delivery stands, or null without one. */
    public synchronized Phase phase(UUID player) {
        Session session = sessions.get(player);
        return session == null ? null : session.phase;
    }

    /** The attempt a {@link Pending} or {@link Exhausted} for this player would carry now, or -1. */
    public synchronized long attempt(UUID player) {
        Session session = sessions.get(player);
        return session == null ? -1 : session.attempt;
    }

    /** Forgets a player's delivery state and any decline; call when they leave. */
    public synchronized void forget(UUID player) {
        sessions.remove(player);
        declined.remove(player);
    }

    /**
     * Forgets every delivery but keeps declines, so the pack is offered afresh to everyone who
     * did not turn it down. Used when the plugin reloads: an admin running a reload expects the
     * pack to be sent again, and a player who declined expects not to be asked again.
     */
    public synchronized void restart() {
        sessions.clear();
    }

    public synchronized List<RouteStats> stats() {
        List<RouteStats> result = new ArrayList<>();
        for (Map.Entry<String, Counters> entry : counters.entrySet()) {
            Counters c = entry.getValue();
            result.add(new RouteStats(entry.getKey(), c.offered, c.loaded, c.failed, c.stalled, c.declined));
        }
        return result;
    }

    public synchronized List<String> recentFailures() {
        return new ArrayList<>(recentEvents);
    }

    /**
     * This player's session for the pack {@code sha1}. A session for another pack belongs to a pack that
     * was replaced: it is dropped, and whatever was pending for it with it.
     */
    private Session live(UUID player, String sha1) {
        Session session = sessions.get(player);
        if (session == null || sha1 == null) return null;
        if (!sha1.equals(session.sha1)) {
            sessions.remove(player);
            return null;
        }
        return session;
    }

    /** A new route list for a session of the same pack: see {@link #offer} and {@link #refresh}. */
    private Decision update(Session session, List<Route> routes, long packSize, long nowMillis, boolean offer) {
        session.routes = List.copyOf(routes);
        if (packSize > 0) session.packSize = packSize;
        switch (session.phase) {
            case OFFERED, ACCEPTED, DOWNLOADED -> {
                // The pack is on its way. Whatever it went out on stays in use; a route that appeared since is
                // what the client falls back on if this download fails.
                if (listed(session, session.current)) return new NoAction();
                // A route can come back under another id for the same URL: a player's own address is confirmed
                // first, then the server's address turns out to be that very endpoint. The client is fetching the
                // same bytes from the same place, so the download carries on under the route's new id.
                Route renamed = sameUrl(session.routes, session.current, session);
                if (renamed != null) {
                    session.current = renamed;
                    return new NoAction();
                }
                if (!offer) return new NoAction();
                Route usable = firstUsable(session);
                if (usable == null || session.sends >= MAX_SENDS) return new NoAction();
                return send(session, usable, nowMillis, "route withdrawn");
            }
            case RELOAD_FAILED -> {
                return offer ? new Stop("this client already failed to load this pack", false) : new NoAction();
            }
            case AWAITING_ALTERNATE, GAVE_UP -> {
                if (session.sends >= MAX_SENDS) return new NoAction();
                Route usable = firstUsable(session);
                if (usable != null) {
                    session.owedRetry = null;
                    return pending(session, usable, false, "new route", nowMillis);
                }
                // No route it has not tried, but the route its retry is owed on may be back.
                Route back = listedNow(session, session.owedRetry);
                if (back == null || session.sameRouteRetries >= MAX_SAME_ROUTE_RETRIES) return new NoAction();
                session.owedRetry = null;
                session.sameRouteRetries++;
                return pending(session, back, true, "route restored", nowMillis);
            }
            default -> {
                // PENDING_SEND chooses from the new list when it is dispatched; LOADED and DECLINED are done.
                return new NoAction();
            }
        }
    }

    /** The first send of a session. */
    private Decision first(Session session, long nowMillis) {
        Choice choice = choose(session, "offer");
        return switch (choice.kind()) {
            case ROUTE -> send(session, choice.route(), nowMillis, "offer");
            case EXHAUST -> exhaust(session, "offer", nowMillis);
            case WAIT -> awaitRoute(session, choice.route(), nowMillis);
            case STOP -> giveUp(session, choice.stopReason(), nowMillis);
        };
    }

    private Decision routeFailed(Session session, long nowMillis, String failure) {
        session.failedRoutes.add(session.current.id());
        if (session.current.url() != null) session.failedUrls.add(session.current.url());
        return decide(session, failure, nowMillis);
    }

    /** What follows a failure: a pending send, a request for another route, or giving up. */
    private Decision decide(Session session, String reason, long nowMillis) {
        Choice choice = choose(session, reason);
        return switch (choice.kind()) {
            case ROUTE -> {
                if (choice.retry()) session.sameRouteRetries++;
                yield pending(session, choice.route(), choice.retry(), reason, nowMillis);
            }
            case EXHAUST -> exhaust(session, reason, nowMillis);
            case WAIT -> awaitRoute(session, choice.route(), nowMillis);
            case STOP -> giveUp(session, choice.stopReason(), nowMillis);
        };
    }

    /**
     * The next route for this session. Every route failed: ask the owner once for another route; after
     * that, retry the last one a bounded number of times, which recovers transient failures such as a
     * dropped connection or a client still settling after join.
     */
    private Choice choose(Session session, String reason) {
        if (session.sends >= MAX_SENDS) {
            return new Choice(ChoiceKind.STOP, null, false, "delivery failed " + session.sends + " times");
        }
        Route usable = firstUsable(session);
        if (usable != null) return new Choice(ChoiceKind.ROUTE, usable, false, null);
        if (!session.askedForAlternate) return new Choice(ChoiceKind.EXHAUST, null, false, null);
        if (session.current != null && session.sameRouteRetries < MAX_SAME_ROUTE_RETRIES) {
            // The route to retry, as it is listed now: under its id, or under another id for the same URL.
            Route again = listedNow(session, session.current);
            if (again != null) return new Choice(ChoiceKind.ROUTE, again, true, null);
            // A retry is left, and the route to retry is not there at the moment. That is no reason to give up:
            // the server's own address is away for as long as it takes to verify an unchanged pack again.
            return new Choice(ChoiceKind.WAIT, session.current, true, null);
        }
        return new Choice(ChoiceKind.STOP, null, false,
                "every route failed for this client (last: " + reason + ")");
    }

    private Decision pending(Session session, Route route, boolean retry, String reason, long nowMillis) {
        session.pendingRoute = route;
        session.pendingRetry = retry;
        session.pendingReason = reason;
        enter(session, Phase.PENDING_SEND, nowMillis);
        return new Pending(session.attempt, reason);
    }

    private Decision exhaust(Session session, String reason, long nowMillis) {
        session.askedForAlternate = true;
        enter(session, Phase.AWAITING_ALTERNATE, nowMillis);
        return new Exhausted(session.attempt, reason);
    }

    private Decision giveUp(Session session, String reason, long nowMillis) {
        session.owedRetry = null;
        enter(session, Phase.GAVE_UP, nowMillis);
        return new Stop(reason, true);
    }

    /**
     * Nothing can be sent now, and a retry on {@code route} is owed for when it is back: {@link #update} hands it
     * out as a {@link Pending} send when a route with that id or URL is listed again. No caller holds this
     * attempt, so nothing resumes it in the meantime.
     */
    private Decision awaitRoute(Session session, Route route, long nowMillis) {
        session.owedRetry = route;
        enter(session, Phase.AWAITING_ALTERNATE, nowMillis);
        return new NoAction();
    }

    private Decision send(Session session, Route route, long nowMillis, String reason) {
        // The retries counted so far belong to the route last sent on. They start again only when another route
        // actually carries a send: a route that was decided on and gone before its send renews nothing.
        if (session.current == null || !sameRoute(session.current, route)) session.sameRouteRetries = 0;
        session.current = route;
        session.sends++;
        session.pendingRoute = null;
        session.owedRetry = null;
        enter(session, Phase.OFFERED, nowMillis);
        counter(route).offered++;
        return new Send(route, session.sends, reason);
    }

    /** Every phase change is a new attempt: work scheduled for the old one no longer applies. */
    private void enter(Session session, Phase phase, long nowMillis) {
        session.phase = phase;
        session.phaseSinceMillis = nowMillis;
        session.brokenOffSinceMillis = -1L;
        session.attempt = ++attemptSequence;
    }

    private static boolean in(Phase phase, Phase... phases) {
        for (Phase candidate : phases) if (candidate == phase) return true;
        return false;
    }

    private static long stallLimit(Session session) {
        long bySize = session.packSize <= 0 ? 0 : session.packSize * 1000L / STALL_BYTES_PER_SECOND;
        return Math.min(STALL_MAX_MILLIS, STALL_BASE_MILLIS + bySize);
    }

    private static boolean listed(Session session, Route route) {
        if (route == null) return false;
        for (Route candidate : session.routes) if (candidate.id().equals(route.id())) return true;
        return false;
    }

    private static Route firstUsable(Session session) {
        for (Route route : session.routes) if (!failed(session, route)) return route;
        return null;
    }

    /**
     * This route as the session's list has it now: the entry with its id, which can carry another URL since, or
     * failing that an entry for the same URL under another id. Null while the route is away.
     */
    private static Route listedNow(Session session, Route route) {
        if (route == null) return null;
        for (Route candidate : session.routes) if (candidate.id().equals(route.id())) return candidate;
        if (route.url() == null) return null;
        for (Route candidate : session.routes) if (route.url().equals(candidate.url())) return candidate;
        return null;
    }

    private static boolean sameRoute(Route a, Route b) {
        return a.id().equals(b.id()) || a.url() != null && a.url().equals(b.url());
    }

    /** The first route with the URL of {@code current} that has not failed for this client, or null. */
    private static Route sameUrl(List<Route> routes, Route current, Session session) {
        if (current == null || current.url() == null) return null;
        for (Route route : routes) {
            if (current.url().equals(route.url()) && !failed(session, route)) return route;
        }
        return null;
    }

    /** Whether this route, or another route to the same URL, has failed for this client. */
    private static boolean failed(Session session, Route route) {
        return session.failedRoutes.contains(route.id())
                || route.url() != null && session.failedUrls.contains(route.url());
    }

    private Counters counter(Route route) {
        return counters.computeIfAbsent(route.label(), ignored -> new Counters());
    }

    private void remember(String event) {
        if (recentEvents.size() >= RECENT_EVENTS) recentEvents.removeFirst();
        recentEvents.addLast(event);
    }
}
