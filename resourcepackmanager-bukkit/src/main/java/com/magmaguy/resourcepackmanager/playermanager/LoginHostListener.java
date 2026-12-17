package com.magmaguy.resourcepackmanager.playermanager;

import com.magmaguy.resourcepackmanager.autohost.AutoHost;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerLoginEvent;

/**
 * Reads the address a player connected to from the login event. Registered only on servers
 * that expose it nowhere else (Spigot); Paper has a direct accessor and discourages listening
 * to this event.
 */
public class LoginHostListener implements Listener {

    @EventHandler
    public void onPlayerLogin(PlayerLoginEvent event) {
        AutoHost.rememberLoginHost(event.getPlayer().getUniqueId(), event.getHostname());
    }
}
