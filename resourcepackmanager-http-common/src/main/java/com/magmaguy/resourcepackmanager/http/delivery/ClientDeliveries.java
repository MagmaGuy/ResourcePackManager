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
 * Tracks each player's resource pack delivery and decides what to send next
 * when a client reports a failure.
 *
 * <p>Every route in a player's list serves the same pack with the same SHA-1,
 * so moving a client from one route to another never changes what it ends up
 * with. A route that failed for a client is not offered to that client again
 * in the same session; the last route left gets a bounded number of plain
 * retries. A client that declined is not asked again for the same pack, and a
 * client whose resource reload failed is not sent the same bytes again.</p>
 *
 * <p>Pure state: no scheduling and no I/O. The caller feeds it the client's
 * status reports and the clock, and carries out the decisions.</p>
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

    public sealed interface Decision permits Send, Stop, NoAction, Exhausted {
    }

    /** Send the pack on this route. */
    public record Send(Route route, int sendNumber, String reason) implements Decision {
    }

    /** Stop sending to this player. {@code warn} marks an outcome an admin should hear about. */
    public record Stop(String reason, boolean warn) implements Decision {
    }

    /** Nothing to do. */
    public record NoAction() implements Decision {
    }

    /**
     * Every route offered so far has failed for this client and sends remain.
     * The caller may prepare another route and call {@link #offer} again, or
     * give up with {@link #abandon}.
     */
    public record Exhausted(String lastFailure) implements Decision {
    }

    /** Per-route counters for {@code /rspm status}. */
    public record RouteStats(String label, int offered, int loaded, int failed, int stalled, int declined) {
    }

    private enum Phase {OFFERED, ACCEPTED, DOWNLOADED, LOADED, DECLINED, FAILED}

    private static final class Session {
        String sha1;
        List<Route> routes = List.of();
        final Set<String> failedRoutes = new HashSet<>();
        Route current;
        Phase phase = Phase.OFFERED;
        int sends;
        int sameRouteRetries;
        long phaseSinceMillis;
        long packSize;
        boolean stalledOnce;
        boolean askedForAlternate;
        boolean reloadFailed;
    }

    private static final class Counters {
        int offered, loaded, failed, stalled, declined;
    }

    private final Map<UUID, Session> sessions = new HashMap<>();
    /** Pack hash each player declined this session. */
    private final Map<UUID, String> declined = new HashMap<>();
    private final Map<String, Counters> counters = new LinkedHashMap<>();
    private final ArrayDeque<String> recentEvents = new ArrayDeque<>();

    /**
     * Offers the pack to a player on the first usable route.
     *
     * @param automatic true for sends nobody asked for (join, reload broadcast, re-registration);
     *                  those skip a player who declined this pack or already loaded it
     */
    public synchronized Decision offer(UUID player, String sha1, long packSize, List<Route> routes,
                                       boolean automatic, long nowMillis) {
        if (player == null || sha1 == null || routes == null || routes.isEmpty()) return new NoAction();
        if (automatic && sha1.equals(declined.get(player))) {
            return new Stop("declined this pack earlier in the session", false);
        }
        Session session = sessions.get(player);
        boolean samePack = session != null && sha1.equals(session.sha1);
        if (samePack && automatic && session.phase == Phase.LOADED) return new NoAction();
        if (samePack && automatic && session.reloadFailed) {
            return new Stop("this client already failed to load this pack", false);
        }
        if (samePack && automatic
                && (session.phase == Phase.OFFERED || session.phase == Phase.ACCEPTED
                || session.phase == Phase.DOWNLOADED)
                && session.current != null && session.sends > 0 && !session.failedRoutes.contains(session.current.id())) {
            if (contains(routes, session.current.id())) {
                // The same pack is already on its way on a route that is still valid.
                return new NoAction();
            }
            // A route can come back under another id for the same URL: a player's own address is confirmed
            // first, then the server's address turns out to be that very endpoint. The client is fetching the
            // same bytes from the same place, so the download in progress carries on under the route's new id.
            Route renamed = sameUrl(routes, session.current, session.failedRoutes);
            if (renamed != null) {
                session.current = renamed;
                session.routes = List.copyOf(routes);
                return new NoAction();
            }
        }
        if (!samePack) {
            session = new Session();
            session.sha1 = sha1;
            sessions.put(player, session);
        }
        session.routes = List.copyOf(routes);
        session.packSize = packSize;
        return next(player, session, nowMillis, "offer");
    }

    /** Feeds a client status report. Names are those of Bukkit's resource pack status enum. */
    public synchronized Decision status(UUID player, String playerName, String status, long nowMillis) {
        Session session = sessions.get(player);
        if (session == null || session.current == null) return new NoAction();
        switch (status) {
            case "ACCEPTED" -> {
                enter(session, Phase.ACCEPTED, nowMillis);
                return new NoAction();
            }
            case "DOWNLOADED" -> {
                enter(session, Phase.DOWNLOADED, nowMillis);
                return new NoAction();
            }
            case "SUCCESSFULLY_LOADED" -> {
                enter(session, Phase.LOADED, nowMillis);
                counter(session.current).loaded++;
                return new NoAction();
            }
            case "DECLINED" -> {
                enter(session, Phase.DECLINED, nowMillis);
                declined.put(player, session.sha1);
                counter(session.current).declined++;
                return new Stop("declined", false);
            }
            case "FAILED_RELOAD" -> {
                enter(session, Phase.FAILED, nowMillis);
                session.reloadFailed = true;
                counter(session.current).failed++;
                remember(playerName + ": resource reload failed after download via " + session.current.label());
                return new Stop("the client downloaded the pack but failed to load it;"
                        + " its latest.log has the reload error", true);
            }
            case "FAILED_DOWNLOAD", "INVALID_URL" -> {
                counter(session.current).failed++;
                remember(playerName + ": " + status + " via " + session.current.label());
                return routeFailed(player, session, nowMillis, status);
            }
            case "DISCARDED" -> {
                // Another pack push replaced ours; the route is not at fault.
                if (session.sameRouteRetries >= MAX_SAME_ROUTE_RETRIES || session.sends >= MAX_SENDS) {
                    enter(session, Phase.FAILED, nowMillis);
                    return new Stop("the client keeps discarding the pack", true);
                }
                session.sameRouteRetries++;
                return send(session, session.current, nowMillis, "DISCARDED");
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
    public synchronized Decision tick(UUID player, String playerName, long nowMillis,
                                      boolean progressing, boolean aborted) {
        Session session = sessions.get(player);
        if (session == null || session.current == null || session.phase != Phase.ACCEPTED) return new NoAction();
        long waited = nowMillis - session.phaseSinceMillis;
        boolean stalled;
        if (session.current.selfServed()) {
            if (progressing) return new NoAction();
            stalled = aborted ? waited > ABORTED_GRACE_MILLIS : waited > stallLimit(session);
        } else {
            stalled = waited > stallLimit(session);
        }
        if (!stalled) return new NoAction();
        counter(session.current).stalled++;
        remember(playerName + ": download stalled via " + session.current.label());
        if (session.stalledOnce) {
            enter(session, Phase.FAILED, nowMillis);
            return new Stop("the download stalled twice", true);
        }
        session.stalledOnce = true;
        return routeFailed(player, session, nowMillis, "STALLED");
    }

    /** Gives up on a player whose routes are exhausted. */
    public synchronized void abandon(UUID player, long nowMillis) {
        Session session = sessions.get(player);
        if (session != null) enter(session, Phase.FAILED, nowMillis);
    }

    /** Players whose download is in progress, for the stall check. */
    public synchronized List<UUID> downloading() {
        List<UUID> result = new ArrayList<>();
        for (Map.Entry<UUID, Session> session : sessions.entrySet()) {
            if (session.getValue().phase == Phase.ACCEPTED) result.add(session.getKey());
        }
        return result;
    }

    /** The route a player's pack is currently offered on, or null. */
    public synchronized Route currentRoute(UUID player) {
        Session session = sessions.get(player);
        return session == null ? null : session.current;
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

    private Decision routeFailed(UUID player, Session session, long nowMillis, String failure) {
        session.failedRoutes.add(session.current.id());
        return next(player, session, nowMillis, failure);
    }

    private Decision next(UUID player, Session session, long nowMillis, String reason) {
        if (session.sends >= MAX_SENDS) {
            enter(session, Phase.FAILED, nowMillis);
            return new Stop("delivery failed " + session.sends + " times", true);
        }
        for (Route route : session.routes) {
            if (!session.failedRoutes.contains(route.id())) {
                session.sameRouteRetries = 0;
                return send(session, route, nowMillis, reason);
            }
        }
        // Every route failed. Ask the owner once for another route; after that, retry the last
        // one a bounded number of times, which recovers transient failures such as a dropped
        // connection or a client still settling after join.
        if (!session.askedForAlternate) {
            session.askedForAlternate = true;
            return new Exhausted(reason);
        }
        return retry(session, nowMillis, reason);
    }

    private Decision retry(Session session, long nowMillis, String reason) {
        if (session.current == null || session.sameRouteRetries >= MAX_SAME_ROUTE_RETRIES
                || session.sends >= MAX_SENDS) {
            enter(session, Phase.FAILED, nowMillis);
            return new Stop("every route failed for this client (last: " + reason + ")", true);
        }
        session.sameRouteRetries++;
        return send(session, session.current, nowMillis, reason);
    }

    /** Called by the owner after {@link Exhausted} when no further route could be prepared. */
    public synchronized Decision retryLast(UUID player, long nowMillis) {
        Session session = sessions.get(player);
        if (session == null || session.current == null) return new NoAction();
        return retry(session, nowMillis, "no other route");
    }

    private Decision send(Session session, Route route, long nowMillis, String reason) {
        session.current = route;
        session.sends++;
        enter(session, Phase.OFFERED, nowMillis);
        counter(route).offered++;
        return new Send(route, session.sends, reason);
    }

    private static void enter(Session session, Phase phase, long nowMillis) {
        session.phase = phase;
        session.phaseSinceMillis = nowMillis;
    }

    private static long stallLimit(Session session) {
        long bySize = session.packSize <= 0 ? 0 : session.packSize * 1000L / STALL_BYTES_PER_SECOND;
        return Math.min(STALL_MAX_MILLIS, STALL_BASE_MILLIS + bySize);
    }

    private static boolean contains(List<Route> routes, String id) {
        for (Route route : routes) if (route.id().equals(id)) return true;
        return false;
    }

    /** The first route with the URL of {@code current} that has not failed for this client, or null. */
    private static Route sameUrl(List<Route> routes, Route current, Set<String> failedRoutes) {
        if (current.url() == null) return null;
        for (Route route : routes) {
            if (current.url().equals(route.url()) && !failedRoutes.contains(route.id())) return route;
        }
        return null;
    }

    private Counters counter(Route route) {
        return counters.computeIfAbsent(route.label(), ignored -> new Counters());
    }

    private void remember(String event) {
        if (recentEvents.size() >= RECENT_EVENTS) recentEvents.removeFirst();
        recentEvents.addLast(event);
    }
}
