package com.magmaguy.resourcepackmanager.bungee;

import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;
import com.magmaguy.resourcepackmanager.http.gameport.ServerChannelInjector;
import com.magmaguy.resourcepackmanager.proxy.JavaPackDelivery;
import io.netty.channel.Channel;
import net.md_5.bungee.api.config.ListenerInfo;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.connection.Server;
import net.md_5.bungee.api.event.PluginMessageEvent;
import net.md_5.bungee.api.event.PostLoginEvent;
import net.md_5.bungee.api.event.ServerConnectedEvent;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.api.plugin.Plugin;
import net.md_5.bungee.api.scheduler.ScheduledTask;
import net.md_5.bungee.api.event.ProxyReloadEvent;
import net.md_5.bungee.event.EventHandler;
import net.md_5.bungee.event.EventPriority;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * BungeeCord side of Java pack delivery: attaches pack hosting to the proxy's listeners and
 * sends each backend the offer for a player once that player has landed on it.
 *
 * <p>BungeeCord opens its listeners after plugins enable and exposes them through no API, so
 * the listening channels are found by their declared type and the attachment is retried until
 * they exist.</p>
 *
 * <p>Public because BungeeCord's event bus calls the handlers reflectively and refuses a
 * handler on a class it cannot access.</p>
 */
public final class BungeeJavaDeliveryListener implements Listener {

    /**
     * Attempts close together first: a listener {@code greload} just bound takes connections before
     * pack hosting is on it, and a web request that arrives then reaches BungeeCord's login handler.
     */
    private static final long FAST_ATTACH_MILLIS = 10L;
    private static final int FAST_ATTACH_ATTEMPTS = 300;
    /** Then further apart, as at startup, where listeners bind once every plugin has enabled. */
    private static final long SLOW_ATTACH_MILLIS = 2_000L;
    private static final int SLOW_ATTACH_ATTEMPTS = 30;

    private final Plugin plugin;
    private final JavaPackDelivery delivery;
    private final List<Channel> attached = new ArrayList<>();
    private ScheduledTask attachTask;
    private int attachAttempts;
    /** Whether this round of attaching already told delivery that the port is served. */
    private boolean hookedReported;
    /** Why the last read of the proxy's listeners failed, if it did; named if attempts run out. */
    private RuntimeException lastReadFailure;
    /** Set when the plugin unregisters, so an attempt already running schedules nothing more. */
    private boolean stopped;
    private volatile boolean throttleUnavailable;

    BungeeJavaDeliveryListener(Plugin plugin, JavaPackDelivery delivery) {
        this.plugin = plugin;
        this.delivery = delivery;
    }

    void register() {
        plugin.getProxy().getPluginManager().registerListener(plugin, this);
        delivery.setOnBackendPackChanged(backend -> {
            for (ProxiedPlayer player : plugin.getProxy().getPlayers()) {
                Server server = player.getServer();
                if (server != null && server.getInfo().getName().equals(backend)) offer(player, server);
            }
        });
        delivery.setOnAddressChecked(address -> {
            for (ProxiedPlayer player : plugin.getProxy().getPlayers()) {
                if (address.equals(claimedAddress(player)) && player.getServer() != null) {
                    offer(player, player.getServer());
                }
            }
        });
        delivery.service().setHttpConnectionListener(this::releaseFromLoginThrottle);
        delivery.setProxyProtocolListener(this::proxyProtocol);
        scheduleAttach();
    }

    private synchronized void scheduleAttach() {
        if (stopped) return;
        if (attachTask != null) attachTask.cancel();
        attachAttempts = 0;
        hookedReported = false;
        lastReadFailure = null;
        attachTask = plugin.getProxy().getScheduler().schedule(plugin, this::attach, 0, FAST_ATTACH_MILLIS,
                TimeUnit.MILLISECONDS);
    }

    /**
     * {@code greload} closes every listener and binds new ones, which carry no pack hosting, and can
     * switch {@code proxy_protocol} on or off. Pack hosting attaches to the new listeners, and until
     * it has, status says the proxy's port is not served.
     */
    @EventHandler
    public void onProxyReload(ProxyReloadEvent event) {
        synchronized (attached) {
            attached.removeIf(listener -> !listener.isOpen());
        }
        if (boundAddresses().isEmpty()) delivery.listenerHooked(false, null);
        delivery.proxySettingsReloaded();
        scheduleAttach();
    }

    /**
     * BungeeCord counts every connection from an address against its login throttle
     * ({@code connection_throttle_limit} within {@code connection_throttle}) and closes the ones
     * over it, pack downloads included. A player who pinged, joined and then downloads a pack is
     * at that limit already. The proxy has its own call to take a connection back out of the
     * count, which it uses for status pings; a connection that turned out to be a web request is
     * taken out the same way, so downloads and this proxy's own address checks do not use up a
     * player's logins. Pack hosting keeps its own per-address limits.
     */
    private void releaseFromLoginThrottle(java.net.SocketAddress remote) {
        if (throttleUnavailable) return;
        try {
            Object proxy = plugin.getProxy();
            Object throttle = proxy.getClass().getMethod("getConnectionThrottle").invoke(proxy);
            if (throttle == null) return; // throttling is off
            throttle.getClass().getMethod("unthrottle", java.net.SocketAddress.class).invoke(throttle, remote);
        } catch (ReflectiveOperationException | RuntimeException differentBuild) {
            // This proxy build is laid out differently: downloads count against the throttle as before.
            throttleUnavailable = true;
        }
    }

    // Synchronized with attach, so an attempt running now cannot schedule another after this.
    synchronized void unregister() {
        stopped = true;
        if (attachTask != null) attachTask.cancel();
        synchronized (attached) {
            for (Channel listener : attached) ServerChannelInjector.eject(listener);
            attached.clear();
        }
    }

    // Synchronized with scheduleAttach, so an attempt never cancels the task a reload just started.
    private synchronized void attach() {
        if (stopped) {
            attachTask.cancel();
            return;
        }
        GamePortPackService service = delivery.service();
        String failure = null;
        try {
            List<Channel> listeners = listenerChannels();
            lastReadFailure = null;
            for (Channel listener : listeners) {
                if (ServerChannelInjector.injectWithoutWaiting(listener, service)) {
                    synchronized (attached) {
                        attached.add(listener);
                    }
                    listener.closeFuture().addListener(closed -> listenerClosed());
                }
            }
        } catch (ListenersChanging binding) {
            // The next attempt reads the set again; if every one fails, the cause is named at the end.
            lastReadFailure = binding.getCause() instanceof RuntimeException cause ? cause : binding;
        } catch (ReflectiveOperationException | RuntimeException unreadable) {
            failure = "could not attach to the proxy's listeners (" + unreadable.getClass().getSimpleName() + ")";
        }
        // Served as soon as one listener is; attempts go on until every listener in the config is,
        // so one that binds late is still attached and one that never binds costs nothing.
        int served = boundAddresses().size();
        if (served > 0 && !hookedReported) {
            hookedReported = true;
            delivery.listenerHooked(true, null);
        }
        if (served >= configuredListeners()) {
            attachTask.cancel();
        } else if (failure != null || ++attachAttempts >= FAST_ATTACH_ATTEMPTS + SLOW_ATTACH_ATTEMPTS) {
            if (failure == null && lastReadFailure != null) {
                failure = "could not read the proxy's listeners (" + lastReadFailure.getClass().getSimpleName() + ")";
            }
            if (served == 0) {
                delivery.listenerHooked(false, failure != null ? failure : "the proxy opened no listener to attach to");
            } else if (failure != null) {
                plugin.getLogger().warning("Java pack hosting serves " + served + " of the proxy's "
                        + configuredListeners() + " listeners and stopped attaching to the others: " + failure + ".");
            }
            attachTask.cancel();
        } else if (attachAttempts == FAST_ATTACH_ATTEMPTS) {
            attachTask.cancel();
            attachTask = plugin.getProxy().getScheduler().schedule(plugin, this::attach, SLOW_ATTACH_MILLIS,
                    SLOW_ATTACH_MILLIS, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * A listener pack hosting is on closed. {@code greload} closes every listener and binds new ones
     * before it fires {@link ProxyReloadEvent}, so the port is marked not served here, as it closes:
     * a join-address check that reaches it before pack hosting is back does not count. Runs on the
     * listener's event loop; {@link #attach()} never waits on one, so sharing its lock is safe.
     */
    private synchronized void listenerClosed() {
        try {
            if (boundAddresses().isEmpty()) {
                // A listener attached later in this round says again that the port is served.
                hookedReported = false;
                delivery.listenerHooked(false, null);
            }
        } catch (RuntimeException shuttingDown) {
            // The proxy is stopping; nothing is served after this anyway.
        }
    }

    /** How many game listeners the proxy's config opens; at least one. */
    private int configuredListeners() {
        try {
            int count = 0;
            for (ListenerInfo listener : plugin.getProxy().getConfig().getListeners()) {
                // Only network listeners can carry pack downloads; a unix-socket listener is not counted.
                if (listener.getSocketAddress() instanceof InetSocketAddress) count++;
            }
            return Math.max(1, count);
        } catch (RuntimeException | LinkageError unreadable) {
            return 1;
        }
    }

    /**
     * The proxy's listening game channels: the one collection of Netty channels the proxy object
     * holds, without the UDP query channels it keeps in the same collection.
     */
    private List<Channel> listenerChannels() throws ReflectiveOperationException {
        Object proxy = plugin.getProxy();
        List<Channel> channels = new ArrayList<>();
        for (Field field : proxy.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || !Collection.class.isAssignableFrom(field.getType())) continue;
            if (!(field.getGenericType() instanceof ParameterizedType type)
                    || type.getActualTypeArguments().length != 1
                    || type.getActualTypeArguments()[0] != Channel.class) continue;
            field.setAccessible(true);
            Object value = field.get(proxy);
            if (value instanceof Collection<?> collection) channels.addAll(serverChannelsIn(collection));
        }
        return channels;
    }

    /**
     * The listening channels in one of the proxy's channel collections, without its UDP query channels.
     *
     * @throws ListenersChanging when the proxy changed the collection while it was read
     */
    static List<Channel> serverChannelsIn(Collection<?> collection) {
        Object[] snapshot;
        try {
            snapshot = collection.toArray();
        } catch (RuntimeException changing) {
            throw new ListenersChanging(changing);
        }
        List<Channel> channels = new ArrayList<>();
        for (Object element : snapshot) {
            if (element instanceof io.netty.channel.ServerChannel channel) channels.add(channel);
        }
        return channels;
    }

    /** The sockets pack hosting is attached to, as the proxy bound them. */
    List<InetSocketAddress> boundAddresses() {
        List<InetSocketAddress> bound = new ArrayList<>();
        synchronized (attached) {
            for (Channel listener : attached) {
                if (listener.isOpen() && listener.localAddress() instanceof InetSocketAddress address) bound.add(address);
            }
        }
        return bound;
    }

    /** The port of the proxy's first listener, which is where players connect. */
    int listenerPort() {
        for (ListenerInfo listener : plugin.getProxy().getConfig().getListeners()) {
            if (listener.getSocketAddress() instanceof InetSocketAddress address) return address.getPort();
        }
        return -1;
    }

    /**
     * Whether the listener players connect to, the one {@link #listenerPort()} names, uses the PROXY
     * protocol ({@code proxy_protocol} in config.yml).
     */
    boolean proxyProtocol() {
        try {
            for (ListenerInfo listener : plugin.getProxy().getConfig().getListeners()) {
                if (listener.getSocketAddress() instanceof InetSocketAddress) return listener.isProxyProtocol();
            }
        } catch (RuntimeException | LinkageError unreadable) {
            // An older or different build: the decoder on the listener's connections still tells.
        }
        return false;
    }

    @EventHandler
    public void onPostLogin(PostLoginEvent event) {
        delivery.playerConnecting(claimedAddress(event.getPlayer()));
    }

    /**
     * Sends the offer once the backend connection carries game traffic, for the first server and
     * for every switch.
     *
     * <p>Not on {@code ServerSwitchEvent}: with current clients BungeeCord fires that while the
     * backend connection is still in its configuration phase, which is before this proxy hands
     * the backend its network key and at a point where Paper passes no plugin message on to
     * plugins. An offer sent then is lost, or arrives before the key that checks it. This event
     * fires when the backend has logged the player in, and running after the key listener keeps
     * the key ahead of the offer.</p>
     */
    @EventHandler(priority = EventPriority.HIGH)
    public void onServerConnected(ServerConnectedEvent event) {
        if (event.getServer() != null) offer(event.getPlayer(), event.getServer());
    }

    /**
     * Keeps a player's client from writing to the proxy-to-backend channel. Everything on it is
     * authored by this proxy; a message a client sends on it is dropped here.
     */
    @EventHandler
    public void onPluginMessage(PluginMessageEvent event) {
        if (BungeeNetworkKeyGrantListener.CHANNEL.equals(event.getTag())
                && event.getSender() instanceof ProxiedPlayer) {
            event.setCancelled(true);
        }
    }

    private void offer(ProxiedPlayer player, Server server) {
        String offer = delivery.offerFor(player.getUniqueId(), claimedAddress(player), server.getInfo().getName());
        if (offer != null) server.sendData(BungeeNetworkKeyGrantListener.CHANNEL, offer.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * BungeeCord keeps its listeners in a plain {@code HashSet}, which its bind callback adds to and
     * {@code stopListeners} clears on other threads. A read that overlaps either can fail, on current
     * Java with {@code ArrayIndexOutOfBoundsException} rather than a concurrent-modification error,
     * and says nothing about whether the listeners can be attached to.
     */
    static final class ListenersChanging extends RuntimeException {
        ListenersChanging(RuntimeException cause) {
            super("the proxy's listener set changed while it was read", cause, false, false);
        }
    }

    private static HostPort claimedAddress(ProxiedPlayer player) {
        InetSocketAddress host = player.getPendingConnection() == null ? null
                : player.getPendingConnection().getVirtualHost();
        return host == null ? null : HostPort.parse(host.getHostString(), host.getPort());
    }
}
