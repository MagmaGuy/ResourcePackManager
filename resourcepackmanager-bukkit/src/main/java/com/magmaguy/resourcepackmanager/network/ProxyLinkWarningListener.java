package com.magmaguy.resourcepackmanager.network;

import com.magmaguy.easyminecraftgoals.thirdparty.BedrockChecker;

import com.magmaguy.magmacore.nightbreak.NightbreakSetup;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/**
 * Re-surfaces the {@link ProxyLinkWarning} to operators as they connect, so
 * the "proxy is missing RSPM" diagnosis never depends on someone having read
 * the one-shot startup console. Also detects the proxy-only-Floodgate topology
 * — no Bedrock plugin on the backend at all — the moment a Bedrock player
 * arrives through the proxy, which is the only backend-observable signal that
 * this is a Bedrock network.
 */
public class ProxyLinkWarningListener implements Listener {

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();

        // Proxy-only-Floodgate discovery: if this backend is proxied+unkeyed
        // and a Bedrock player just arrived (recognised purely from the
        // forwarded connection), latch that observation so every surface —
        // this session and later boots — knows Bedrock is in play here.
        if (NetworkMode.isActive()
                && NetworkMode.getKeySource() == NetworkMode.KeySource.NONE
                && BedrockChecker.isBedrock(player)) {
            ProxyLinkWarning.noteBedrockBehindUnlinkedProxy();
        }

        if (ProxyLinkWarning.bedrockProxyLinkMissing() && BedrockChecker.isBedrock(player))
            NightbreakSetup.refreshNotices();
    }
}
