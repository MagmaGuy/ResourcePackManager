package com.magmaguy.resourcepackmanager.bungee;

import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage;
import net.md_5.bungee.api.config.ListenerInfo;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.connection.Server;
import net.md_5.bungee.api.event.PluginMessageEvent;
import net.md_5.bungee.api.event.ServerConnectedEvent;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.api.plugin.Plugin;
import net.md_5.bungee.event.EventHandler;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.logging.Logger;

/**
 * Hands this proxy's network key to each backend as players connect to it.
 *
 * <p>Same push model as the Velocity side, and for the same reason: a backend's only
 * route to the proxy is a clientbound plugin message, which proxies drop for channels
 * the player's client has not registered. Pushing writes straight to the backend
 * connection, which exists in every topology including proxy and backends on separate
 * machines.</p>
 *
 * <p>Bungee has no shared secret to sign the grant with — {@code ip_forward} is a plain
 * boolean — so this rests on the assumption Bungee networks already make: that backends
 * are reachable only by their proxy. It adds no trust that {@code ip_forward} does not
 * already require.</p>
 */
public final class BungeeNetworkKeyGrantListener implements Listener {

    /** Must match the backend's channel exactly. */
    public static final String CHANNEL = "rspm:network";

    private static final String GRANT = "KEY_GRANT";

    /** Backends we have already announced once, purely to keep the log readable. */
    private final java.util.Set<String> announced = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private final Plugin plugin;
    private final Logger logger;
    private final String networkKey;

    /** What the check of the proxy's own port found, told to each backend with its address. */
    private final java.util.function.Supplier<BackendAddressMessage.ProxyPort> proxyPortState;

    /** Told the server a key went to, and the address the player's connection to it was made from. */
    private final java.util.function.BiConsumer<String, InetAddress> sent;

    public BungeeNetworkKeyGrantListener(Plugin plugin, Logger logger, String networkKey,
                                         java.util.function.Supplier<BackendAddressMessage.ProxyPort> proxyPortState,
                                         java.util.function.BiConsumer<String, InetAddress> sent) {
        this.sent = sent;
        this.plugin = plugin;
        this.logger = logger;
        this.networkKey = networkKey;
        this.proxyPortState = proxyPortState;
    }

    /** Registers the channel and this listener. */
    public void register() {
        plugin.getProxy().registerChannel(CHANNEL);
        plugin.getProxy().getPluginManager().registerListener(plugin, this);
        logger.info("[RSPM] Network key provisioning ready on " + CHANNEL
                + "; backends are keyed as players connect.");
    }

    @EventHandler
    public void onServerConnected(ServerConnectedEvent event) {
        Server backend = event.getServer();
        if (backend == null || networkKey == null || networkKey.isBlank()) return;
        ServerInfo info = backend.getInfo();
        String name = info == null ? "unknown" : info.getName();
        // Sent on every connect rather than once per backend: a keyed backend discards it,
        // and a grant that was rejected earlier gets retried once the operator fixes the cause.
        backend.sendData(CHANNEL, (GRANT + ":" + networkKey).getBytes(StandardCharsets.UTF_8));
        if (info != null) sent.accept(name, connectedFrom(event.getPlayer()));
        // Then the address this proxy reaches the backend on, from config.yml. The backend may try it as
        // its own public address; signed with the key it now holds, and after it on the wire.
        if (info != null && info.getSocketAddress() instanceof java.net.InetSocketAddress address
                && event.getPlayer() != null) {
            BackendAddressMessage.ProxyPort state = proxyPortState == null ? null : proxyPortState.get();
            String message = new BackendAddressMessage(event.getPlayer().getUniqueId(), System.currentTimeMillis(),
                    address.getHostString(), state).encode(networkKey);
            backend.sendData(CHANNEL, message.getBytes(StandardCharsets.UTF_8));
        }
        // Announced once per backend so the log stays readable; the send itself is per connect.
        if (announced.add(name)) {
            logger.info("[RSPM] Offered the network key to backend '" + name + "' (unsigned).");
        }
    }

    /**
     * Keeps a player's client from writing to the proxy-to-backend channel. Everything on it is
     * authored by this proxy; a message a client sends on it is dropped here, whether or not this
     * proxy offers Java packs. A player could send a server a key of their own otherwise.
     */
    @EventHandler
    public void onPluginMessage(PluginMessageEvent event) {
        if (CHANNEL.equals(event.getTag())
                && event.getSender() instanceof ProxiedPlayer) {
            event.setCancelled(true);
        }
    }

    /** With bind_local_address BungeeCord connects players from the address of the listener they came to. */
    private static InetAddress connectedFrom(ProxiedPlayer player) {
        ListenerInfo listener = player == null || player.getPendingConnection() == null ? null
                : player.getPendingConnection().getListener();
        if (listener == null || !listener.isSetLocalAddress()
                || !(listener.getSocketAddress() instanceof InetSocketAddress bound)) return null;
        return bound.getAddress() == null || bound.getAddress().isAnyLocalAddress() ? null : bound.getAddress();
    }
}
