package com.magmaguy.resourcepackmanager.bedrock;

import com.google.gson.JsonObject;
import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.ResourcePackManager;
import com.magmaguy.resourcepackmanager.bedrock.converter.SoundDefinitionConverter;
import com.magmaguy.resourcepackmanager.bedrock.generic.DatapackItemBases;
import com.magmaguy.resourcepackmanager.bedrock.generic.ItemComponentSnapshot;
import com.magmaguy.resourcepackmanager.bedrock.items.CanonicalJson;
import com.magmaguy.resourcepackmanager.bedrock.items.ItemComponentSnapshots;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;
import com.magmaguy.resourcepackmanager.network.NetworkMode;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;

/**
 * Backend (Bukkit) implementation of {@link BedrockConverterContext}. Wires the
 * platform-neutral converter up to the Spigot plugin's {@code DefaultConfig},
 * {@code Bukkit.getPluginManager} (for Geyser/Floodgate detection), and
 * {@link GeyserDeployer} (for path resolution into
 * {@code plugins/Geyser-*\/custom_mappings/}).
 *
 * <p>A context is cheap and created for each conversion so it can carry that
 * run's cancellation token. Configuration and platform state are still read
 * live rather than cached.</p>
 */
public final class BukkitBedrockConverterContext implements BedrockConverterContext {
    private static volatile SoundDefinitionConverter.Result lastSoundConversion;
    private final BooleanSupplier runCancellation;
    /** Read once per context: the mix identity and the conversion must see the same set. */
    private Map<String, List<String>> declaredBaseItems;
    /** Read once per context, for the same reason. */
    private List<ItemComponentSnapshot> declaredItemComponents;

    /**
     * Adapter exposing MagmaCore's static {@code Logger} as the converter
     * module's {@code MixerLogger} interface. Lets every conversion message
     * land in the Bukkit console via the existing RPM logger formatting.
     */
    private static final MixerLogger LOGGER = new MixerLogger() {
        @Override public void info(String m) { Logger.info(m); }
        @Override public void warn(String m) { Logger.warn(m); }
        @Override public void collision(String m) { /* not used by the bedrock pipeline */ }
    };

    public BukkitBedrockConverterContext() {
        this(() -> false);
    }

    public BukkitBedrockConverterContext(BooleanSupplier runCancellation) {
        this.runCancellation = runCancellation == null ? () -> false : runCancellation;
    }

    @Override
    public MixerLogger logger() {
        return LOGGER;
    }

    @Override
    public boolean isPackOptimizationEnabled() {
        return DefaultConfig.isOptimizeResourcePack();
    }

    @Override
    public String pluginVersion() {
        return ResourcePackManager.plugin.getDescription().getVersion();
    }

    @Override
    public boolean isBedrockTargetPresent() {
        // Three independent reasons a Bedrock pack might be consumed downstream:
        //
        // 1. Local Geyser-Spigot — Bedrock players hit this backend directly
        //    through a Geyser instance on the same JVM. Pack served locally.
        // 2. Local Floodgate (without proxy) — covers standalone setups where
        //    Floodgate runs on the backend and pairs with some other Geyser.
        // 3. Network mode — proxy has Geyser+Floodgate, this backend has
        //    neither but its converted Bedrock pack is fetched over HTTP by
        //    the proxy plugin and merged into the network-wide pack. This is
        //    THE common production case (proxy-fronted multi-backend network),
        //    and missing it here caused the backend to silently skip Bedrock
        //    conversion and serve a 404 on /bedrock.zip to the proxy — see the
        //    Dec 2026 user report where a Velocity-forwarded Paper backend had
        //    no Floodgate/Geyser locally and produced no Bedrock pack despite
        //    NetworkMode reporting ACTIVE via the paper-global.yml signal.
        return Bukkit.getPluginManager().getPlugin("Geyser-Spigot") != null
                || Bukkit.getPluginManager().getPlugin("floodgate") != null
                || NetworkMode.isActive();
    }

    @Override
    public boolean isBedrockConversionEnabled() {
        return DefaultConfig.isBedrockConversionEnabled();
    }

    @Override
    public boolean isBedrockConverterDebug() {
        return DefaultConfig.isBedrockConverterDebug();
    }

    @Override
    public boolean isBedrockSoundConversionEnabled() {
        return DefaultConfig.isBedrockConvertSounds();
    }

    @Override
    public void soundsConverted(SoundDefinitionConverter.Result result) {
        lastSoundConversion = result;
    }

    /**
     * What the last sound conversion this session added, for /rspm status; {@code null} when none
     * ran since startup (sound conversion off, or the previous run's output was reused).
     */
    public static SoundDefinitionConverter.Result lastSoundConversion() {
        return lastSoundConversion;
    }

    @Override
    public synchronized Map<String, List<String>> declaredBaseItems() {
        if (declaredBaseItems == null) {
            Map<String, List<String>> read = new HashMap<>();
            try {
                Plugin oraxen = Bukkit.getPluginManager().getPlugin("Oraxen");
                if (oraxen != null) mergeDeclaredBaseItems(read, OraxenItemBases.read(oraxen.getDataFolder()));
            } catch (RuntimeException unreadable) {
                // A config RSPM cannot read only costs these items their declared base;
                // the filename heuristic still maps them as before.
                Logger.warn("Could not read Oraxen item materials for Bedrock conversion: " + unreadable.getMessage());
            }
            try {
                Plugin craftEngine = Bukkit.getPluginManager().getPlugin("CraftEngine");
                if (craftEngine != null && craftEngine.isEnabled())
                    mergeDeclaredBaseItems(read, CraftEngineItemBases.read(craftEngine.getClass().getClassLoader()));
            } catch (ReflectiveOperationException | LinkageError | RuntimeException unreadable) {
                // Same fallback when CraftEngine's API changed: the heuristic bases remain.
                Logger.warn("Could not read CraftEngine item materials for Bedrock conversion: " + unreadable);
            }
            // Every custom item whose stack sets an item_model also declares the base item
            // the client receives it on, including items with a custom item_model that the
            // plugin APIs above do not expose.
            Map<String, List<String>> fromStacks = new HashMap<>();
            for (ItemComponentSnapshot snapshot : declaredItemComponents()) {
                String model = snapshot.itemModel();
                if (model == null) continue;
                fromStacks.merge(model, List.of(snapshot.baseItem()), (existing, added) -> {
                    List<String> union = new ArrayList<>(existing);
                    for (String base : added) if (!union.contains(base)) union.add(base);
                    return List.copyOf(union);
                });
            }
            mergeDeclaredBaseItems(read, fromStacks);
            // Data packs make items without a plugin: the recipe, loot table or trade that
            // hands the stack out names its base item next to its item_model.
            try {
                mergeDeclaredBaseItems(read, DatapackItemBases.read(
                        ServerDatapacks.enabled(), this::isCancellationRequested).basesByModel());
            } catch (RuntimeException | LinkageError unreadable) {
                Logger.warn("Could not read the server's data packs for Bedrock conversion: " + unreadable);
            }
            declaredBaseItems = Map.copyOf(read);
        }
        return declaredBaseItems;
    }

    @Override
    public synchronized List<ItemComponentSnapshot> declaredItemComponents() {
        if (declaredItemComponents == null) {
            declaredItemComponents = isBedrockConversionEnabled()
                    ? ItemComponentSnapshots.collect(ResourcePackManager.plugin, this::isCancellationRequested)
                    : List.of();
        }
        return declaredItemComponents;
    }

    private static void mergeDeclaredBaseItems(Map<String, List<String>> into, Map<String, List<String>> declared) {
        declared.forEach((model, bases) -> into.merge(model, bases, (existing, added) -> {
            List<String> union = new ArrayList<>(existing);
            for (String base : added) if (!union.contains(base)) union.add(base);
            return List.copyOf(union);
        }));
    }

    /**
     * Short digest of {@link #declaredBaseItems()} and {@link #declaredItemComponents()} for
     * the mix identity, so changing an Oraxen or CraftEngine item's material, a data pack's
     * item stacks, or any custom item's components, reconverts even when the pack bytes stay
     * the same. Empty when nothing is declared, which keeps the identity of servers without them.
     */
    public String declaredBaseItemsDigest() {
        Map<String, List<String>> declared = declaredBaseItems();
        List<ItemComponentSnapshot> components = declaredItemComponents();
        if (declared.isEmpty() && components.isEmpty()) return "";
        StringBuilder identity = new StringBuilder(new TreeMap<>(declared).toString());
        if (!components.isEmpty()) {
            List<String> items = new ArrayList<>(components.size());
            // Items on one base item share a single prototype object; write it once.
            Map<JsonObject, String> prototypeText = new java.util.IdentityHashMap<>();
            for (ItemComponentSnapshot snapshot : components) {
                items.add(snapshot.source() + "|" + snapshot.itemId() + "|" + snapshot.baseItem() + "|"
                        + CanonicalJson.write(snapshot.patch()) + "|"
                        + prototypeText.computeIfAbsent(snapshot.prototype(), CanonicalJson::write));
            }
            items.sort(null);
            identity.append("|components=").append(String.join(";", items));
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest(identity.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException unavailable) {
            return Integer.toHexString(identity.toString().hashCode());
        }
    }

    @Override
    public boolean isCancellationRequested() {
        return Thread.currentThread().isInterrupted()
                || runCancellation.getAsBoolean()
                || com.magmaguy.magmacore.MagmaCore.isShutdownRequested(ResourcePackManager.plugin);
    }

    @Override
    public void deployMappingsIfNeeded(File mappingsFile) {
        GeyserDeployer.reconcileMappings(
                mappingsFile,
                DefaultConfig.isBedrockAutoDeployToGeyser());
    }

    @Override
    public File deployedMappingsFile() {
        if (!DefaultConfig.isBedrockAutoDeployToGeyser()) return null;
        return GeyserDeployer.mappingsTarget();
    }

    @Override
    public File previousDeployedMappingsFile() {
        return GeyserDeployer.ownedMappingsTarget();
    }

    @Override
    public File deployedMappingsProvenanceFile() {
        return GeyserDeployer.ownershipFile();
    }

    @Override
    public void beginPublishedArtifactSetMutation(File outputDir) {
        BedrockOutputPublication.invalidateCache();
    }

    @Override
    public boolean commitPublishedArtifactSet(File outputDir) {
        if (!BedrockOutputPublication.publishCurrent(outputDir, this::isCancellationRequested)) return false;
        GeyserPackProvider.packPublished();
        return true;
    }

    @Override
    public void invalidatePublishedArtifactSet(File outputDir) {
        BedrockOutputPublication.withdraw(outputDir);
    }

    @Override
    public boolean withdrawPublishedArtifactSet(File outputDir) {
        return BedrockOutputPublication.revokeAuthority(outputDir);
    }

    @Override
    public void removeDeployedMappingsIfNeeded() {
        // Cleanup is authoritative even when auto-deploy was just disabled: a
        // mapping copied by the previous configuration must not survive forever.
        GeyserDeployer.removeMappings();
    }

    @Override
    public File previousMappingsFile() {
        File outputDir = new File(ResourcePackManager.plugin.getDataFolder(), "output");
        BedrockOutputPublication.Snapshot publication = BedrockOutputPublication.current(outputDir);
        return publication == null ? null : publication.mappings();
    }
}
