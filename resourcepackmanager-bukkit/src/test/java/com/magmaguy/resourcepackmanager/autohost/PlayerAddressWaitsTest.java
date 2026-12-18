package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import com.magmaguy.resourcepackmanager.http.delivery.LocalListeners;
import com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes;
import com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A standalone player whose only route is the address they connected through, driven through
 * the order of events a server goes through: the server thread and the address checks' I/O
 * thread are queues the test runs by hand, and the address checks are the real ones. The
 * player's offer follows {@code AutoHost.offerPack}: a route when the Minecraft port answers and
 * their address is confirmed, otherwise they wait.
 */
class PlayerAddressWaitsTest {
    private static final HostPort LAN = HostPort.parse("192.168.1.20", 25565);

    private final Queue<Runnable> mainThread = new ArrayDeque<>();
    private final Queue<Runnable> io = new ArrayDeque<>();
    private final List<UUID> sent = new ArrayList<>();
    private boolean hostingActive;
    /** Runs between finding no route and starting to wait, as another thread may. */
    private Runnable betweenRoutesAndWaiting = () -> { };

    // The address is one this server already confirmed, so its check needs no network.
    private final PlayerHostRoutes routes = new PlayerHostRoutes(new RouteVerifier(), io::add, null,
            new LocalListeners(List::of), () -> List.of(LAN.authority()));
    private final PlayerAddressWaits waits = new PlayerAddressWaits(mainThread::add, this::revisit);

    PlayerAddressWaitsTest() {
        routes.setOnChecked(waits::checked);
    }

    @Test
    void aPlayerWhoJoinedDuringTheFirstMixGetsThePackOnTheirAddressOnceHostingStarts() {
        UUID player = UUID.randomUUID();
        // Join: the Minecraft port is not answering yet.
        waits.remember(player, LAN, null);
        offer(player);
        assertTrue(waits.isWaiting(player));

        // The first mix is done: the port answers and holds the pack. Remote hosting and the
        // public address both failed, so nothing else ever offers this player the pack.
        hostingActive = true;
        waits.hostingStarted();
        runEverything();

        assertEquals(List.of(player), sent);
        assertFalse(waits.isWaiting(player));
    }

    @Test
    void aCheckThatFinishesWhileTheOfferIsBeingMadeStillWakesThePlayer() {
        hostingActive = true;
        UUID player = UUID.randomUUID();
        waits.remember(player, LAN, routes);
        // The check finishes on its own thread after the offer found no route, before the
        // player is marked as waiting.
        betweenRoutesAndWaiting = this::runIo;
        offer(player);
        betweenRoutesAndWaiting = () -> { };
        runEverything();

        assertEquals(List.of(player), sent);
    }

    @Test
    void aPlayerWhoLeftIsNotRevisited() {
        UUID player = UUID.randomUUID();
        waits.remember(player, LAN, null);
        offer(player);
        waits.forget(player);

        hostingActive = true;
        waits.hostingStarted();
        runEverything();

        assertEquals(List.of(), sent);
    }

    /** {@code AutoHost.offerPack} as far as this route goes. */
    private void offer(UUID player) {
        if (routeFor(player)) {
            waits.served(player);
            sent.add(player);
            return;
        }
        betweenRoutesAndWaiting.run();
        waits.waiting(player);
    }

    /** {@code AutoHost.revisitWaiting}: offers again only when a route now exists. */
    private void revisit(UUID player) {
        if (waits.isWaiting(player) && routeFor(player)) offer(player);
    }

    /** {@code AutoHost.routesFor}, the player's-address part: starts the check, uses it once confirmed. */
    private boolean routeFor(UUID player) {
        HostPort claimed = waits.host(player);
        if (!hostingActive || claimed == null) return false;
        routes.prepare(claimed);
        return routes.trustedBase(claimed) != null;
    }

    private void runIo() {
        Runnable task;
        while ((task = io.poll()) != null) task.run();
    }

    private void runEverything() {
        while (!io.isEmpty() || !mainThread.isEmpty()) {
            runIo();
            Runnable task;
            while ((task = mainThread.poll()) != null) task.run();
        }
    }
}
