package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Route;
import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import com.magmaguy.resourcepackmanager.http.delivery.LocalListeners;
import com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes;
import com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives the real delivery orchestration ({@link PackDelivery} over the real {@link ClientDeliveries},
 * {@link PlayerAddressWaits}, {@link PlayerHostRoutes} and {@link AutoHost.RemoteAlternate}) through the
 * order of events a server goes through. The server is a model: its scheduler, server thread and I/O thread
 * are queues the test runs by hand, and its routes are worked out the way {@code AutoHost.routesFor} does,
 * from the same inputs (the proxy's offer for the current pack, the player's confirmed address, self-hosting,
 * magmaguy.com holding the current pack). What is not driven is the Bukkit glue in {@code AutoHost}: the
 * event handlers, the decoding of the proxy's message and the start of a lifecycle, which call into the
 * methods driven here.
 */
class PackDeliveryTest {
    private static final String A = "a".repeat(40);
    private static final String B = "b".repeat(40);
    private static final HostPort LAN = HostPort.parse("192.168.1.20", 25565);

    private final Server server = new Server();
    private final PackDelivery delivery = new PackDelivery(server, new ClientDeliveries());
    private final UUID p = UUID.randomUUID();
    private final UUID q = UUID.randomUUID();

    PackDeliveryTest() {
        server.owner = delivery;
        server.hostRoutes.setOnChecked(delivery.waits()::checked);
    }

    // ------------------------------------------------------------------
    // F1: a route that appears after the first offer
    // ------------------------------------------------------------------

    /** F1a: magmaguy.com is sent; the proxy then obtains the pack; magmaguy.com fails. */
    @Test
    void f1a_aLateProxyOfferIsUsedWhenTheFirstRouteFails() {
        server.remoteSha = A;
        join(p);
        assertEquals(List.of("remote"), server.sentTo(p));

        server.proxyFor.put(p, A);
        delivery.routesChanged(p); // AutoHost.acceptProxyRoute
        assertEquals(List.of("remote"), server.sentTo(p), "a download in progress is not pushed again");

        delivery.status(p, "ACCEPTED");
        delivery.status(p, "FAILED_DOWNLOAD");
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("remote", "proxy"), server.sentTo(p));
    }

    /** F1a: the proxy's offer arrives after the client already gave up on every route it had. */
    @Test
    void f1a_aProxyOfferAfterEveryRouteFailedIsSent() {
        server.remoteSha = A;
        join(p);
        failUntilGivenUp(p);
        int sends = server.sentTo(p).size();

        server.proxyFor.put(p, A);
        delivery.routesChanged(p);
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(sends + 1, server.sentTo(p).size());
        assertEquals("proxy", last(server.sentTo(p)));
    }

    /** F1b: the player's own address is confirmed after another route was sent. */
    @Test
    void f1b_aLateAddressConfirmationReachesADeliveryUnderWay() {
        server.hostingActive = true;
        server.remoteSha = A;
        delivery.waits().remember(p, LAN, server.hostRoutes); // join: the check starts, and takes its time
        join(p);
        assertEquals(List.of("remote"), server.sentTo(p));
        failUntilGivenUp(p);
        int sends = server.sentTo(p).size();

        server.runIo(); // the check finishes
        server.runServerThread();
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(sends + 1, server.sentTo(p).size());
        assertEquals("address", last(server.sentTo(p)));
    }

    /** F1c: two players on self-hosting only; magmaguy.com is registered for the first, the second fails later. */
    @Test
    void f1c_aRouteRegisteredForOnePlayerIsUsedForAnotherWhoFailsLater() {
        server.selfSha = A;
        server.remotePossible = true;
        join(p);
        join(q);

        delivery.status(p, "FAILED_DOWNLOAD");
        assertEquals(1, server.preparations);
        server.finishRemote(true);
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("self", "remote"), server.sentTo(p));

        delivery.status(q, "FAILED_DOWNLOAD");
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("self", "remote"), server.sentTo(q));
        assertEquals(1, server.preparations, "nothing left to prepare for the second player");
    }

    /** F1c: the second player fails while the registration for the first is still running: both are served. */
    @Test
    void f1c_twoPlayersWaitOnOneRegistration() {
        server.selfSha = A;
        server.remotePossible = true;
        join(p);
        join(q);
        delivery.status(p, "FAILED_DOWNLOAD");
        delivery.status(q, "FAILED_DOWNLOAD");
        assertEquals(1, server.preparations);
        server.finishRemote(true);
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("self", "remote"), server.sentTo(p));
        assertEquals(List.of("self", "remote"), server.sentTo(q));
    }

    // ------------------------------------------------------------------
    // F2: the remote registration finishes after the delivery moved on
    // ------------------------------------------------------------------

    @Test
    void f2_aRegistrationThatFinishesAfterTheClientLoadedAnotherRouteSendsNothing() {
        for (String outcome : new String[]{"SUCCESSFULLY_LOADED", "DECLINED", "FAILED_RELOAD"}) {
            for (boolean registered : new boolean[]{true, false}) {
                Server server = new Server();
                PackDelivery delivery = new PackDelivery(server, new ClientDeliveries());
                server.owner = delivery;
                server.selfSha = A;
                server.remotePossible = true;
                server.online.add(p);
                delivery.offer(p);
                delivery.status(p, "ACCEPTED");
                delivery.status(p, "FAILED_DOWNLOAD");
                assertEquals(1, server.preparations);

                // The proxy obtains the pack meanwhile; it goes out and the client settles on it.
                server.proxyFor.put(p, A);
                delivery.routesChanged(p);
                server.advance(PackDelivery.RESEND_DELAY_TICKS);
                assertEquals(List.of("self", "proxy"), server.sentTo(p));
                if (!outcome.equals("DECLINED")) {
                    delivery.status(p, "ACCEPTED");
                    delivery.status(p, "DOWNLOADED");
                }
                delivery.status(p, outcome);

                server.finishRemote(registered);
                server.advance(10 * PackDelivery.RESEND_DELAY_TICKS);
                assertEquals(List.of("self", "proxy"), server.sentTo(p), outcome + ", registered " + registered);
            }
        }
    }

    // ------------------------------------------------------------------
    // F3: work scheduled for a decision that no longer stands
    // ------------------------------------------------------------------

    @Test
    void f3_aSlowDownloadThatLoadsAfterAStallIsNotFollowedByAnotherSend() {
        server.selfSha = A;
        join(p);
        delivery.status(p, "ACCEPTED");
        server.advance(30L * 60L * 20L); // well past the stall limit
        delivery.checkStalls();
        delivery.status(p, "DOWNLOADED");
        delivery.status(p, "SUCCESSFULLY_LOADED");
        server.advance(10 * PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("self"), server.sentTo(p));
    }

    @Test
    void f3_aFailedDownloadWaitingForAnotherRouteIsNotRetriedAtTheStallDeadline() {
        server.selfSha = A;
        server.remotePossible = true;
        join(p);
        delivery.status(p, "ACCEPTED");
        delivery.status(p, "FAILED_DOWNLOAD"); // the registration starts and takes its time
        server.advance(30L * 60L * 20L);
        delivery.checkStalls();
        server.advance(10 * PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("self"), server.sentTo(p));
    }

    @Test
    void f3_aResendIsDroppedWhenThePlayerLeavesOrRejoins() {
        server.selfSha = A;
        server.remoteSha = A;
        join(p);
        delivery.status(p, "FAILED_DOWNLOAD");
        delivery.forget(p);
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("self"), server.sentTo(p));

        join(q);
        delivery.status(q, "FAILED_DOWNLOAD");
        delivery.newSession(q); // rejoins within the resend delay
        delivery.offer(q);
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("self", "self"), server.sentTo(q), "the rejoin's own send, not the old resend");
    }

    // ------------------------------------------------------------------
    // F4: a new pack when only per-player routes work
    // ------------------------------------------------------------------

    @Test
    void f4_aNewPackReachesPlayersWhoseOnlyRouteIsTheirOwn() {
        // P loaded A through its own confirmed address, Q through the proxy. Nothing serves everyone.
        server.hostingActive = true;
        delivery.waits().remember(p, LAN, server.hostRoutes);
        server.runIo();
        server.proxyFor.put(q, A);
        join(p);
        join(q);
        load(p);
        load(q);
        assertEquals(List.of("address:" + A), server.sentWithPack(p));
        assertEquals(List.of("proxy:" + A), server.sentWithPack(q));

        // A live remix: B is published on the Minecraft port. The proxy has not obtained B yet.
        server.sha = B;
        delivery.packChanged(); // AutoHost.initialize, on a changed SHA-1
        assertEquals(List.of("address:" + A, "address:" + B), server.sentWithPack(p));
        assertEquals(List.of("proxy:" + A), server.sentWithPack(q));
        assertEquals(0, server.notReady, "a player who has a pack is not told it is not ready");

        // The proxy's offer for B.
        server.proxyFor.put(q, B);
        delivery.routesChanged(q);
        assertEquals(List.of("proxy:" + A, "proxy:" + B), server.sentWithPack(q));

        // The same pack again changes nothing.
        delivery.packChanged();
        assertEquals(2, server.sentTo(p).size());
        assertEquals(2, server.sentTo(q).size());
    }

    @Test
    void f4_aResendPendingForTheOldPackIsNotSentWithTheNewOne() {
        server.selfSha = A;
        server.remoteSha = A;
        join(p);
        delivery.status(p, "FAILED_DOWNLOAD");
        server.sha = B; // the remix lands within the resend delay; nothing serves B yet
        delivery.packChanged();
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("self:" + A), server.sentWithPack(p));
        assertTrue(delivery.waits().isWaiting(p));
    }

    // ------------------------------------------------------------------
    // Players who wait for a first route
    // ------------------------------------------------------------------

    @Test
    void aWaitingPlayerIsOfferedThePackWhenItsFirstRouteAppears() {
        join(p);
        assertTrue(delivery.waits().isWaiting(p));
        assertEquals(1, server.notReady);
        server.remoteSha = A;
        delivery.routesChangedForAll();
        assertEquals(List.of("remote"), server.sentTo(p));
    }

    // ------------------------------------------------------------------
    // Start-up: the saved pack is published before the rest of the plugin is ready
    // ------------------------------------------------------------------

    /**
     * The saved pack goes out early and its download fails while start-up is still going on. The client's report
     * is what recovers the player; the same pack published again at the end of start-up adds nothing to a
     * delivery under way. So the report must be heard, which is why the status listener is registered before the
     * saved pack is published (ResourcePackManager.onEnable; DeliveryListenerOrderTest pins that order).
     */
    @Test
    void aDownloadThatFailsDuringStartUpIsRecoveredByItsReportNotByTheRepeatedPublication() {
        server.selfSha = A;
        join(p); // the early publication
        delivery.status(p, "ACCEPTED");

        // Heard: the only route is retried after the resend delay.
        delivery.status(p, "FAILED_DOWNLOAD");
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("self", "self"), server.sentTo(p));
        load(p);

        // Start-up finishes and publishes the unchanged pack once more.
        delivery.packChanged();
        delivery.routesChangedForAll();
        assertEquals(2, server.sentTo(p).size(), "a loaded pack is not sent again");
    }

    /**
     * The watchdog publishes the unchanged pack again and the server's own address is withdrawn while it is
     * verified. A retry that falls due in that moment has nowhere to go; it goes out when the address is back.
     */
    @Test
    void aRetryDueWhileTheOnlyRouteIsBeingVerifiedAgainGoesOutAfterwards() {
        server.selfSha = A;
        join(p);
        delivery.status(p, "ACCEPTED");
        delivery.status(p, "FAILED_DOWNLOAD");

        server.selfSha = null; // verification under way
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("self"), server.sentTo(p));

        server.selfSha = A; // verified: the same route again
        delivery.routesChangedForAll();
        server.advance(PackDelivery.RESEND_DELAY_TICKS);
        assertEquals(List.of("self", "self"), server.sentTo(p));
    }

    /** The other half: a report nobody heard leaves the delivery offered, and no later publication retries it. */
    @Test
    void aFailureNobodyHeardIsNotRetriedByTheRepeatedPublication() {
        server.selfSha = A;
        join(p); // the early publication; its failed download is never reported to the delivery

        delivery.packChanged();
        delivery.routesChangedForAll();
        server.advance(PackDelivery.RESEND_DELAY_TICKS * 4);
        assertEquals(List.of("self"), server.sentTo(p));
    }

    // ------------------------------------------------------------------

    private void join(UUID player) {
        server.online.add(player);
        delivery.newSession(player);
        delivery.offer(player);
    }

    private void load(UUID player) {
        delivery.status(player, "ACCEPTED");
        delivery.status(player, "DOWNLOADED");
        delivery.status(player, "SUCCESSFULLY_LOADED");
    }

    /** Fails every send until the delivery gives up, resends carried out as the scheduler would. */
    private void failUntilGivenUp(UUID player) {
        for (int round = 0; round < 10; round++) {
            int before = server.sentTo(player).size();
            delivery.status(player, "ACCEPTED");
            delivery.status(player, "FAILED_DOWNLOAD");
            server.advance(PackDelivery.RESEND_DELAY_TICKS);
            if (server.sentTo(player).size() == before) return;
        }
        throw new AssertionError("never gave up");
    }

    private static String last(List<String> list) {
        return list.get(list.size() - 1);
    }

    /** The server, modelled. */
    private static final class Server implements PackDelivery.Host {
        String sha = A;
        /** The pack the proxy offers each player. */
        final Map<UUID, String> proxyFor = new HashMap<>();
        /** The pack self-hosting serves to everyone, or null. */
        String selfSha;
        /** The pack magmaguy.com holds, or null. */
        String remoteSha;
        boolean remotePossible;
        boolean hostingActive;
        int preparations;
        int notReady;
        final AutoHost.RemoteAlternate remote = new AutoHost.RemoteAlternate();
        final Set<UUID> online = new LinkedHashSet<>();
        final Map<UUID, List<String>> sends = new HashMap<>();
        final Map<UUID, List<String>> sendsWithPack = new HashMap<>();
        final Queue<Runnable> serverThread = new ArrayDeque<>();
        final Queue<Runnable> io = new ArrayDeque<>();
        final List<long[]> dueAt = new ArrayList<>();
        final List<Runnable> scheduled = new ArrayList<>();
        final List<boolean[]> cancelled = new ArrayList<>();
        long tick;
        // A player's address counts as confirmed once its check has run on the I/O queue.
        final PlayerHostRoutes hostRoutes = new PlayerHostRoutes(new RouteVerifier(), io::add, null,
                new LocalListeners(List::of), () -> List.of(LAN.authority()));

        List<String> sentTo(UUID player) {
            return sends.getOrDefault(player, List.of());
        }

        List<String> sentWithPack(UUID player) {
            return sendsWithPack.getOrDefault(player, List.of());
        }

        void finishRemote(boolean registered) {
            if (registered) remoteSha = sha;
            // As AutoHost.prepareRemoteAlternate: every waiter, then everyone else hears of the new route.
            for (Runnable waiter : remote.finish()) waiter.run();
            if (registered) onServerThread(owner::routesChangedForAll);
            runServerThread();
        }

        void runIo() {
            Runnable task;
            while ((task = io.poll()) != null) task.run();
        }

        void runServerThread() {
            Runnable task;
            while ((task = serverThread.poll()) != null) task.run();
        }

        void advance(long ticks) {
            long until = tick + ticks;
            while (true) {
                runServerThread();
                int next = -1;
                for (int index = 0; index < scheduled.size(); index++) {
                    if (cancelled.get(index)[0] || dueAt.get(index)[0] > until) continue;
                    if (next < 0 || dueAt.get(index)[0] < dueAt.get(next)[0]) next = index;
                }
                if (next < 0) break;
                tick = Math.max(tick, dueAt.get(next)[0]);
                cancelled.get(next)[0] = true;
                scheduled.get(next).run();
            }
            tick = until;
            runServerThread();
        }

        @Override
        public String sha1() {
            return sha;
        }

        @Override
        public long packSize() {
            return 1_000_000L;
        }

        @Override
        public List<Route> routes(UUID player, String sha1) {
            List<Route> routes = new ArrayList<>();
            if (sha1.equals(proxyFor.get(player))) {
                routes.add(new Route("proxy:http://proxy", "proxy", "http://proxy/" + sha1, false));
            }
            HostPort claimed = owner.waits().host(player);
            if (hostingActive && claimed != null) {
                hostRoutes.prepare(claimed);
                String base = hostRoutes.trustedBase(claimed);
                if (base != null) routes.add(new Route("address:" + base, "address", base + "/" + sha1, true));
            }
            if (sha1.equals(selfSha)) routes.add(new Route("self:http://server", "self", "http://server/" + sha1, true));
            if (sha1.equals(remoteSha)) routes.add(new Route("remote", "magmaguy.com", "https://m/" + sha1, false));
            return routes;
        }

        PackDelivery owner;

        @Override
        public boolean javaOnline(UUID player) {
            return online.contains(player);
        }

        @Override
        public Collection<UUID> javaPlayersOnline() {
            return List.copyOf(online);
        }

        @Override
        public String name(UUID player) {
            return player.toString().substring(0, 4);
        }

        @Override
        public void send(UUID player, Route route, String sha1) {
            String kind = route.id().contains(":") ? route.id().substring(0, route.id().indexOf(':')) : route.id();
            sends.computeIfAbsent(player, ignored -> new ArrayList<>()).add(kind);
            sendsWithPack.computeIfAbsent(player, ignored -> new ArrayList<>()).add(kind + ":" + sha1);
            assertTrue(route.url().endsWith(sha1), "a route is sent with the hash of the pack it serves");
        }

        @Override
        public void notReady(UUID player) {
            notReady++;
        }

        @Override
        public void warn(String message) {
        }

        @Override
        public void detail(String message) {
        }

        @Override
        public long nowMillis() {
            return 1_000_000L + tick * 50L;
        }

        @Override
        public PackDelivery.Cancellable later(long ticks, Runnable task) {
            boolean[] flag = {false};
            dueAt.add(new long[]{tick + ticks});
            scheduled.add(task);
            cancelled.add(flag);
            return () -> flag[0] = true;
        }

        @Override
        public void onServerThread(Runnable task) {
            serverThread.add(task);
        }

        @Override
        public boolean prepareAlternate(String sha1, String lastFailure, Runnable done) {
            if (!remotePossible || sha1.equals(remoteSha)) return false;
            if (remote.join(done)) preparations++;
            return true;
        }

        @Override
        public boolean progressing(UUID player) {
            return false;
        }

        @Override
        public boolean aborted(UUID player) {
            return false;
        }
    }
}
