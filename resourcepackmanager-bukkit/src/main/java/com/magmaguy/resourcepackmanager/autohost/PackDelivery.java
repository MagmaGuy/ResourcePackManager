package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Decision;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Route;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Carries out the Java pack deliveries {@link ClientDeliveries} decides: the sends, the delayed resends, the
 * wait for another route, and the players who have no route yet.
 *
 * <p>{@link ClientDeliveries} is the only place that decides a send. This class does the timing: every
 * resend it schedules and every route it prepares carries the attempt it was created for, and asks the
 * state machine again when it is carried out. Whatever happened in between (a success, a decline, another
 * send, a new pack, the player leaving) makes that a no-op there, not here.</p>
 *
 * <p>Every time the routes to a player's pack may have changed, the session hears of it: a proxy offer, a
 * confirmed player address, magmaguy.com taking the pack, a new pack. A player with no route at all waits in
 * {@link PlayerAddressWaits} until one appears.</p>
 *
 * <p>Server thread only, except where noted. {@link AutoHost} supplies the server through {@link Host}.</p>
 */
final class PackDelivery {

    /** Ticks between a failure the client reported and the next push: it is not ready on the same tick. */
    static final long RESEND_DELAY_TICKS = 40L;

    /** The server, as delivery sees it. */
    interface Host {
        /** SHA-1 of the current Java pack, or null before the first mix. */
        String sha1();

        long packSize();

        /** Every route this player can be sent the pack {@code sha1} on now, best first. */
        List<Route> routes(UUID player, String sha1);

        /** Online, and a Java client. */
        boolean javaOnline(UUID player);

        Collection<UUID> javaPlayersOnline();

        String name(UUID player);

        /** Pushes the pack {@code sha1} to this client on this route. */
        void send(UUID player, Route route, String sha1);

        /** A player was offered the pack before any route to it exists. */
        void notReady(UUID player);

        void warn(String message);

        void detail(String message);

        long nowMillis();

        Cancellable later(long ticks, Runnable task);

        /** Runs a task on the server thread, from any thread. */
        void onServerThread(Runnable task);

        /**
         * Starts preparing another route for the pack {@code sha1}, or joins a preparation already running.
         *
         * @param done run once the preparation ended, either way, from any thread
         * @return false when nothing can be prepared; {@code done} is then never run
         */
        boolean prepareAlternate(String sha1, String lastFailure, Runnable done);

        /** Whether a self-served download by this player moved bytes recently. */
        boolean progressing(UUID player);

        /** Whether this player's latest self-served download ended incomplete. */
        boolean aborted(UUID player);
    }

    interface Cancellable {
        void cancel();
    }

    private final Host host;
    private final ClientDeliveries deliveries;
    private final PlayerAddressWaits waits;
    private final Map<UUID, Cancellable> resends = new ConcurrentHashMap<>();

    PackDelivery(Host host, ClientDeliveries deliveries) {
        this.host = host;
        this.deliveries = deliveries;
        this.waits = new PlayerAddressWaits(host::onServerThread, this::addressConfirmed);
    }

    PlayerAddressWaits waits() {
        return waits;
    }

    ClientDeliveries deliveries() {
        return deliveries;
    }

    /** Offers the current pack to a player who may not have it: on join, on the first publication of a lifecycle. */
    void offer(UUID player) {
        if (!host.javaOnline(player)) return;
        String sha1 = host.sha1();
        List<Route> routes = sha1 == null ? List.of() : host.routes(player, sha1);
        // Not ready: the pack is still being mixed, checked or uploaded. The player gets it as soon as a route
        // exists, and is told so rather than seeing no prompt.
        if (routes.isEmpty()) {
            waits.waiting(player);
            host.notReady(player);
            return;
        }
        waits.served(player);
        carry(player, deliveries.offer(player, sha1, host.packSize(), routes, true, host.nowMillis()), sha1);
    }

    /**
     * The routes to this player's pack may have changed: a proxy offer, a confirmed address. A player waiting
     * for a first route is offered the pack if one exists now; a delivery under way gets the new list.
     */
    void routesChanged(UUID player) {
        if (!host.javaOnline(player)) return;
        String sha1 = host.sha1();
        if (sha1 == null) return;
        List<Route> routes = host.routes(player, sha1);
        if (waits.isWaiting(player)) {
            if (!routes.isEmpty()) {
                waits.served(player);
                carry(player, deliveries.offer(player, sha1, host.packSize(), routes, true, host.nowMillis()), sha1);
            }
            return;
        }
        carry(player, deliveries.refresh(player, sha1, host.packSize(), routes, host.nowMillis()), sha1);
    }

    /** A route every player may use changed, such as magmaguy.com taking the pack. */
    void routesChangedForAll() {
        for (UUID player : List.copyOf(host.javaPlayersOnline())) routesChanged(player);
        for (UUID player : waits.waitingNow()) {
            if (!host.javaOnline(player)) waits.served(player);
        }
    }

    /**
     * The Java pack's SHA-1 changed. Every online player is offered the new pack where a route to it already
     * exists, whatever they had before; the others wait for one. A route that serves only some players, such as
     * the address one connected through or the proxy, is otherwise never revisited for players who had the old
     * pack, and a server with no route for everyone would leave them on it.
     */
    void packChanged() {
        String sha1 = host.sha1();
        if (sha1 == null) return;
        for (UUID player : List.copyOf(host.javaPlayersOnline())) {
            if (!host.javaOnline(player)) continue;
            List<Route> routes = host.routes(player, sha1);
            if (routes.isEmpty()) {
                // No notice: they have a pack, and get the new one as soon as a route appears.
                waits.waiting(player);
                continue;
            }
            waits.served(player);
            carry(player, deliveries.offer(player, sha1, host.packSize(), routes, true, host.nowMillis()), sha1);
        }
    }

    /** A client's status report for our pack. */
    void status(UUID player, String status) {
        String sha1 = host.sha1();
        List<Route> routes = sha1 == null ? null : host.routes(player, sha1);
        Decision decision = deliveries.status(player, host.name(player), status, sha1, routes, host.nowMillis());
        if ("SUCCESSFULLY_LOADED".equals(status)) {
            Route route = deliveries.currentRoute(player);
            host.detail("Resource pack loaded by " + host.name(player) + (route == null ? "" : " via " + route.label()) + ".");
        }
        if (decision instanceof ClientDeliveries.Pending || decision instanceof ClientDeliveries.Exhausted) {
            host.detail("Resource pack " + status + " for " + host.name(player) + "; switching route or retrying.");
        }
        carry(player, decision, sha1);
    }

    /** Looks for downloads that stopped moving and moves those clients to another route. */
    void checkStalls() {
        String sha1 = host.sha1();
        for (UUID player : deliveries.downloading()) {
            if (!host.javaOnline(player)) continue;
            Decision decision = deliveries.tick(player, host.name(player), sha1,
                    sha1 == null ? null : host.routes(player, sha1), host.nowMillis(),
                    host.progressing(player), host.aborted(player));
            if (decision instanceof ClientDeliveries.NoAction) continue;
            host.detail("Resource pack download stalled for " + host.name(player) + ".");
            carry(player, decision, sha1);
        }
    }

    /** A joining player starts a fresh delivery. */
    void newSession(UUID player) {
        cancelResend(player);
        deliveries.forget(player);
    }

    /** A player left. */
    void forget(UUID player) {
        cancelResend(player);
        deliveries.forget(player);
        waits.forget(player);
    }

    /** The plugin is disabling: nothing scheduled survives, and a reload offers the pack again. */
    void restart() {
        for (Cancellable task : resends.values()) task.cancel();
        resends.clear();
        waits.clearWaiting();
        deliveries.restart();
    }

    private void carry(UUID player, Decision decision, String sha1) {
        if (decision instanceof ClientDeliveries.Send send) {
            host.detail("Sending resource pack to " + host.name(player) + " via " + send.route().label()
                    + (send.sendNumber() > 1 ? " (send " + send.sendNumber() + ", after " + send.reason() + ")" : ""));
            host.send(player, send.route(), sha1);
        } else if (decision instanceof ClientDeliveries.Pending pending) {
            schedule(player, pending.attempt());
        } else if (decision instanceof ClientDeliveries.Exhausted exhausted) {
            awaitAlternate(player, exhausted.attempt(), exhausted.lastFailure(), sha1);
        } else if (decision instanceof ClientDeliveries.Stop stop) {
            cancelResend(player);
            if (stop.warn()) {
                host.warn("Resource pack delivery to " + host.name(player) + " stopped: " + stop.reason()
                        + ". /rspm status lists the routes and results; the player can retry with /rspm reload.");
            }
        }
    }

    /** The send decided after a failure, carried out after the resend delay if it is still the one decided. */
    private void schedule(UUID player, long attempt) {
        Cancellable[] own = new Cancellable[1];
        Cancellable task = host.later(RESEND_DELAY_TICKS, () -> {
            resends.remove(player, own[0]);
            if (!host.javaOnline(player)) return;
            String sha1 = host.sha1();
            List<Route> routes = sha1 == null ? null : host.routes(player, sha1);
            carry(player, deliveries.dispatch(player, attempt, sha1, routes, host.nowMillis()), sha1);
        });
        own[0] = task;
        Cancellable previous = resends.put(player, task);
        if (previous != null && previous != task) previous.cancel();
    }

    /** Every route failed for this client: another may be prepared; the session is resumed either way. */
    private void awaitAlternate(UUID player, long attempt, String lastFailure, String sha1) {
        Runnable resume = () -> {
            if (!host.javaOnline(player)) return;
            String current = host.sha1();
            List<Route> routes = current == null ? null : host.routes(player, current);
            carry(player, deliveries.resume(player, attempt, current, routes, host.nowMillis()), current);
        };
        if (sha1 != null && host.prepareAlternate(sha1, lastFailure, () -> host.onServerThread(resume))) return;
        resume.run();
    }

    /** A check confirmed the address these players connected through. */
    private void addressConfirmed(UUID player) {
        routesChanged(player);
    }

    private void cancelResend(UUID player) {
        Cancellable task = resends.remove(player);
        if (task != null) task.cancel();
    }
}
