package com.magmaguy.resourcepackmanager.itemsadder;

import com.magmaguy.magmacore.nightbreak.NightbreakSetup;

/** Optional integration. Review the effects before applying changes to ItemsAdder. */
public final class ItemsAdderWarningListener {
    private ItemsAdderWarningListener() {}

    public static void register() {
        NightbreakSetup.notice("Configure ItemsAdder",
                "To merge the packs, let ResourcePackManager handle hosting. This sets ItemsAdder to no-host, turns off "
                        + "its ZIP protections and JSON compression, then reloads ItemsAdder and exports its pack again.",
                "Configure and reload", player -> player.isOp() && player.hasPermission("resourcepackmanager.*")
                        && !ItemsAdderDismissedConfig.hasDismissed(player.getUniqueId())
                        && ItemsAdderDetector.needsConfiguration(),
                player -> player.performCommand("rspm itemsadder configure"),
                player -> player.performCommand("rspm itemsadder dismiss"));
    }
}
