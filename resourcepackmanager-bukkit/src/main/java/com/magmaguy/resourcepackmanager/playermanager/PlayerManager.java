package com.magmaguy.resourcepackmanager.playermanager;

import com.magmaguy.easyminecraftgoals.thirdparty.BedrockChecker;
import com.magmaguy.resourcepackmanager.autohost.AutoHost;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;

public class PlayerManager implements Listener {

    /**
     * Packs stay on the client when a proxy or a server transfer moves a player between servers, so another
     * server's pack (Nexo's, for one) would stay active next to ours. Runs first on join, so packs that plugins on this server send
     * from their own join listeners are kept.
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void removePreviousServerPacks(PlayerJoinEvent event) {
        if (!DefaultConfig.isRemovePreviousServerPacks() || BedrockChecker.isBedrock(event.getPlayer())) return;
        event.getPlayer().removeResourcePacks();
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        // Don't push the pack synchronously on the join tick — the client isn't
        // ready to accept it yet and silently drops it (textures stay missing
        // until a later resend). AutoHost defers the send so it lands on a
        // settled client. See AutoHost#scheduleJoinSend.
        AutoHost.scheduleJoinSend(event.getPlayer());
    }

    @EventHandler
    public void onPlayerResourcePackStatus(PlayerResourcePackStatusEvent event) {
        // Self-heal: if the client reports the pack failed, re-push it a bounded
        // number of times instead of leaving the player to run /rspm reload.
        AutoHost.handleResourcePackStatus(event);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        AutoHost.forgetPlayer(event.getPlayer().getUniqueId());
    }
}
