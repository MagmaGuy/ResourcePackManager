package com.magmaguy.resourcepackmanager.config;

import com.magmaguy.magmacore.config.ConfigurationEngine;
import com.magmaguy.magmacore.config.ConfigurationFile;
import com.magmaguy.magmacore.nightbreak.NightbreakPluginUpdater;
import com.magmaguy.magmacore.util.Logger;
import lombok.Getter;
import org.bukkit.configuration.file.FileConfiguration;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

public class DefaultConfig extends ConfigurationFile {

    private static DefaultConfig instance;

    /** The priorityOrder written to a new config.yml. Existing configs keep their own list. */
    public static final List<String> DEFAULT_PRIORITY_ORDER = List.of(
            "ResourcePackManager",
            "EliteMobs",
            "FreeMinecraftModels",
            "ModelEngine",
            "Nova",
            "ItemsAdder",
            "Oraxen",
            "CraftEngine",
            "BetterHUD",
            "ValhallaMMO",
            "MMOInventory",
            "vane-core",
            "RealisticSurvival");

    @Getter
    private static List<String> priorityOrder;
    @Getter
    private static boolean autoHost;
    @Getter
    private static volatile boolean remoteHosting = true;
    @Getter
    private static volatile boolean endpointRegistry = true;
    @Getter
    private static volatile boolean outsideChecks = true;
    @Getter
    private static boolean forceResourcePack;
    @Getter
    private static boolean removePreviousServerPacks;
    @Getter
    private static String resourcePackPrompt;
    @Getter
    private static String resourcePackRerouting;
    @Getter
    private static boolean optimizeResourcePack = true;
    @Getter
    private static boolean compressSounds = true;
    @Getter
    private static boolean bedrockConversionEnabled = true;
    @Getter
    private static boolean geyserExtensionAutoInstall = true;
    @Getter
    private static boolean bedrockAutoDeployToGeyser = true;
    @Getter
    private static String bedrockGeyserFolder = "";
    @Getter
    private static List<String> bedrockExcludedPacks = List.of();
    @Getter
    private static boolean bedrockConvertSounds = false;
    @Getter
    private static List<String> bedrockSoundExcludedPacks = List.of();
    @Getter
    private static boolean bedrockConverterDebug = false;
    @Getter
    private static volatile boolean verboseLogging = false;
    @Getter
    private static boolean selfHostEnabled = true;
    @Getter
    private static int selfHostPort = -1;
    @Getter
    private static int networkHttpOffset = 1;
    @Getter
    private static String selfHostExternalHost = "";
    @Getter
    private static String selfHostExternalUrl = "";
    @Getter
    private static boolean selfHostForce = false;
    @Getter
    private static boolean preferSelfHost = true;
    @Getter
    private static boolean samePortHosting = true;


    public DefaultConfig() {
        super("config.yml");
        instance = this;
    }

    @Override
    public void saveDefaults() {
        // Bukkit ignores comments on keys that only exist in the defaults. Materialize
        // missing keys and attach their comments before the very first write.
        boolean added = false;
        var defaults = fileConfiguration.getDefaults();
        for (String key : defaults.getKeys(false)) {
            if (!fileConfiguration.isSet(key) && !defaults.isConfigurationSection(key)) {
                fileConfiguration.set(key, defaults.get(key));
                added = true;
            }
        }
        if (added) initializeValues();
        super.saveDefaults();
    }

    /**
     * Applies verbose logging immediately and persists the choice across
     * restarts. The in-memory flag is changed only after the config save
     * succeeds, so a disk error cannot make runtime state disagree with the
     * value operators see in config.yml.
     *
     * @return true when the value was saved and applied
     */
    public static boolean setVerboseLogging(boolean enabled) {
        if (instance == null) {
            Logger.warn("Could not change verbose logging before the RSPM config was initialized.");
            return false;
        }

        // Changes this one value in the file as it is now, so an edit the admin made since the last reload stays.
        if (!com.magmaguy.magmacore.config.ConfigurationEngine.writeValue(
                enabled, instance.file, instance.fileConfiguration, "verboseLogging")) return false;
        verboseLogging = enabled;
        return true;
    }

    /**
     * Bukkit reads quoted booleans as strings and drops explicit YAML nulls. Both would otherwise become
     * the true default in getBoolean(). Check the original mapping before defaults can hide a bad value,
     * and persist a boolean so an invalid opt-out stays off across upgrades and reloads.
     */
    static void normalizeHostingSwitches(FileConfiguration config, Path source, Consumer<String> warn) {
        List<String> switches = List.of("remoteHosting", "endpointRegistry", "outsideChecks");
        if (switches.stream().allMatch(config::isBoolean)) return;
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        try (var reader = Files.newBufferedReader(source)) {
            Object root = new Yaml(new SafeConstructor(options)).load(reader);
            if (root == null) return;
            if (!(root instanceof Map<?, ?> values)) throw new IllegalArgumentException("Expected a mapping in config.yml");
            for (String key : switches) {
                if (!values.containsKey(key)) continue;
                Object value = values.get(key);
                if (value instanceof Boolean flag) {
                    config.set(key, flag);
                } else if (value instanceof String text &&
                        ("true".equalsIgnoreCase(text.trim()) || "false".equalsIgnoreCase(text.trim()))) {
                    config.set(key, Boolean.parseBoolean(text.trim()));
                } else {
                    warn.accept("Invalid " + key + " in ResourcePackManager/config.yml. Expected true or false. "
                            + "Disabling " + key + " for privacy.");
                    config.set(key, false);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not verify hosting settings in config.yml", e);
        }
    }

    @Override
    public void initializeValues() {
        normalizeHostingSwitches(fileConfiguration, file.toPath(), Logger::warn);
        NightbreakPluginUpdater.setAutoDownloadConfigDefault(fileConfiguration, false);

        priorityOrder = ConfigurationEngine.setList(
                List.of(
                        "Sets the list, from highest priority (top) to lowest priority (bottom), in which the resource" +
                                " packs will automatically resolve merge conflicts.",
                        "The defaults use plugin names. If you manually added your own resource pack in the mixer folder to be merged in, add its exact filename, including .zip in the name"),
                fileConfiguration, "priorityOrder", DEFAULT_PRIORITY_ORDER);

        autoHost = ConfigurationEngine.setBoolean(
                List.of("Send Java packs automatically, including offers signed by your proxy.",
                        "Leave this on for proxy delivery. Use remoteHosting below to prevent uploads.",
                        "selfHostForce overrides this setting and sends only the configured self-host URL."),
                fileConfiguration, "autoHost", true);

        remoteHosting = ConfigurationEngine.setBoolean(
                List.of("Allow Java registration, uploads and download fallback on magmaguy.com,",
                        "and Bedrock pack and mapping uploads to its relay. False keeps all pack files local",
                        "and also stops the port registration described at endpointRegistry.",
                        "What is stored there, and for how long: /rspm data_compliance_request saves the data policy.",
                        "For proxy-only Java delivery leave autoHost on and set selfHostEnabled and selfHostForce to false.",
                        "The outside checks have their own setting below."),
                fileConfiguration, "remoteHosting", true);

        endpointRegistry = ConfigurationEngine.setBoolean(
                List.of("Let your proxy look up this server's pack port on magmaguy.com. Used only behind a proxy, when this",
                        "server makes a Bedrock pack or has its own selfHostPort. Stored there: this server's IP address,",
                        "its Minecraft port and pack port, selfHostExternalHost if set, a random server ID and the time.",
                        "Only your network key can read it. It is deleted when the server stops, or about 30 minutes later.",
                        "Set false to store nothing. Then use selfHostPort: -1, match networkHttpOffset-v2 to the proxy's",
                        "network-http-offset-v2, and set endpoint-registry: false on the proxy."),
                fileConfiguration, "endpointRegistry", true);

        outsideChecks = ConfigurationEngine.setBoolean(
                List.of("Allow public IP detection and magmaguy.com reachability checks for pack links.",
                        "When off, use a configured selfHostExternalUrl or selfHostExternalHost that works from this server,",
                        "a locally verified listener or a signed proxy offer. Configure outside-checks separately on the proxy."),
                fileConfiguration, "outsideChecks", true);

        forceResourcePack = ConfigurationEngine.setBoolean(
                List.of("Sets whether the resource pack use will be forced to clients"),
                fileConfiguration, "forceResourcePack", false);
        removePreviousServerPacks = ConfigurationEngine.setBoolean(
                List.of("Removes all resource packs a player still has loaded when they join, before this plugin sends its own.",
                        "Useful when players arrive through a proxy or a server transfer, where the previous server's pack",
                        "(Nexo's, for example) otherwise stays active.",
                        "This also removes packs this server sends before the join, such as resource-pack in server.properties.",
                        "Only applies while this plugin sends packs to players (autoHost or selfHostForce)."),
                fileConfiguration, "removePreviousServerPacks", false);
        resourcePackPrompt = ConfigurationEngine.setString(
                List.of("Sets the message shown to players when they are prompted to accept the resource pack"),
                fileConfiguration, "resourcePackPrompt", "Use recommended resource pack?");
        resourcePackRerouting = ConfigurationEngine.setString(
                List.of(
                        "OPTIONAL: Copy the merged directory to a custom directory location. Useful for unusual setups, like people trying to host with a different plugin.",
                        "If you are hosting with a different plugin make sure to disable Auto-hosting here!",
                        "This will use the plugin directory as the base directory.",
                        "As an example, if you wanted to target ResourcePackManager's output folder, you'd do:",
                        "ResourcePackManage/output",
                        "If you don't know what any of what is written here means, just don't touch this setting!"),
                fileConfiguration, "resourcePackRerouting", "");

        optimizeResourcePack = ConfigurationEngine.setBoolean(
                List.of(
                        "Makes the Java and Bedrock resource packs smaller to download without changing how anything",
                        "looks or sounds. Textures are recompressed with every pixel kept and the zip carries less",
                        "bookkeeping per file. In the Bedrock pack, item models and animations that are the same are",
                        "stored once and the files carry no layout whitespace. FreeMinecraftModels model parts, which",
                        "only armor stands wear, share one plain inventory icon there instead of one picture each.",
                        "Changing this setting changes the packs once, so players download them one more time."),
                fileConfiguration, "optimizeResourcePack", true);
        compressSounds = ConfigurationEngine.setBoolean(
                List.of(
                        "Re-encodes long soundtracks in the Java resource pack at a lower quality, which makes the",
                        "download smaller. In a blind listening test the result could not be told from the original.",
                        "Only stereo tracks of ten seconds or longer are touched, and only when that saves a tenth or",
                        "more of the file. Sound effects and the Bedrock pack are left as they are.",
                        "Needs optimizeResourcePack. Changing this setting changes the pack once, so players download",
                        "it one more time."),
                fileConfiguration, "compressSounds", true);

        bedrockConversionEnabled = ConfigurationEngine.setBoolean(
                List.of("Enables automatic conversion of the merged Java resource pack to a Bedrock resource pack for GeyserMC."),
                fileConfiguration, "bedrockConversionEnabled", true);
        geyserExtensionAutoInstall = ConfigurationEngine.setBoolean(
                List.of(
                        "Automatically installs and updates the universal ResourcePackManager.jar as a Geyser extension for custom Bedrock entity models.",
                        "Set false to prevent future extension installation and update staging. Existing extension JARs must be removed while Geyser is stopped."),
                fileConfiguration, "geyserExtensionAutoInstall", true);
        bedrockAutoDeployToGeyser = ConfigurationEngine.setBoolean(
                List.of("Automatically copy the Geyser item mappings and the pack's translated names into Geyser's folder.",
                        "The Bedrock resource pack itself is not copied. Geyser gets it from ResourcePackManager."),
                fileConfiguration, "bedrockAutoDeployToGeyser", true);
        bedrockGeyserFolder = ConfigurationEngine.setString(
                List.of("Path to Geyser's own folder, for example Geyser-Spigot (not its packs folder). Leave empty to auto-detect."),
                fileConfiguration, "bedrockGeyserFolder", "");
        bedrockExcludedPacks = ConfigurationEngine.setList(
                List.of(
                        "Resource packs to leave out of the Bedrock conversion. Java players still get them.",
                        "Name them like in priorityOrder: a plugin name (for example ItemsAdder), or the filename of a",
                        "pack in the mixer folder, with or without .zip. Useful when another plugin already converts",
                        "a pack for Bedrock, or to keep the Bedrock pack smaller. Where a left-out pack replaced",
                        "another pack's model or texture, Bedrock shows the other pack's version."),
                fileConfiguration, "bedrockExcludedPacks", List.of());
        bedrockConvertSounds = ConfigurationEngine.setBoolean(
                List.of(
                        "Adds the custom sounds of the merged Java pack (every sounds.json outside the minecraft",
                        "namespace, and the .ogg files it names) to the Bedrock pack, so Bedrock players hear custom",
                        "sounds and songs too. Off by default: Bedrock players download the whole Bedrock pack",
                        "before they join, so a large songs pack makes every one of them wait. Replacements of",
                        "vanilla sounds are not converted."),
                fileConfiguration, "bedrockConvertSounds", false);
        bedrockSoundExcludedPacks = ConfigurationEngine.setList(
                List.of(
                        "Resource packs whose sounds stay out of the Bedrock pack when bedrockConvertSounds is on.",
                        "Their items, models and textures still convert, and Java players still get everything.",
                        "Name them like in bedrockExcludedPacks: a plugin name, or the filename of a pack in the",
                        "mixer folder, with or without .zip. Use it to keep a large songs pack out of the download."),
                fileConfiguration, "bedrockSoundExcludedPacks", List.of());

        bedrockConverterDebug = ConfigurationEngine.setBoolean(
                List.of(
                        "Enables verbose per-item / per-bone progress logging from the Bedrock conversion pipeline.",
                        "Default false — when Geyser is installed the converter walks every items definition in the",
                        "merged Java pack and previously emitted dozens to hundreds of progress and 'unsupported",
                        "Java condition X' lines per /reload, which looked alarming despite indicating normal",
                        "operation. Leave this off for clean console output; flip on if you are debugging a Bedrock",
                        "conversion issue and want to see every per-item / per-attachable / per-mapping step."),
                fileConfiguration, "bedrockConverterDebug", false);

        verboseLogging = ConfigurationEngine.setBoolean(
                List.of(
                        "Prints every step of resource pack preparation: each pack staged, each cluster merged,",
                        "each stability check, the hosting handshake, and so on.",
                        "Default false. Normally the only thing worth reporting is whether the pack ended up",
                        "reaching players and, if it did not, why. Turn this on when a pack is not behaving and",
                        "you want to see exactly which step produced the result."),
                fileConfiguration, "verboseLogging", false);

        // network-key is intentionally NOT a config option. The proxy owns the
        // network key: it establishes one at boot and pushes it to each backend
        // over the rspm:network plugin channel when a player connects there. This
        // backend reads its persisted key from data.yml first, seeds once from
        // plugins/floodgate/key.pem only as a fallback when Floodgate happens to
        // be installed here, and otherwise waits to be provisioned — Floodgate and
        // a shared key.pem are not required for the proxy↔backend link. The old
        // "paste this key into the proxy config" flow was a major source of
        // misconfiguration (typos silently broke the link) and is removed
        // entirely. See NetworkMode#getNetworkKey and, on the proxy side,
        // NetworkKeyAuthority.

        selfHostEnabled = ConfigurationEngine.setBoolean(
                List.of(
                        "Lets this server serve the resource pack itself: on the Minecraft port (see samePortHosting)",
                        "or on `selfHostPort`. With preferSelfHost on this is tried first; otherwise it is the fallback",
                        "when uploading to magmaguy.com fails or remoteHosting is false.",
                        "By default the server checks a local download and an outside request. /rspm status shows each check.",
                        "If no address passes, RPM uses remote hosting when allowed. Proxy delivery works independently.",
                        "Interaction with selfHostForce: forced=true always self-hosts regardless of this flag."),
                fileConfiguration, "selfHostEnabled", true);

        selfHostPort = ConfigurationEngine.setInt(
                List.of(
                        "Port for the separate self-host HTTP server. Not needed when samePortHosting works:",
                        "the pack is then served on the Minecraft port and this port can stay closed.",
                        "-1 (default) = auto-derive: HTTP port = Minecraft server port + networkHttpOffset-v2.",
                        "  This makes single-host networks (multiple backends on localhost) auto-stagger:",
                        "  each backend already has a unique MC port, so each gets a unique HTTP port,",
                        "  with zero admin configuration.",
                        "Set to any positive value to force an explicit port (legacy behaviour, default was 25567).",
                        "Behind a proxy that port is registered with magmaguy.com, see endpointRegistry."),
                fileConfiguration, "selfHostPort", -1);

        // Versioned key — `networkHttpOffset` (no suffix) was the v1 key with default 100.
        // That default broke on shared/managed Minecraft hosting (alienhost.me, Pterodactyl
        // tenants, etc.) where each game container gets only ~4–10 consecutive ports.
        // MC + 100 fell outside the container's allocated port range, the HTTP server
        // bound internally but the host firewall dropped external traffic, and the proxy
        // got a silent CONNECT_FAILED forever. v2 ships with default 1 so MC + 1 stays
        // well inside even the narrowest container allocations. Self-hosted admins who
        // have a real reason to use a bigger offset just set this knob; nothing forces
        // them to v1's 100.
        //
        // The old `networkHttpOffset` key is intentionally NOT read here — operators
        // who upgrade from v1 get the v2 default written to config.yml on next boot.
        // The dead v1 key sits in their config as a harmless artifact until they choose
        // to clean it up.
        networkHttpOffset = ConfigurationEngine.setInt(
                List.of(
                        "Fallback offset added to the Minecraft server port to derive the HTTP port when selfHostPort = -1.",
                        "Default 1 => MC 25565 -> HTTP 25566, MC 25584 -> HTTP 25585, etc.",
                        "Why 1: most shared / managed Minecraft hosting (Pterodactyl-based panels, etc.)",
                        "  allocates a narrow port range per container (often only 4–10 ports). Larger",
                        "  offsets land outside the range and the host firewall silently blocks the HTTP",
                        "  port. Offset 1 fits even tight allocations. Self-hosted admins with full port",
                        "  control can bump this to any value. Set the same offset on the proxy",
                        "  when endpointRegistry is off or no port announcement is available.",
                        "Note: if your host enables rcon by default on MC port + 1, choose 2 or 3 instead",
                        "  to avoid a collision. Check server.properties `rcon.port=`."),
                fileConfiguration, "networkHttpOffset-v2", 1);

        selfHostExternalHost = ConfigurationEngine.setString(
                List.of(
                        "Public hostname or IP that clients use to reach your self-host server.",
                        "Leave empty to auto-detect, in priority order:",
                        "  1. api.ipify.org / checkip.amazonaws.com (returns the public IPv4 of THIS host)",
                        "  2. Bukkit.getIp() (the server's bind address — usually 0.0.0.0 or a LAN IP)",
                        "  3. InetAddress.getLocalHost() (best-effort)",
                        "  4. localhost (last-resort fallback; clients outside the box won't reach this)",
                        "Unless selfHostForce=true, if auto-detection lands on a non-routable",
                        "address (10.*, 172.16-31.*, 192.168.*, 127.*) the reachability probe will fail",
                        "and the plugin will switch to remote hosting if allowed. Set this explicitly to your public",
                        "hostname (e.g. play.example.com) for the most reliable self-host setup."),
                fileConfiguration, "selfHostExternalHost", "");

        selfHostExternalUrl = ConfigurationEngine.setString(
                List.of(
                        "Optional complete URL players use to download the self-hosted Java resource pack.",
                        "Example: https://packs.example.com/rspm.zip (HTTPS defaults to external port 443).",
                        "Leave empty to keep the existing host detection and selfHostExternalHost/selfHostPort behavior.",
                        "When set, this exact URL is used for player delivery and the external reachability probe.",
                        "Include the public pack path; no /rspm.zip suffix is added automatically.",
                        "selfHostPort still controls the internal HTTP listener. Backend/proxy polling is unchanged.",
                        "Your reverse proxy must route this URL to the internal /rspm.zip endpoint and handle TLS.",
                        "Only HTTP/HTTPS URLs without embedded credentials or fragments are accepted.",
                        "An invalid value prevents self-hosting. Remote fallback requires remoteHosting: true."),
                fileConfiguration, "selfHostExternalUrl", "");

        selfHostForce = ConfigurationEngine.setBoolean(
                List.of(
                        "Skip ALL other delivery paths and force self-hosting.",
                        "Mainly for testing the self-host path. Bypasses both the reachability probe AND the remote upload.",
                        "When true, this overrides preferSelfHost and selfHostEnabled (self-hosting always happens)."),
                fileConfiguration, "selfHostForce", false);

        preferSelfHost = ConfigurationEngine.setBoolean(
                List.of(
                        "Default (true): try self-hosting first, then use magmaguy.com if allowed and no address passes.",
                        "Ignored when remoteHosting is false. Outside checks below apply when outsideChecks is true.",
                        "Each self-hosted address (the Minecraft port, then selfHostPort or selfHostExternalUrl) is checked:",
                        "  1. This server downloads a sample of the pack from its own listener.",
                        "  2. magmaguy.com requests the address from outside, and this server must see that request",
                        "     arrive. That proves outside players can reach it and that it is this server answering.",
                        "  3. This server tries the public address itself. Many routers do not allow that; it is",
                        "     reported in /rspm status but does not rule the address out.",
                        "A player whose download still fails is moved to another working route automatically.",
                        "Set to false to try remote hosting first, with verified self-hosting as fallback.",
                        "selfHostForce=true bypasses verification. selfHostEnabled=false disables automatic self-hosting."),
                fileConfiguration, "preferSelfHost", true);

        samePortHosting = ConfigurationEngine.setBoolean(
                List.of(
                        "Default (true): serve the resource pack on the Minecraft port itself, so no second port",
                        "has to be opened or allocated. Web requests for the pack are answered there; everything",
                        "else on the port is Minecraft as usual. Only the pack can be downloaded this way.",
                        "Used on standalone servers. Behind Velocity or BungeeCord the proxy does this instead",
                        "(java-pack-delivery in the proxy's ResourcePackManager config).",
                        "If something in front of the port only passes Minecraft traffic (some DDoS filters and",
                        "tunnels), the check fails and RPM uses selfHostPort or remote hosting.",
                        "Set to false to never answer web requests on the Minecraft port. Needs a restart."),
                fileConfiguration, "samePortHosting", true);
    }
}
