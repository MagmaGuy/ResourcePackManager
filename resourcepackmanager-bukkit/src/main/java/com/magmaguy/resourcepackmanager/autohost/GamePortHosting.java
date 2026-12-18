package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.easyminecraftgoals.network.ServerNetworkAccess;
import com.magmaguy.resourcepackmanager.ResourcePackManager;
import com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier;
import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;
import com.magmaguy.resourcepackmanager.http.gameport.ServerChannelInjector;
import com.magmaguy.resourcepackmanager.utils.RSPLogger;
import io.netty.channel.Channel;
import org.bukkit.Bukkit;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Serves the Java pack on the Minecraft port of a standalone server.
 *
 * <p>Owns the lifetime of the {@link GamePortPackService} and its hook into the
 * server's listening channels. A server that binds late (Paper's late-bind) has
 * no listener when the plugin enables, so the hook is retried for a while.</p>
 */
final class GamePortHosting {

    private static final long RETRY_PERIOD_TICKS = 100L;
    private static final int MAX_RETRIES = 24;

    private static final List<Channel> injected = new CopyOnWriteArrayList<>();
    private static volatile GamePortPackService service;
    private static BukkitTask retryTask;

    private GamePortHosting() {
    }

    /**
     * Starts the service and hooks the listeners. Safe to call again.
     *
     * @param listening run on the server thread when the hook succeeds only on a later attempt
     */
    static synchronized void start(RouteVerifier verifier, Runnable listening) {
        if (service != null) return;
        service = new GamePortPackService(verifier::observe);
        if (hook() > 0) return;
        retryTask = Bukkit.getScheduler().runTaskTimer(ResourcePackManager.plugin, new Runnable() {
            private int attempts;

            @Override
            public void run() {
                if (service == null) {
                    cancelRetry();
                } else if (hook() > 0) {
                    cancelRetry();
                    listening.run();
                } else if (++attempts >= MAX_RETRIES) {
                    cancelRetry();
                }
            }
        }, 1L, RETRY_PERIOD_TICKS);
    }

    private static int hook() {
        GamePortPackService current = service;
        if (current == null) return 0;
        for (Channel listener : ServerNetworkAccess.listenerChannels()) {
            if (ServerChannelInjector.inject(listener, current)) {
                injected.add(listener);
                RSPLogger.detail("Same-port pack hosting is listening on " + listener.localAddress() + ".");
            }
        }
        return injected.size();
    }

    private static synchronized void cancelRetry() {
        if (retryTask != null) {
            retryTask.cancel();
            retryTask = null;
        }
    }

    static synchronized void stop() {
        cancelRetry();
        for (Channel listener : injected) ServerChannelInjector.eject(listener);
        injected.clear();
        GamePortPackService current = service;
        service = null;
        if (current != null) current.close();
    }

    /**
     * The sockets same-port hosting is attached to, as the server bound them. This is what a
     * player-supplied address is compared with before any request is sent to it.
     */
    static List<java.net.InetSocketAddress> boundAddresses() {
        List<java.net.InetSocketAddress> bound = new java.util.ArrayList<>();
        for (Channel listener : injected) {
            if (listener.isOpen() && listener.localAddress() instanceof java.net.InetSocketAddress address) {
                bound.add(address);
            }
        }
        return bound;
    }

    /** Whether connections on the Minecraft port can be answered over HTTP. */
    static boolean active() {
        return service != null && !injected.isEmpty();
    }

    static void publish(String sha1, File pack) {
        GamePortPackService current = service;
        String normalized = GamePortPackService.normalizeSha1(sha1);
        if (current == null || normalized == null || pack == null) return;
        current.publish(normalized, pack);
        current.retainOnly(Set.of(normalized));
    }

    static boolean progressing(UUID player) {
        GamePortPackService current = service;
        return current != null && current.isProgressing(player, 30_000L);
    }

    static boolean lastTransferAborted(UUID player) {
        GamePortPackService current = service;
        return current != null && current.lastTransferAborted(player);
    }

    /**
     * {@code url} carrying this player's delivery token, so the download is tracked as theirs. The token comes from
     * this server; the client's own UUID header is not trusted for that.
     */
    static String deliveryUrl(String url, UUID player) {
        GamePortPackService current = service;
        return current == null ? url : GamePortPackService.withDelivery(url, current.deliveryFor(player));
    }

    static void forget(UUID player) {
        GamePortPackService current = service;
        if (current != null) current.forgetDelivery(player);
    }

    static GamePortPackService.Stats stats() {
        GamePortPackService current = service;
        return current == null ? null : current.stats();
    }
}
