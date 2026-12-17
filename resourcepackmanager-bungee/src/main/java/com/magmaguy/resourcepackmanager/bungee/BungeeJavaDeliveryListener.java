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
import net.md_5.bungee.api.event.ServerSwitchEvent;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.api.plugin.Plugin;
import net.md_5.bungee.api.scheduler.ScheduledTask;
import net.md_5.bungee.event.EventHandler;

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

    private static final int MAX_ATTACH_ATTEMPTS = 30;

    private final Plugin plugin;
    private final JavaPackDelivery delivery;
    private final List<Channel> attached = new ArrayList<>();
    private ScheduledTask attachTask;
    private int attachAttempts;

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
        attachTask = plugin.getProxy().getScheduler().schedule(plugin, this::attach, 1, 2, TimeUnit.SECONDS);
    }

    void unregister() {
        if (attachTask != null) attachTask.cancel();
        synchronized (attached) {
            for (Channel listener : attached) ServerChannelInjector.eject(listener);
            attached.clear();
        }
    }

    private void attach() {
        GamePortPackService service = delivery.service();
        String failure = null;
        try {
            for (Channel listener : listenerChannels()) {
                if (ServerChannelInjector.inject(listener, service)) {
                    synchronized (attached) {
                        attached.add(listener);
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException unreadable) {
            failure = "could not attach to the proxy's listeners (" + unreadable.getClass().getSimpleName() + ")";
        }
        boolean done;
        synchronized (attached) {
            done = !attached.isEmpty();
        }
        if (done) {
            delivery.listenerHooked(true, null);
            attachTask.cancel();
        } else if (failure != null || ++attachAttempts >= MAX_ATTACH_ATTEMPTS) {
            delivery.listenerHooked(false, failure != null ? failure : "the proxy opened no listener to attach to");
            attachTask.cancel();
        }
    }

    /** The proxy's listening channels: the one collection of Netty channels the proxy object holds. */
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
            if (value instanceof Collection<?> collection) {
                for (Object element : new ArrayList<>(collection)) {
                    if (element instanceof Channel channel) channels.add(channel);
                }
            }
        }
        return channels;
    }

    /** The port of the proxy's first listener, which is where players connect. */
    int listenerPort() {
        for (ListenerInfo listener : plugin.getProxy().getConfig().getListeners()) {
            if (listener.getSocketAddress() instanceof InetSocketAddress address) return address.getPort();
        }
        return -1;
    }

    @EventHandler
    public void onPostLogin(PostLoginEvent event) {
        delivery.playerConnecting(claimedAddress(event.getPlayer()));
    }

    /** Fires once the player is on the backend, for the first server and for every switch. */
    @EventHandler
    public void onServerSwitch(ServerSwitchEvent event) {
        Server server = event.getPlayer().getServer();
        if (server != null) offer(event.getPlayer(), server);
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

    private static HostPort claimedAddress(ProxiedPlayer player) {
        InetSocketAddress host = player.getPendingConnection() == null ? null
                : player.getPendingConnection().getVirtualHost();
        return host == null ? null : HostPort.parse(host.getHostString(), host.getPort());
    }
}
