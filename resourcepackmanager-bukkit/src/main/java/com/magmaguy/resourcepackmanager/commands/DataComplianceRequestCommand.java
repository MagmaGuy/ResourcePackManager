package com.magmaguy.resourcepackmanager.commands;

import com.magmaguy.magmacore.command.AdvancedCommand;
import com.magmaguy.magmacore.command.CommandData;
import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.ResourcePackManager;
import com.magmaguy.resourcepackmanager.autohost.AutoHost;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.List;

public class DataComplianceRequestCommand extends AdvancedCommand {

    public DataComplianceRequestCommand() {
        super(List.of("data_compliance_request"));
        setDescription("Saves a copy of what magmaguy.com stores for this server and its network");
        setPermission("resourcepackmanager.*");
        setUsage("/rspm data_compliance_request");
    }

    @Override
    public void execute(CommandData commandData) {
        new BukkitRunnable() {
            @Override
            public void run() {
                try {
                    List<String> found = AutoHost.dataComplianceRequest();
                    Logger.sendMessage(commandData.getCommandSender(), "Stored on magmaguy.com (saved in plugins/ResourcePackManager/data_compliance, with the data policy in ReadMe.md):");
                    found.forEach(line -> Logger.sendMessage(commandData.getCommandSender(), line));
                } catch (Exception e) {
                    Logger.sendMessage(commandData.getCommandSender(), "Failed to request data, check console for error logs!");
                    e.printStackTrace();
                }
            }
        }.runTaskAsynchronously(ResourcePackManager.plugin);
    }
}
