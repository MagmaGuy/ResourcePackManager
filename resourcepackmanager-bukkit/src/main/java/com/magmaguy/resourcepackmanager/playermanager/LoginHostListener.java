package com.magmaguy.resourcepackmanager.playermanager;

import com.magmaguy.resourcepackmanager.autohost.AutoHost;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerLoginEvent;

/**
 * Reads the address a player connected to from the login event. Registered only on servers
 * that expose it nowhere else (Spigot); Paper has a direct accessor and discourages listening
 * to this event.
 */
public class LoginHostListener implements Listener {

    /** Last, and only for a player who is let in: nothing ever clears the address of one who was refused. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerLogin(PlayerLoginEvent event) {
        if (event.getResult() != PlayerLoginEvent.Result.ALLOWED) return;
        AutoHost.rememberLoginHost(event.getPlayer().getUniqueId(), event.getHostname());
    }
}
