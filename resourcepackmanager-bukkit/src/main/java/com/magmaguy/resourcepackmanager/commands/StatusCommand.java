package com.magmaguy.resourcepackmanager.commands;

import com.magmaguy.magmacore.command.AdvancedCommand;
import com.magmaguy.magmacore.command.CommandData;
import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.ResourcePackManager;
import com.magmaguy.resourcepackmanager.autohost.AutoHost;
import com.magmaguy.resourcepackmanager.autohost.SelfHostRouteReport;
import com.magmaguy.resourcepackmanager.bedrock.BukkitBedrockConverterContext;
import com.magmaguy.resourcepackmanager.bedrock.converter.SoundDefinitionConverter;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.magmaguy.resourcepackmanager.craftengine.CraftEngineDelivery;
import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient;
import com.magmaguy.resourcepackmanager.http.NetworkKeyResolver;
import com.magmaguy.resourcepackmanager.mixer.Mix;
import com.magmaguy.resourcepackmanager.network.NetworkMode;
import com.magmaguy.resourcepackmanager.thirdparty.ThirdPartyResourcePack;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;

import java.io.File;
import java.util.List;
import java.util.Optional;

/**
 * {@code /rspm status} — operator-facing diagnostic dump.
 *
 * <p>The intent is "show me everything an operator could plausibly need when
 * something's broken, in one shot." Specifically:</p>
 * <ul>
 *   <li>Plugin meta — version, deploy mode (standalone vs network backend), network key</li>
 *   <li>Java pack state — mixed/not, file size, sha1, output path</li>
 *   <li>Bedrock pack state — generated/not, file size, Geyser mappings present, Geyser folder</li>
 *   <li>Hosting state — which delivery path is active (self-host vs remote vs neither), the
 *       actual URL clients will see, the resolved external host (raw + auto-detected public IP)</li>
 *   <li>Config flags — all the knobs that control the above so the operator doesn't have to
 *       open config.yml in another window</li>
 *   <li>Integration sanity — Floodgate and Geyser plugin presence, autoHost flag</li>
 * </ul>
 *
 * <p>Output is rendered with MagmaCore's color-tag syntax (&amp;-prefixed); the
 * client renders this in the chat / console as legacy section-symbol formatting.
 * Sections are visually separated by blank lines for readability in the chat log.</p>
 *
 * <p><b>Threading:</b> all values read here are either {@code volatile} accessors
 * or simple {@code static} config fields populated at boot. No network I/O —
 * in particular {@link com.magmaguy.resourcepackmanager.autohost.AutoHost#currentResolvedHost()}
 * never runs the public-IP probe — so calling this command must not slow down
 * the main thread.</p>
 *
 * <p><b>Permission:</b> {@code resourcepackmanager.*} (same as reload, since the
 * output reveals internal-state details that aren't useful to non-admins).</p>
 */
public class StatusCommand extends AdvancedCommand {
    public StatusCommand() {
        super(List.of("status"));
        setDescription("Show RSPM's current status (pack state, hosting mode, config, integrations).");
        setPermission("resourcepackmanager.*");
        setUsage("/rspm status");
    }

    @Override
    public void execute(CommandData commandData) {
        CommandSender sender = commandData.getCommandSender();

        // Top-of-report banner: the single most actionable misconfiguration a
        // Bedrock operator can hit — proxy present, RSPM absent from it — where
        // nothing else on this backend visibly breaks.
        if (com.magmaguy.resourcepackmanager.network.ProxyLinkWarning.bedrockProxyLinkMissing()) {
            Logger.sendMessage(sender, "&c&l⚠ Proxy is missing ResourcePackManager — Bedrock players get no pack.");
            Logger.sendMessage(sender, "&c  Install RSPM on the proxy (staged under plugins/ResourcePackManager/");
            Logger.sendMessage(sender, "&c  proxy-extension/) and restart it; details below.");
            Logger.sendMessage(sender, "");
        }

        // ---------- Plugin meta ----------
        Logger.sendMessage(sender, "&8&m----- &6&lRSPM Status &8&m-----");
        Logger.sendMessage(sender, "&7Version: &f" + ResourcePackManager.plugin.getDescription().getVersion());
        Logger.sendMessage(sender, "&7Deploy mode: &f" + (NetworkMode.isActive() ? "network-backend" : "standalone"));
        if (NetworkMode.isActive()) {
            // A non-secret hash prefix, so an operator can compare this backend with the
            // proxy without either side ever printing the key itself. Comparing these two
            // lines is the fastest way to tell a broken link from a working one.
            String key = NetworkMode.getNetworkKey();
            Logger.sendMessage(sender, "&7Network key fingerprint: &f" + (key == null || key.isBlank()
                    ? "&c(none yet — not linked to the proxy)"
                    : "&a" + networkKeyFingerprint(key)));
            Logger.sendMessage(sender, "&7Network key source: &f" + describeKeySource(NetworkMode.getKeySource()));
            if (NetworkMode.isKeyUnconfirmed()) {
                Logger.sendMessage(sender, "&e  Not confirmed yet, so this server is not registered with magmaguy.com. Update the plugin on the");
                Logger.sendMessage(sender, "&e  proxy too. It then confirms the key by itself, within a minute or two after a player came through");
                Logger.sendMessage(sender, "&e  it. If this stays, something between the two adds PROXY lines. Then compare the fingerprint with");
                Logger.sendMessage(sender, "&e  the proxy's. If they match, delete the line networkKeyUnconfirmed from data.yml and run /rspm reload.");
            }
        }
        Logger.sendMessage(sender, "");

        // ---------- Java pack state ----------
        File javaPack = Mix.getFinalResourcePack();
        boolean javaReady = javaPack != null && javaPack.isFile();
        Logger.sendMessage(sender, "&8&m----- &eJava Pack &8&m-----");
        Logger.sendMessage(sender, "&7Mixed: " + bool(javaReady));
        if (javaReady) {
            Logger.sendMessage(sender, "&7  Path: &f" + javaPack.getAbsolutePath());
            Logger.sendMessage(sender, "&7  Size: &f" + humanBytes(javaPack.length()));
            String sha1 = Mix.getFinalSHA1();
            if (sha1 != null && sha1.length() >= 8) {
                Logger.sendMessage(sender, "&7  SHA1 (first 8): &f" + sha1.substring(0, 8));
            }
        }
        Logger.sendMessage(sender, "");

        // ---------- Bedrock pack state ----------
        Logger.sendMessage(sender, "&8&m----- &bBedrock Pack &8&m-----");
        boolean bedrockEnabled = DefaultConfig.isBedrockConversionEnabled();
        Logger.sendMessage(sender, "&7Conversion enabled: " + bool(bedrockEnabled));
        File outputDir = new File(ResourcePackManager.plugin.getDataFolder(), "output");
        File bedrockZip = new File(outputDir, "ResourcePackManager_Bedrock.zip");
        File geyserMappings = new File(outputDir, "rspm_geyser_mappings.json");
        boolean bedrockReady = bedrockZip.isFile();
        boolean mappingsReady = geyserMappings.isFile();
        if (bedrockEnabled) {
            Logger.sendMessage(sender, "&7Bedrock pack: " + bool(bedrockReady)
                    + (bedrockReady ? " &8(" + humanBytes(bedrockZip.length()) + ")" : ""));
            Logger.sendMessage(sender, "&7Geyser mappings: " + bool(mappingsReady)
                    + (mappingsReady ? " &8(" + humanBytes(geyserMappings.length()) + ")" : ""));
            Logger.sendMessage(sender, "&7Auto-deploy to Geyser: " + bool(DefaultConfig.isBedrockAutoDeployToGeyser()));
            String geyserFolder = DefaultConfig.getBedrockGeyserFolder();
            if (geyserFolder != null && !geyserFolder.isBlank()) {
                Logger.sendMessage(sender, "&7Geyser folder override: &f" + geyserFolder);
            }
            java.util.Set<File> leftOut = com.magmaguy.resourcepackmanager.mixer.Mix.getBedrockExcludedFiles();
            if (!leftOut.isEmpty()) {
                Logger.sendMessage(sender, "&7Left out of Bedrock: &f" + leftOut.stream().map(File::getName)
                        .collect(java.util.stream.Collectors.joining(", ")));
            }
            sendSoundStatus(sender);
        }

        // Diagnostic: if conversion is enabled but the pack didn't get produced,
        // explain why in operator-readable terms. This is the most common
        // mis-diagnosed failure mode — operators see "Bedrock pack: ✗ no" and
        // assume the plugin is broken, when in reality the conversion was
        // skipped intentionally because no Bedrock target was detected. Calling
        // those reasons out here saves a Discord-support round trip.
        if (bedrockEnabled && !bedrockReady) {
            boolean networkActive = NetworkMode.isActive();
            boolean bedrockTargetPresent = new BukkitBedrockConverterContext().isBedrockTargetPresent();
            Logger.sendMessage(sender, "");
            Logger.sendMessage(sender, "&c⚠ Bedrock pack is not on disk — diagnostic:");
            if (!bedrockTargetPresent) {
                Logger.sendMessage(sender, "&c  No Bedrock target detected (no local Floodgate/Geyser-Spigot,");
                Logger.sendMessage(sender, "&c  not in network mode). Conversion intentionally skipped.");
                Logger.sendMessage(sender, "&c  Fix: install Floodgate on this backend (proxy setup) OR");
                Logger.sendMessage(sender, "&c  Geyser-Spigot (standalone setup), then /rspm reload.");
            } else if (networkActive) {
                // We ARE supposed to convert (network mode active) but the file is missing.
                // Most likely: mixer hasn't run yet, OR the converted pack is being
                // regenerated this very moment. Tell the operator both possibilities so
                // they can wait OR hunt for a stack trace upthread.
                Logger.sendMessage(sender, "&c  Network mode is active so this backend SHOULD produce a");
                Logger.sendMessage(sender, "&c  Bedrock pack. The file is missing — likely causes:");
                Logger.sendMessage(sender, "&c    • First mix cycle hasn't completed yet (wait ~30s after boot).");
                Logger.sendMessage(sender, "&c    • Mix scanned 0 items (check console for");
                Logger.sendMessage(sender, "&c      'Generic scanner: discovered 0 items definition files').");
                Logger.sendMessage(sender, "&c    • Conversion threw — search console for");
                Logger.sendMessage(sender, "&c      'BedrockConverter' WARN/ERROR lines.");
            }
        }

        // Diagnostic: network-mode backend with no proxy-side handoff path. The
        // backend produced (or will produce) a Bedrock pack, but the proxy needs
        // to actually serve it. If the proxy plugin isn't installed there's
        // nothing on this backend to detect that directly — but we can at least
        // remind the operator to check.
        if (NetworkMode.isActive() && bedrockReady) {
            Logger.sendMessage(sender, "&7  &oNetwork mode: pack is fetched by the proxy. If Bedrock");
            Logger.sendMessage(sender, "&7  &oclients still see vanilla items, verify the proxy has");
            Logger.sendMessage(sender, "&7  &oResourcePackManager.jar loaded");
            Logger.sendMessage(sender, "&7  &oand check the proxy log for 'ResourcePackManager' lines.");
        }
        Logger.sendMessage(sender, "");

        // ---------- Hosting / delivery ----------
        Logger.sendMessage(sender, "&8&m----- &dHosting &8&m-----");
        Logger.sendMessage(sender, "&7autoHost: " + bool(DefaultConfig.isAutoHost()));
        Logger.sendMessage(sender, "&7remoteHosting: " + bool(DefaultConfig.isRemoteHosting())
                + " &7endpointRegistry: " + bool(DefaultConfig.isEndpointRegistry())
                + " &7outsideChecks: " + bool(DefaultConfig.isOutsideChecks()));
        Logger.sendMessage(sender, "&7preferSelfHost: " + bool(DefaultConfig.isPreferSelfHost())
                + " &7selfHostForce: " + bool(DefaultConfig.isSelfHostForce())
                + " &7selfHostEnabled: " + bool(DefaultConfig.isSelfHostEnabled()));

        // Active delivery path resolved by looking at the three pieces of session state
        // that AutoHost actually sets: selfHostedUrl, rspUUID, done. Same precedence as
        // sendResourcePack() uses, so what we report here is what clients will get.
        String selfUrl = AutoHost.getSelfHostedUrl();
        String rspUuid = AutoHost.getRspUUID();
        boolean done = AutoHost.isDone();
        List<String> joinedAddresses = AutoHost.getPlayerAddressesInUse();
        String activePath;
        String activeUrl;
        if (!DefaultConfig.isAutoHost() && !DefaultConfig.isSelfHostForce()) {
            activePath = "&7off (autoHost: false)";
            activeUrl = null;
        } else if (!done && !joinedAddresses.isEmpty()) {
            activePath = "&aSAME PORT &7(each player gets it on the address they joined with)";
            activeUrl = null;
        } else if (!done && !DefaultConfig.isRemoteHosting()) {
            activePath = NetworkMode.isActive() && !DefaultConfig.isSelfHostForce()
                    ? "&7per-player proxy offers (see Java delivery below)"
                    : "&7no shared self-hosted URL yet";
            activeUrl = null;
        } else if (!done) {
            activePath = "&e(not yet ready - mixing, verifying hosting, or uploading)";
            activeUrl = null;
        } else if (selfUrl != null) {
            activePath = "&aSELF-HOSTED &7(" + AutoHost.getPrimarySelfLabel() + ")";
            activeUrl = selfUrl;
        } else if (rspUuid != null) {
            activePath = "&aREMOTE (magmaguy.com)";
            activeUrl = MagmaguyRspClient.hostedPackUrl(rspUuid);
        } else {
            activePath = "&c(none — hosting disabled or failed)";
            activeUrl = null;
        }
        Logger.sendMessage(sender, "&7Active delivery: " + activePath);
        if (activeUrl != null) {
            Logger.sendMessage(sender, "&7  URL: &f" + activeUrl);
        }
        if (rspUuid != null) {
            Logger.sendMessage(sender, "&7  Remote session UUID: &f" + rspUuid);
        }

        // Diagnostic detail for the self-host sanity-check chain. Even when remote
        // is currently active, this shows WHY self-host was skipped (or what the
        // resolved host looks like for the next initialize() retry).
        String resolvedHost = AutoHost.currentResolvedHost();
        Logger.sendMessage(sender, "&7Resolved external host: &f"
                + (resolvedHost == null ? "&c(null)" : resolvedHost));
        Optional<String> publicIpCache = AutoHost.getCachedPublicIp();
        String publicIpDisplay;
        if (!DefaultConfig.isOutsideChecks()) {
            publicIpDisplay = "&7off (outsideChecks: false)";
        } else if (publicIpCache == null) {
            publicIpDisplay = "&8(not detected yet — set selfHostExternalHost to skip auto-detect)";
        } else if (publicIpCache.isEmpty()) {
            publicIpDisplay = "&c(detect failed — ipify/AWS unreachable)";
        } else {
            publicIpDisplay = "&a" + publicIpCache.get();
        }
        Logger.sendMessage(sender, "&7Public IP (auto-detected): " + publicIpDisplay);
        String externalHostCfg = DefaultConfig.getSelfHostExternalHost();
        if (externalHostCfg != null && !externalHostCfg.isBlank()) {
            Logger.sendMessage(sender, "&7selfHostExternalHost (config): &f" + externalHostCfg);
        }
        String externalUrlCfg = DefaultConfig.getSelfHostExternalUrl();
        if (externalUrlCfg != null && !externalUrlCfg.isBlank()) {
            Logger.sendMessage(sender, "&7selfHostExternalUrl (config): &f" + externalUrlCfg);
        }
        int selfPort = DefaultConfig.getSelfHostPort();
        Logger.sendMessage(sender, "&7selfHostPort: &f"
                + (selfPort < 0 ? "auto (MC port + " + DefaultConfig.getNetworkHttpOffset() + ")" : String.valueOf(selfPort)));
        String lastSelfHostCheck = AutoHost.getLastSelfHostCheck();
        Logger.sendMessage(sender, "&7Last self-host check: &f"
                + (lastSelfHostCheck == null ? "&8(not run since startup)" : lastSelfHostCheck));
        // Shown only while a retry will actually run (network mode, preferSelfHost, magmaguy.com serving).
        String nextCheckLine = NetworkSelfHostHint.nextCheckLine(AutoHost.getNextSelfHostCheckMillis(),
                System.currentTimeMillis());
        if (nextCheckLine != null) Logger.sendMessage(sender, nextCheckLine);
        if (NetworkMode.isActive()) {
            List<String> listedHosts = AutoHost.getProxyListedHosts();
            if (listedHosts.isEmpty()) {
                Logger.sendMessage(sender, "&7Address the proxy lists for this backend: "
                        + "&8(not received yet; the proxy sends it when a player joins this server)");
            }
            for (String listed : listedHosts) {
                Logger.sendMessage(sender, "&7Address the proxy lists for this backend: &f" + listed + " "
                        + (!DefaultConfig.isOutsideChecks() ? "&8(not tried: outsideChecks is false)"
                        : NetworkSelfHostHint.proxyHostNote(listed, DefaultConfig.isAutoHost(),
                        DefaultConfig.isSelfHostEnabled(), DefaultConfig.isSelfHostForce(),
                        DefaultConfig.isPreferSelfHost() || !DefaultConfig.isRemoteHosting(),
                        externalHostCfg != null && !externalHostCfg.isBlank(),
                        externalUrlCfg != null && !externalUrlCfg.isBlank())));
            }
        }
        Logger.sendMessage(sender, "");

        sendDeliveryStatus(sender, done, selfUrl, javaPack, joinedAddresses);

        // ---------- Proxy deployment ----------
        Logger.sendMessage(sender, "&8&m----- &6Proxy deployment &8&m-----");
        Logger.sendMessage(sender, "&7Network proxy jar: &fResourcePackManager.jar");
        Logger.sendMessage(sender, "&7Use the same jar on Bukkit/Paper, Velocity, and BungeeCord.");
        Logger.sendMessage(sender, "&7If running a network, copy ResourcePackManager.jar to the proxy's plugins/ folder.");
        Logger.sendMessage(sender, "");

        // ---------- Integrations ----------
        Logger.sendMessage(sender, "&8&m----- &5Integrations &8&m-----");
        Logger.sendMessage(sender, "&7Floodgate plugin: " + bool(Bukkit.getPluginManager().isPluginEnabled("floodgate")));
        Logger.sendMessage(sender, "&7Geyser-Spigot plugin: " + bool(Bukkit.getPluginManager().isPluginEnabled("Geyser-Spigot")));
        if (Bukkit.getPluginManager().isPluginEnabled("CraftEngine")) {
            Logger.sendMessage(sender, "&7CraftEngine plugin: " + bool(true));
            if (CraftEngineDelivery.doubleDelivery()) {
                Logger.sendMessage(sender, "&c⚠ CraftEngine also sends its own pack on join, so players get it twice.");
                Logger.sendMessage(sender, "&c  Set resource-pack.delivery.send-on-join: false in");
                Logger.sendMessage(sender, "&c  plugins/CraftEngine/config.yml, then /ce reload all.");
            }
        }
        List<String> waitingPacks = ThirdPartyResourcePack.pendingSourceDescriptions();
        if (!waitingPacks.isEmpty()) {
            Logger.sendMessage(sender, "&7Waiting for resource packs: &f" + String.join(", ", waitingPacks));
            Logger.sendMessage(sender, "&7  &oMerged automatically once the plugin writes the file.");
        }
        Logger.sendMessage(sender, "&7Online players: &f" + Bukkit.getOnlinePlayers().size());

        Logger.sendMessage(sender, "&8&m-------------------------");
    }

    /**
     * How the Java pack reaches players: every route that was checked and what each check found,
     * what clients reported per route, and anything only the admin or their host can fix.
     * Prints addresses and counts only; no keys, tokens or player addresses.
     */
    private static void sendDeliveryStatus(CommandSender sender, boolean done, String selfUrl, File javaPack,
                                           List<String> joinedAddresses) {
        Logger.sendMessage(sender, "&8&m----- &dJava delivery &8&m-----");
        boolean network = NetworkMode.isActive();
        String samePort;
        if (!DefaultConfig.isSamePortHosting()) samePort = "&eoff (samePortHosting: false)";
        else if (network) samePort = "&7not used on a backend; the proxy serves the pack on its own port";
        else if (AutoHost.isSamePortHostingActive()) samePort = "&aanswering on Minecraft port " + Bukkit.getServer().getPort();
        else samePort = "&cnot available (could not attach to the server's listener)";
        Logger.sendMessage(sender, "&7Same-port hosting: " + samePort);

        List<SelfHostRouteReport> reports = AutoHost.getSelfHostRouteReports();
        boolean anyBlocked = false;
        for (SelfHostRouteReport report : reports) {
            anyBlocked |= report.blocked();
            Logger.sendMessage(sender, "&7Route &f" + report.label() + "&7: " + report.url());
            Logger.sendMessage(sender, "&7  Inside check: " + (report.internalFailure() == null
                    ? "&apassed" : "&cfailed &7(" + report.internalFailure() + ")"));
            if (report.outside() != null) {
                Logger.sendMessage(sender, "&7  Outside check: " + describeOutcome(report.outside().outcome())
                        + " &7(" + report.outside().detail() + ")");
            }
            if (report.outside() != null && report.ownFetchFailure() != null) {
                Logger.sendMessage(sender, "&7  From this server to its public address: &efailed &7("
                        + report.ownFetchFailure() + ")");
            }
            Logger.sendMessage(sender, "&7  Result: " + (report.accepted() ? "&ain use" : "&enot used")
                    + " &7- " + report.note());
        }

        if (network) {
            int[] offers = AutoHost.getProxyOfferCounts();
            Logger.sendMessage(sender, "&7Proxy delivery: " + (offers[2] == 0
                    ? "&eno offer from the proxy yet &7(it sends one per player; needs RSPM on the proxy)"
                    : "&aoffered &7for " + offers[0] + " of " + Bukkit.getOnlinePlayers().size() + " online players"
                    + (offers[1] > offers[0] ? " &7(" + (offers[1] - offers[0])
                    + " offers are for an older pack or carry no address; run /rspm status on the proxy)" : "")));
        }
        Logger.sendMessage(sender, "&7magmaguy.com: " + (!DefaultConfig.isRemoteHosting()
                ? "&7off (remoteHosting: false, including Bedrock relay uploads)"
                : DefaultConfig.isSelfHostForce() ? "&7off for Java (selfHostForce: true)"
                : AutoHost.isRemoteHoldingPack() ? "&aholds this pack" + (selfUrl != null ? " &7(second route)" : "")
                : AutoHost.isRemoteReportOverdue() ? "&cmay have deleted this pack &7(no report from this server for over"
                + " 6 hours; run /rspm reload)"
                : AutoHost.isRemoteUploadRejected() ? "&cpack is over the " + megabytes(MagmaguyRspClient.MAX_JAVA_UPLOAD_BYTES) + " MB limit"
                : !DefaultConfig.isAutoHost() ? "&7off (autoHost: false)"
                : selfUrl != null ? "&7not uploaded; it is uploaded if a client fails on self-hosting"
                : "&enot registered"));
        if (AutoHost.getRemoteAlternateNote() != null) {
            Logger.sendMessage(sender, "&7  " + AutoHost.getRemoteAlternateNote());
        }

        List<com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.RouteStats> stats = AutoHost.getClientRouteStats();
        if (stats.isEmpty()) {
            Logger.sendMessage(sender, "&7Client results: &8(no pack offered since startup)");
        } else {
            Logger.sendMessage(sender, "&7Client results since startup, per route:");
            for (var stat : stats) {
                Logger.sendMessage(sender, "&7  " + stat.label() + ": &f" + stat.offered() + " sent&7, &a"
                        + stat.loaded() + " loaded&7, " + (stat.failed() > 0 ? "&c" : "&7") + stat.failed() + " failed&7, "
                        + (stat.stalled() > 0 ? "&c" : "&7") + stat.stalled() + " stalled&7, " + stat.declined() + " declined");
            }
        }
        var samePortStats = AutoHost.getSamePortStats();
        if (samePortStats != null && samePortStats.connections() > 0) {
            Logger.sendMessage(sender, "&7Same-port downloads: &a" + samePortStats.completed() + " complete&7, "
                    + (samePortStats.aborted() > 0 ? "&e" : "&7") + samePortStats.aborted() + " broken off&7, "
                    + samePortStats.refused() + " refused (limits), " + samePortStats.notFound() + " not found");
        }
        long[] selfPort = AutoHost.getSelfPortDownloads();
        if (selfPort[0] + selfPort[1] > 0) {
            Logger.sendMessage(sender, "&7Self-host port downloads: &a" + selfPort[0] + " complete&7, "
                    + (selfPort[1] > 0 ? "&e" : "&7") + selfPort[1] + " broken off");
        }
        List<String> failures = AutoHost.getRecentClientFailures();
        for (String failure : failures) Logger.sendMessage(sender, "&7  &c" + failure);
        long untrusted = AutoHost.getPlayerAddressChecks().stream()
                .filter(entry -> entry.trust() == com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes.Trust.UNTRUSTED)
                .count();
        if (untrusted > 0) {
            Logger.sendMessage(sender, "&7Player-supplied addresses not used: &f" + untrusted
                    + " &7(not confirmed as leading to this server)");
        }

        if (!joinedAddresses.isEmpty()) {
            Logger.sendMessage(sender, "&7Route &fsame port, player's address&7: &aconfirmed &7for &f"
                    + String.join("&7, &f", joinedAddresses.subList(0, Math.min(JOINED_ADDRESSES_SHOWN, joinedAddresses.size())))
                    + (joinedAddresses.size() > JOINED_ADDRESSES_SHOWN
                    ? " &7and " + (joinedAddresses.size() - JOINED_ADDRESSES_SHOWN) + " more" : ""));
        }

        // What only the admin or their host can fix.
        boolean servedWhereTheyJoin = !network && AutoHost.isSamePortHostingActive();
        if (!DefaultConfig.isRemoteHosting() || DefaultConfig.isSelfHostForce()) {
            if (!done && DefaultConfig.isAutoHost() && !DefaultConfig.isSelfHostForce() && joinedAddresses.isEmpty()) {
                Logger.sendMessage(sender, network
                        ? "&7Check java-pack-delivery and /rspm status on your proxy if offers are missing."
                        : servedWhereTheyJoin
                        ? "&7Players get the pack on the address they join with, once it is confirmed to lead here."
                        : "&7Check the listener or set selfHostExternalUrl to an address players can reach.");
            }
            Logger.sendMessage(sender, "");
            return;
        }
        boolean tooLarge = javaPack != null && javaPack.length() > MagmaguyRspClient.MAX_JAVA_UPLOAD_BYTES;
        String externalUrlSetting = DefaultConfig.getSelfHostExternalUrl();
        if (DefaultConfig.isSelfHostEnabled() && !DefaultConfig.isSelfHostForce()
                && (externalUrlSetting == null || externalUrlSetting.isBlank())) {
            boolean servedFromMagmaguy = done && selfUrl == null && AutoHost.getRspUUID() != null;
            for (String hint : NetworkSelfHostHint.lines(new NetworkSelfHostHint.State(network, servedFromMagmaguy,
                    AutoHost.isSelfHostCheckFailed(), AutoHost.getProxyPortState(),
                    DefaultConfig.getSelfHostExternalHost(), AutoHost.getSelfHostServerPort(),
                    AutoHost.getProxyListedHosts(), AutoHost.getNextSelfHostCheckMillis() >= 0))) {
                Logger.sendMessage(sender, hint);
            }
        }
        if (done && selfUrl == null && anyBlocked && !network) {
            Logger.sendMessage(sender, "&7Self-hosting is optional here: magmaguy.com delivers the pack. To self-host,");
            Logger.sendMessage(sender, "&7  ask your host to let web (HTTP) traffic through to the Minecraft port, or to");
            Logger.sendMessage(sender, "&7  give this server a second port and set it as selfHostPort.");
        }
        if (!done && !joinedAddresses.isEmpty()) {
            Logger.sendMessage(sender, "&7No address works for every player. None is needed while they join with the ones above.");
        } else if (!done && (tooLarge || AutoHost.isRemoteUploadRejected())) {
            Logger.sendMessage(sender, "&c⚠ Needs action: the pack (" + (javaPack == null ? "?" : megabytes(javaPack.length()))
                    + " MB) is over the " + megabytes(MagmaguyRspClient.MAX_JAVA_UPLOAD_BYTES)
                    + " MB limit of magmaguy.com hosting and no self-hosted address passed its checks.");
            if (network) {
                Logger.sendMessage(sender, "&c  Install ResourcePackManager on the proxy so it serves the pack on the proxy's port,");
                Logger.sendMessage(sender, "&c  or point selfHostExternalUrl at a web server that forwards to this backend.");
            } else {
                Logger.sendMessage(sender, "&c  Ask your host to open the Minecraft port to web (HTTP) traffic or to allocate a");
                Logger.sendMessage(sender, "&c  second port for selfHostPort, or shrink the pack. Then run /rspm reload.");
            }
        } else if (!done && servedWhereTheyJoin && javaPack != null && javaPack.isFile()) {
            Logger.sendMessage(sender, "&e⚠ No address works for every player yet. Whoever joins, for example on a home network,");
            Logger.sendMessage(sender, "&e  gets the pack on the address they join with, once it is confirmed to lead here.");
            Logger.sendMessage(sender, "&e  For players elsewhere, check that this server can reach https://magmaguy.com.");
        } else if (!done && DefaultConfig.isAutoHost() && javaPack != null && javaPack.isFile()) {
            Logger.sendMessage(sender, "&e⚠ No route is delivering the pack yet. RPM keeps retrying; if this stays, check that");
            Logger.sendMessage(sender, "&e  this server can reach https://magmaguy.com and see the route results above.");
        }
        Logger.sendMessage(sender, "");
    }

    private static String describeOutcome(com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier.Outcome outcome) {
        return switch (outcome) {
            case VERIFIED -> "&areachable from outside";
            case VERIFIED_LOCALLY -> "&areaches this server";
            case BLOCKED -> "&cblocked";
            case WRONG_DESTINATION -> "&canother server answered";
            case UNKNOWN -> "&ecould not be checked";
        };
    }

    private static String megabytes(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.1f", bytes / 1_000_000.0);
    }

    /** Custom sounds on Bedrock: the setting, the packs whose sounds stay out, and what the last conversion added. */
    private static void sendSoundStatus(CommandSender sender) {
        boolean soundsEnabled = DefaultConfig.isBedrockConvertSounds();
        Logger.sendMessage(sender, "&7Custom sounds (bedrockConvertSounds): " + bool(soundsEnabled));
        if (!soundsEnabled) return;
        java.util.Set<File> soundsLeftOut = Mix.getBedrockSoundExcludedFiles();
        if (!soundsLeftOut.isEmpty()) {
            Logger.sendMessage(sender, "&7  Sounds left out: &f" + soundsLeftOut.stream().map(File::getName)
                    .collect(java.util.stream.Collectors.joining(", ")));
        }
        SoundDefinitionConverter.Result sounds = BukkitBedrockConverterContext.lastSoundConversion();
        if (sounds == null) {
            Logger.sendMessage(sender, "&7  Added: &8(not converted since startup; the previous output was reused)");
            return;
        }
        Logger.sendMessage(sender, "&7  Added: &f" + sounds.events() + " sounds, " + sounds.files() + " files, "
                + humanBytes(sounds.bytes()));
        List<java.util.Map.Entry<String, SoundDefinitionConverter.SourceTotals>> sources = sounds.bySource()
                .entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().bytes(), a.getValue().bytes()))
                .toList();
        int shown = Math.min(SOUND_SOURCES_SHOWN, sources.size());
        for (int i = 0; i < shown; i++) {
            var source = sources.get(i);
            Logger.sendMessage(sender, "&7    " + source.getKey() + ": &f" + source.getValue().files() + " files, "
                    + humanBytes(source.getValue().bytes()));
        }
        if (sources.size() > shown) {
            Logger.sendMessage(sender, "&7    &8(+" + (sources.size() - shown) + " more packs, see the console)");
        }
    }

    private static final int SOUND_SOURCES_SHOWN = 8;
    private static final int JOINED_ADDRESSES_SHOWN = 5;

    // ---------- Formatting helpers ----------

    /** Pretty boolean: green ✓ on true, red ✗ on false. Keeps the dump scannable. */
    private static String bool(boolean v) {
        return v ? "&a✓ yes" : "&c✗ no";
    }

    /**
     * Compact byte-count formatter. Uses 1024-based units, two-decimal precision
     * for MiB+ so a 4.1 MB pack reads "4.13 MiB" rather than "4220544 bytes."
     */
    private static String humanBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KiB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.2f MiB", bytes / (1024.0 * 1024));
        return String.format("%.2f GiB", bytes / (1024.0 * 1024 * 1024));
    }

    /**
     * Explains where the key came from, so "not linked" carries its own next step
     * instead of sending the operator to the wiki.
     */
    private static String describeKeySource(NetworkMode.KeySource source) {
        return switch (source) {
            case PROVISIONED -> "&aprovided by the proxy";
            case PERSISTED -> "&asaved on this server";
            case SEEDED_FROM_FLOODGATE -> "&aadopted from Floodgate's key";
            case NONE -> "&cnot set — the proxy sends one when a player next connects here";
        };
    }

    /** Stable, non-secret comparison value for proxy/backend diagnostics. */
    private static String networkKeyFingerprint(String key) {
        String hash = NetworkKeyResolver.shortHashForRelay(key);
        if (hash == null) return "(unresolved)";
        return hash.substring(0, Math.min(12, hash.length()));
    }
}
