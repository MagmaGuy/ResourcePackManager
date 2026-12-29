package com.magmaguy.resourcepackmanager.commands;

import com.magmaguy.magmacore.command.AdvancedCommand;
import com.magmaguy.magmacore.command.CommandData;
import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.ResourcePackManager;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.List;

public class ReloadCommand extends AdvancedCommand {
    public ReloadCommand() {
        super(List.of("reload"));
        setDescription("Reloads the plugin");
        setPermission("resourcepackmanager.*");
        setUsage("/rspm reload");
    }

    public static void reloadPlugin(CommandSender sender) {
        // With a file it cannot read the plugin does not start again, and only a restart would bring back
        // hosting and this command. So the files are read before anything is stopped.
        String fault = unreadableSettings();
        if (fault != null) {
            Logger.sendMessage(sender, "&cNot reloaded, everything stays as it was. " + fault);
            return;
        }
        ResourcePackManager.plugin.onDisable();
        ResourcePackManager.plugin.onEnable();
        Logger.sendMessage(sender, "Reloaded the plugin!");
    }

    private static String unreadableSettings() {
        for (String name : List.of("config.yml", "data.yml")) {
            File file = new File(ResourcePackManager.plugin.getDataFolder(), name);
            if (!file.isFile()) continue;
            try {
                new YamlConfiguration().load(file);
            } catch (InvalidConfigurationException | IOException unreadable) {
                String reason = String.valueOf(unreadable.getMessage()).replaceAll("\\s+", " ").trim();
                return name + " cannot be read: " + reason.substring(0, Math.min(240, reason.length()));
            }
        }
        return null;
    }

    @Override
    public void execute(CommandData commandData) {
        reloadPlugin(commandData.getCommandSender());
    }
}