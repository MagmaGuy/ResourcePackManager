package com.magmaguy.resourcepackmanager.network;

import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.ResourcePackManager;
import com.magmaguy.resourcepackmanager.http.NetworkKeyGrantSignature;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.nio.charset.StandardCharsets;

/**
 * Receives this backend's network key from the proxy.
 *
 * <p>A backend cannot derive the key on its own — that was the flaw in the previous
 * design — and it cannot ask for one either: its only route to the proxy is a
 * clientbound plugin message, which proxies drop for any channel the player's client
 * has not registered. So the proxy pushes instead, as soon as a player connects here.
 * The key is persisted, making this a once-per-backend event.</p>
 *
 * <p>Grants are only honoured while this backend holds no confirmed key. See
 * {@link NetworkMode#acceptProvisionedKey(String, boolean)}.</p>
 */
public final class NetworkKeyProvisioning implements PluginMessageListener {

    /** Kept separate from the Geyser entity bridge so the two cannot interfere. */
    public static final String CHANNEL = "rspm:network";

    /** Proxy → backend: "here is the network key." */
    private static final String GRANT = "KEY_GRANT";

    private static NetworkKeyProvisioning instance;

    private NetworkKeyProvisioning() {
    }

    public static void register() {
        if (instance != null || ResourcePackManager.plugin == null) return;
        // Only meaningful behind a proxy; a standalone server owns its own key.
        if (!NetworkMode.isActive()) return;

        instance = new NetworkKeyProvisioning();
        Bukkit.getMessenger().registerIncomingPluginChannel(ResourcePackManager.plugin, CHANNEL, instance);
        // Stated explicitly: when a key never arrives, the first thing to establish is
        // whether this backend was even listening. Without this line that is unknowable.
        Logger.info("Network key provisioning armed on channel " + CHANNEL
                + "; the proxy sends the key when a player first connects to this server.");

    }

    public static void unregister() {
        NetworkLinkCheck.stop();
        if (instance == null || ResourcePackManager.plugin == null) return;
        Bukkit.getMessenger().unregisterIncomingPluginChannel(ResourcePackManager.plugin, CHANNEL, instance);
        instance = null;
    }

    /** The Minecraft port has nothing to wait for any more. */
    public static void confirmed() {
        NetworkLinkCheck.stop();
    }

    /**
     * Handles the proxy's grant.
     *
     * <p>The {@code player} argument is the connection the message arrived on. The author is
     * the proxy, or the player's own client when the proxy does not have this plugin: with
     * it, the proxy drops such messages from players.</p>
     *
     * <p>When this backend is configured for Velocity modern forwarding it already holds
     * the forwarding secret, so it <em>requires</em> the grant to be signed with it. That
     * is what stops an attacker simply omitting the signature to dodge the check. Networks
     * without a secret — legacy forwarding and BungeeCord — accept an unsigned grant,
     * because no shared secret exists there to do better with. Such a key stays unconfirmed
     * until the proxy has shown that it has the same, see {@link NetworkLinkCheck}.</p>
     */
    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!CHANNEL.equals(channel) || message == null) return;
        String payload = new String(message, StandardCharsets.UTF_8).trim();
        if (payload.startsWith(com.magmaguy.resourcepackmanager.http.delivery.ProxyRouteMessage.PREFIX + ":")) {
            // The proxy's offer to serve this player's Java pack. Authenticated with the network key
            // inside acceptProxyRoute, because a client can write to this channel too.
            if (player != null) {
                com.magmaguy.resourcepackmanager.autohost.AutoHost.acceptProxyRoute(player, payload);
            }
            return;
        }
        if (payload.startsWith(com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage.PREFIX + ":")) {
            // The address the proxy reaches this backend on. Checked with the network key like the offer.
            if (player != null) {
                com.magmaguy.resourcepackmanager.autohost.AutoHost.acceptProxyAddress(player, payload);
            }
            return;
        }
        if (!payload.startsWith(GRANT + ":")) return;

        String body = payload.substring(GRANT.length() + 1).trim();
        int separator = body.indexOf(':');
        String grantedKey = separator < 0 ? body : body.substring(0, separator).trim();
        String presentedSignature = separator < 0 ? null : body.substring(separator + 1).trim();

        if (NetworkMode.getNetworkKey() != null && !NetworkMode.isKeyUnconfirmed()) {
            NetworkMode.acceptProvisionedKey(grantedKey, false);
            return;
        }
        // Read on every grant, not once: an operator who corrects paper-global.yml after a
        // rejection must be linked by the next player connection, without a restart.
        // Grants stop costing a read once a confirmed key is held (the early return above).
        final String secret;
        try {
            secret = readForwardingSecret();
        } catch (Exception failure) {
            Logger.warn("Rejected network key: could not read the forwarding authentication policy: "
                    + failure.getMessage());
            return;
        }
        if (secret != null && !NetworkKeyGrantSignature.verify(secret, grantedKey, presentedSignature)) {
            // The two causes need different fixes, so they get different messages. Telling a
            // BungeeCord operator to "match the forwarding secret" would be a wild goose chase:
            // Bungee has no such secret, and the real problem is a stale Velocity setting here.
            if (presentedSignature == null || presentedSignature.isBlank()) {
                Logger.warn("Rejected an unsigned network key from the proxy. This server has a Velocity "
                        + "forwarding secret set, so it requires signed keys, but the proxy sent none.");
                Logger.warn("On Velocity, switch player-info-forwarding-mode to modern. On BungeeCord, "
                        + "clear proxies.velocity.secret in paper-global.yml — that proxy "
                        + "has no forwarding secret and cannot sign.");
            } else {
                Logger.warn("Rejected a network key from the proxy: it was signed with a different "
                        + "forwarding secret than this server uses. Make the proxy's forwarding secret and "
                        + "this server's proxies.velocity.secret identical; until then it stays unlinked.");
            }
            return;
        }

        boolean accepted = NetworkMode.acceptProvisionedKey(grantedKey, secret != null);
        if (accepted) NetworkLinkCheck.stop();
        if (grantedKey.equals(NetworkMode.getNetworkKey())) NetworkLinkCheck.keyCameWith(player);
        if (accepted) {
            Logger.info("Run '/rspm status' here and on the proxy to confirm the fingerprints match.");
            // An offer for this very player may have arrived just ahead of the key.
            com.magmaguy.resourcepackmanager.autohost.AutoHost.networkKeyArrived();
        }
    }

    /**
     * Reads this backend's Velocity forwarding secret, when modern forwarding is set up.
     * Paper stores it in {@code paper-global.yml}, under {@code config/} on current
     * versions and at the server root on older ones.
     *
     * @return the secret, or {@code null} on any topology that does not use one
     */
    private static String readForwardingSecret() throws java.io.IOException,
            org.bukkit.configuration.InvalidConfigurationException {
        for (String path : new String[]{"config/paper-global.yml", "paper-global.yml"}) {
            File file = new File(path);
            try {
                YamlConfiguration config = new YamlConfiguration();
                config.load(file);
                String secret = config.getString("proxies.velocity.secret");
                if (secret != null && !secret.isBlank()) return secret;
            } catch (java.io.FileNotFoundException missing) {
                if (!java.nio.file.Files.notExists(file.toPath())) throw missing;
            }
        }
        return null;
    }
}
