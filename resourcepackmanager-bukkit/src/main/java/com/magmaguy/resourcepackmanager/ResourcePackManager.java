package com.magmaguy.resourcepackmanager;

import com.magmaguy.magmacore.MagmaCore;
import com.magmaguy.magmacore.command.CommandManager;
import com.magmaguy.magmacore.config.OutdatedConfigurationArchive;
import com.magmaguy.magmacore.initialization.PluginInitializationConfig;
import com.magmaguy.magmacore.initialization.PluginInitializationContext;
import com.magmaguy.magmacore.initialization.PluginInitializationState;
import com.magmaguy.magmacore.nightbreak.NightbreakPluginBootstrap;
import com.magmaguy.magmacore.nightbreak.NightbreakPluginHooks;
import com.magmaguy.magmacore.nightbreak.NightbreakPluginSpec;
import com.magmaguy.magmacore.nightbreak.NightbreakPluginHotSwap;
import com.magmaguy.magmacore.nightbreak.NightbreakPluginUpdater;
import com.magmaguy.magmacore.nightbreak.NightbreakSetupControls;
import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.autohost.AutoHost;
import com.magmaguy.resourcepackmanager.bedrock.BedrockConversion;
import com.magmaguy.resourcepackmanager.bedrock.BukkitBedrockConverterContext;
import com.magmaguy.resourcepackmanager.bedrock.GeyserPackProvider;
import com.magmaguy.resourcepackmanager.bedrock.bridge.GeyserBridgeInstaller;
import com.magmaguy.resourcepackmanager.commands.DataComplianceRequestCommand;
import com.magmaguy.resourcepackmanager.commands.ReloadCommand;
import com.magmaguy.resourcepackmanager.commands.StatusCommand;
import com.magmaguy.resourcepackmanager.commands.VerboseLoggingCommand;
import com.magmaguy.resourcepackmanager.config.BlueprintFolder;
import com.magmaguy.resourcepackmanager.itemsadder.ItemsAdderCommand;
import com.magmaguy.resourcepackmanager.itemsadder.ItemsAdderDismissedConfig;
import com.magmaguy.resourcepackmanager.itemsadder.ItemsAdderWarningListener;
import com.magmaguy.resourcepackmanager.config.DataConfig;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.magmaguy.resourcepackmanager.config.compatibleplugins.CompatiblePluginConfig;
import com.magmaguy.resourcepackmanager.config.compatibleplugins.CompatiblePluginConfigFields;
import com.magmaguy.resourcepackmanager.craftengine.CraftEngineDelivery;
import com.magmaguy.resourcepackmanager.mixer.Mix;
import com.magmaguy.resourcepackmanager.playermanager.PlayerManager;
import com.magmaguy.resourcepackmanager.thirdparty.ThirdPartyResourcePack;
import com.magmaguy.resourcepackmanager.update.BackendPluginUpdateArtifactProvider;
import org.bstats.bukkit.Metrics;
import org.bukkit.Bukkit;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;

public class ResourcePackManager extends JavaPlugin {

    public static final NightbreakPluginSpec NIGHTBREAK_PLUGIN_SPEC = new NightbreakPluginSpec(
            "ResourcePackManager", "resourcepackmanager", "resourcepackmanager.*",
            "resourcepackmanager.setup", "resourcepackmanager.initialize",
            "", "Reloaded ResourcePackManager.",
            false, false, false);

    public static JavaPlugin plugin;
    private NightbreakPluginUpdater.ListenerRegistration pluginUpdateListener;

    /**
     * The jar this plugin was installed from; JavaPlugin#getFile() is protected,
     * and the proxy install assist needs it to stage a byte-identical copy.
     */
    public java.io.File pluginJarFile() {
        return BackendPluginUpdateArtifactProvider.installedJar(getFile().toPath()).toFile();
    }

    @Override
    public void onEnable() {
        Bukkit.getLogger().info("\n" +
                "  ___  ___ ___ __  __                             \n" +
                " | _ \\/ __| _ \\  \\/  |__ _ _ _  __ _ __ _ ___ _ _ \n" +
                " |   /\\__ \\  _/ |\\/| / _` | ' \\/ _` / _` / -_) '_|\n" +
                " |_|_\\|___/_| |_|  |_\\__,_|_||_\\__,_\\__, \\___|_|  \n" +
                "                                    |___/         ");
        Bukkit.getLogger().info("ResourcePackManager v." + this.getDescription().getVersion());
        plugin = this;
        // The Geyser extension half of this jar only loads when Geyser starts, so a
        // swapped plugin would run against the old extension until a restart.
        NightbreakPluginHotSwap.requireRestartForUpdates(this,
                "its Geyser extension only loads when Geyser starts.");
        pluginUpdateListener = NightbreakPluginUpdater.onPluginUpdateDownloaded(
                this, result -> {
                    if (!BackendPluginUpdateArtifactProvider.recordDownloaded(
                            result.downloadedFile())) return;
                    Bukkit.getScheduler().runTask(this, () ->
                            GeyserBridgeInstaller.stageDownloadedUpdate(
                                    result.downloadedFile().toPath()));
                });

        // Load the small, local config surface needed to validate and host a
        // copied saved mix before MagmaCore waits for every soft dependency.
        // Plugin source discovery and staging still happen in the normal
        // dependency-aware initialization below.
        // /rspm reload calls onEnable directly after shutdown unregisters the owner.
        // Check the original bytes before DefaultConfig writes new keys and comments.
        OutdatedConfigurationArchive.register(this);
        OutdatedConfigurationArchive.archiveFor(this);
        new DataConfig();
        new DefaultConfig();
        new CompatiblePluginConfig();

        registerDeliveryListeners();
        // Bedrock players can join as soon as the server is up, while MagmaCore still waits for other plugins.
        GeyserPackProvider.register();

        NightbreakPluginBootstrap.startInitialization(this,
                new PluginInitializationConfig("ResourcePackManager", null, 10),
                NIGHTBREAK_PLUGIN_SPEC,
                new NightbreakPluginHooks() {
                    @Override
                    public void asyncInitialization(PluginInitializationContext initializationContext) {
                        ResourcePackManager.this.asyncInitialization(initializationContext);
                    }

                    @Override
                    public void syncInitialization(PluginInitializationContext initializationContext) {
                        ResourcePackManager.this.syncInitialization(initializationContext);
                    }

                    @Override
                    public void onInitializationSuccess() {
                        Logger.info("ResourcePackManager fully initialized!");
                    }

                    @Override
                    public void onInitializationFailure(Throwable throwable) {
                        throwable.printStackTrace();
                    }
                });
        Mix.publishVerifiedExistingMixAsync();
    }

    /**
     * The listeners pack delivery depends on: joins, quits and each client's reports on the pack it was sent.
     * They are registered before the saved pack is published at the end of {@link #onEnable}, which happens while
     * MagmaCore still waits for other plugins. Registered later, as they were, a failed download reported in
     * that gap was never heard: the delivery stayed "offered", the publication repeated once start-up finished
     * found it under way and sent nothing, and the player was left without the pack. /rspm reload unregisters
     * every listener of this plugin in {@link #onDisable}, so each enable registers them once.
     */
    private void registerDeliveryListeners() {
        // Behind a proxy, the network key and the proxy's offer to serve a player's pack arrive as plugin
        // messages when the player connects. A proxy that already holds the pack sends that offer once, so a
        // player who joined before this channel was listened to never got one. Registered whatever the hosting
        // settings are, as it always was: the key also links the Bedrock side. A no-op on standalone servers.
        com.magmaguy.resourcepackmanager.network.NetworkKeyProvisioning.register();
        if (!DefaultConfig.isAutoHost() && !DefaultConfig.isSelfHostForce()) return;
        Bukkit.getPluginManager().registerEvents(new PlayerManager(), this);
        // Paper tells a plugin which address a player connected to; Spigot only does at login.
        if (!com.magmaguy.easyminecraftgoals.network.ServerNetworkAccess.exposesVirtualHost()) {
            Bukkit.getPluginManager().registerEvents(
                    new com.magmaguy.resourcepackmanager.playermanager.LoginHostListener(), this);
        }
    }

    @Override
    public void onLoad() {
        MagmaCore.createInstance(this);
    }

    private volatile Metrics metrics;

    @Override
    public void onDisable() {
        // bStats runs its own scheduler thread; without this every reload leaves one
        // reporting for, and holding on to, the previous instance.
        if (metrics != null) {
            metrics.shutdown();
            metrics = null;
        }
        boolean shutdownDuringInitialization =
                MagmaCore.getInitializationState(this.getName())
                        == PluginInitializationState.INITIALIZING;
        MagmaCore.requestInitializationShutdown(this);
        Mix.cancelStartupReuse();
        if (pluginUpdateListener != null) {
            pluginUpdateListener.close();
            pluginUpdateListener = null;
        }
        Logger.info(shutdownDuringInitialization
                ? "Disabling ResourcePackManager during initialization"
                : "Disabling ResourcePackManager");
        ThirdPartyResourcePack.shutdown();
        AutoHost.shutdown();
        GeyserBridgeInstaller.unregister();
        com.magmaguy.resourcepackmanager.network.NetworkKeyProvisioning.unregister();
        GeyserPackProvider.unregister();
        HandlerList.unregisterAll(this);
        MagmaCore.shutdown(this);
    }

    private void asyncInitialization(PluginInitializationContext initializationContext) {
        initializationContext.step("Bedrock Mappings Pre-deploy");
        BedrockConversion.deployPreviousMappingsIfNeeded(new BukkitBedrockConverterContext());

        initializationContext.step("ItemsAdder Config");
        new ItemsAdderDismissedConfig();

        initializationContext.step("Mixer Folder");
        File mixerFolder = new File(getDataFolder(), "mixer");
        if (!mixerFolder.exists()) {
            mixerFolder.mkdirs();
        }
        ThirdPartyResourcePack.removeUnfinishedCopies(mixerFolder);
        com.magmaguy.resourcepackmanager.bedrock.BedrockOutputPublication.deleteLeftovers(new File(getDataFolder(), "output"));

        initializationContext.step("Blueprint Folder");
        BlueprintFolder.initialize();

        initializationContext.step("Pack Integrations");
        for (CompatiblePluginConfigFields compatiblePluginConfigFields : CompatiblePluginConfig.getCompatiblePlugins().values()) {
            ThirdPartyResourcePack.initializeThirdPartyResourcePack(compatiblePluginConfigFields);
        }
        CraftEngineDelivery.warnIfDoubleDelivery();
    }

    private void syncInitialization(PluginInitializationContext initializationContext) {
        initializationContext.step("Change Watchdog");
        ThirdPartyResourcePack.restoreApiRegistrations(
                com.magmaguy.resourcepackmanager.api.ResourcePackManagerAPI.thirdPartyResourcePackHashMap);
        ThirdPartyResourcePack.startResourcePackChangeWatchdog();

        initializationContext.step("Event Listeners");
        // The pack delivery listeners are registered in onEnable, before the saved pack is published.
        ItemsAdderWarningListener.register();
        // Self-gates on the proxy-missing-RSPM + Bedrock condition, so it is
        // cheap to register unconditionally and stays silent otherwise.
        Bukkit.getPluginManager().registerEvents(
                new com.magmaguy.resourcepackmanager.network.ProxyLinkWarningListener(), this);
        com.magmaguy.magmacore.nightbreak.NightbreakSetup.notice("Pack hosting unavailable",
                "Players cannot receive a pack from this server. Check the hosting report and review the configured address.",
                "Show delivery report", player -> player.hasPermission("resourcepackmanager.*")
                        && (DefaultConfig.isAutoHost() || DefaultConfig.isSelfHostForce())
                        && AutoHost.isPackUndeliverable(player),
                player -> player.performCommand("rspm status"));
        com.magmaguy.magmacore.nightbreak.NightbreakSetup.notice("Bedrock proxy missing ResourcePackManager",
                "Bedrock players cannot receive packs. Install the proxy extension on your proxy and restart it.",
                "Show installation steps",
                player -> player.isOp() && com.magmaguy.resourcepackmanager.network.ProxyLinkWarning.bedrockProxyLinkMissing(),
                com.magmaguy.resourcepackmanager.network.ProxyLinkWarning::warnPlayer);

        initializationContext.step("Geyser Bridge");
        GeyserBridgeInstaller.register();

        // The proxy's plugin channel is registered in onEnable, with the pack delivery listeners.

        // The Bedrock pack is offered to Geyser from onEnable on.

        initializationContext.step("Commands");
        CommandManager commandManager = new CommandManager(this, "resourcepackmanager");
        NightbreakPluginBootstrap.registerStandardCommands(this,
                commandManager,
                NIGHTBREAK_PLUGIN_SPEC,
                player -> NightbreakSetupControls.openPluginSetupShell(this, player, NIGHTBREAK_PLUGIN_SPEC),
                sender -> ReloadCommand.reloadPlugin(sender));
        commandManager.registerCommand(new com.magmaguy.magmacore.command.AdvancedCommand(java.util.List.of()) {
            {
                setPermission("resourcepackmanager.*");
                setUsage("/rspm");
                setDescription("Open ResourcePackManager or show status from console.");
                setSenderType(com.magmaguy.magmacore.command.SenderType.ANY);
            }

            @Override
            public void execute(com.magmaguy.magmacore.command.CommandData data) {
                if (!com.magmaguy.magmacore.nightbreak.NightbreakSetup.openGuide(data.getCommandSender(), false))
                    new StatusCommand().execute(data);
            }
        });
        commandManager.registerCommand(new ReloadCommand());
        commandManager.registerCommand(new VerboseLoggingCommand());
        commandManager.registerCommand(new DataComplianceRequestCommand());
        commandManager.registerCommand(new ItemsAdderCommand());
        commandManager.registerCommand(new StatusCommand());

        initializationContext.step("Metrics");
        metrics = new Metrics(this, 22867);

        initializationContext.step("Version Check");
        MagmaCore.checkVersionUpdate("118574", "https://nightbreak.io/plugin/resourcepackmanager/");
    }
}
