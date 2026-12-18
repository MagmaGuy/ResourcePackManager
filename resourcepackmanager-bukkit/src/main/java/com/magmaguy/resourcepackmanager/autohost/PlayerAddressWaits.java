package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Standalone players who have no route to the pack yet, and the address each one connected
 * through. A player waits here until a route appears.
 */
final class PlayerAddressWaits {
    private final Map<UUID, HostPort> hosts = new ConcurrentHashMap<>();
    private final Set<UUID> waiting = ConcurrentHashMap.newKeySet();
    private final Executor mainThread;
    private final Consumer<UUID> revisit;

    /**
     * @param mainThread runs a task on the server thread
     * @param revisit    on the server thread: the routes to this player's pack may have changed
     */
    PlayerAddressWaits(Executor mainThread, Consumer<UUID> revisit) {
        this.mainThread = mainThread;
        this.revisit = revisit;
    }

    /**
     * Notes the address a joining player connected through. It is kept even while the Minecraft
     * port is not answering yet, as during the first mix: {@link #hostingStarted} comes back to it.
     *
     * @param routes the address checks, or null while the Minecraft port is not answering
     */
    void remember(UUID id, HostPort claimed, PlayerHostRoutes routes) {
        if (claimed == null) return;
        hosts.put(id, claimed);
        if (routes != null) routes.prepare(claimed);
    }

    HostPort host(UUID id) {
        return hosts.get(id);
    }

    void waiting(UUID id) {
        waiting.add(id);
    }

    void served(UUID id) {
        waiting.remove(id);
    }

    boolean isWaiting(UUID id) {
        return waiting.contains(id);
    }

    Set<UUID> waitingNow() {
        return Set.copyOf(waiting);
    }

    boolean anyWaiting() {
        return !waiting.isEmpty();
    }

    /** A new lifecycle: nobody waits, but where each player connected stays known. */
    void clearWaiting() {
        waiting.clear();
    }

    void forget(UUID id) {
        waiting.remove(id);
        hosts.remove(id);
    }

    /**
     * A finished address check, on the I/O thread. Every player who connected through that address is looked
     * at again on the server thread: one still waiting for a first route is offered the pack, and one already
     * receiving it on another route gets this one to fall back on. Who that is is read on the server thread:
     * an offer there may have found no route just before this check finished and not be waiting yet. The
     * server thread runs that offer to its end before this task, so the player is either offered the
     * confirmed address by it or found here.
     */
    void checked(PlayerHostRoutes.Entry checked) {
        if (checked == null || checked.trust() != PlayerHostRoutes.Trust.TRUSTED) return;
        mainThread.execute(() -> {
            for (UUID id : playersAt(checked, hosts)) revisit.accept(id);
        });
    }

    /** The players a finished address check gives a route to: everyone who connected through it. */
    static List<UUID> playersAt(PlayerHostRoutes.Entry checked, Map<UUID, HostPort> hosts) {
        if (checked == null || checked.trust() != PlayerHostRoutes.Trust.TRUSTED) return List.of();
        List<UUID> found = new ArrayList<>();
        for (Map.Entry<UUID, HostPort> host : hosts.entrySet()) {
            if (checked.address().equals(host.getValue())) found.add(host.getKey());
        }
        return found;
    }

    /**
     * The Minecraft port began answering with a published pack. Every waiting player is looked at
     * again, which starts the check of the address they connected through.
     */
    void hostingStarted() {
        mainThread.execute(() -> {
            for (UUID id : Set.copyOf(waiting)) revisit.accept(id);
        });
    }
}
