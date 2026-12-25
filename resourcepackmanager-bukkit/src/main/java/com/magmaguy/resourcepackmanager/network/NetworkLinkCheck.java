package com.magmaguy.resourcepackmanager.network;

import com.magmaguy.easyminecraftgoals.network.ServerNetworkAccess;
import com.magmaguy.resourcepackmanager.http.gameport.LinkCheck;
import com.magmaguy.resourcepackmanager.http.gameport.ServerChannelInjector;
import com.magmaguy.resourcepackmanager.utils.RSPLogger;
import io.netty.channel.Channel;
import org.bukkit.entity.Player;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets the proxy confirm an unsigned network key on the Minecraft port, see {@link LinkCheck}.
 *
 * <p>Nothing is attached to the port before a player has brought such a key, and it is taken off again once the
 * key is confirmed. In between only connections from the address that player came from are looked at: behind a
 * proxy that is the proxy's.</p>
 */
final class NetworkLinkCheck {
    private static final int MAX_ADDRESSES = 8;

    private static final Set<InetAddress> addresses = ConcurrentHashMap.newKeySet();
    private static final List<Channel> attached = new ArrayList<>();
    private static LinkCheck check;

    private NetworkLinkCheck() {
    }

    /** {@code player} brought the key this server has now. Called on the server thread. */
    static synchronized void keyCameWith(Player player) {
        if (!NetworkMode.isKeyUnconfirmed()) {
            stop();
            return;
        }
        InetAddress address = connectedFrom(player);
        if (address == null || !addresses.contains(address) && addresses.size() >= MAX_ADDRESSES) return;
        addresses.add(address);
        if (check != null) return;
        check = new LinkCheck(NetworkMode::getNetworkKey, addresses::contains, NetworkMode::confirmKey);
        try {
            for (Channel listener : ServerNetworkAccess.listenerChannels())
                if (ServerChannelInjector.inject(listener, check)) attached.add(listener);
        } catch (RuntimeException | LinkageError unsupported) {
            // Confirming on the pack port, or by hand, still works.
        }
        RSPLogger.detail("Waiting for the proxy to confirm the network key on " + attached.size() + " Minecraft port(s).");
    }

    /** The key is another one, is confirmed, or the plugin stops. */
    static synchronized void stop() {
        addresses.clear();
        if (check != null) check.close();
        check = null;
        attached.forEach(ServerChannelInjector::ejectLinkCheck);
        attached.clear();
    }

    /** Where the connection really comes from, not the player's own address that the proxy passes on. */
    private static InetAddress connectedFrom(Player player) {
        try {
            InetSocketAddress raw = player == null ? null : player.spigot().getRawAddress();
            return raw == null ? null : raw.getAddress();
        } catch (RuntimeException | LinkageError unsupported) {
            return null;
        }
    }
}
