package com.magmaguy.resourcepackmanager.bedrock;

import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Platform-neutral context passed into {@link BedrockConversion}. Implementations
 * carry the platform-specific data (plugin version, target detection, output paths)
 * and effectful platform-specific hooks (mappings deployment).
 *
 * <p>Two intended implementations:
 * <ul>
 *   <li>Bukkit/Spigot backend: reads {@code DefaultConfig}, {@code Bukkit.getPluginManager}
 *       (Geyser-Spigot/Floodgate detection), and copies mappings into the local
 *       {@code plugins/Geyser-*\/custom_mappings/} folder.</li>
 *   <li>Velocity/Bungee proxy: assumes Bedrock is the target (the proxy plugin only
 *       runs in network mode), and copies mappings into the proxy's
 *       {@code plugins/Geyser-Velocity\|Geyser-BungeeCord\|Geyser-*\/custom_mappings/}
 *       folder.</li>
 * </ul></p>
 *
 * <p>Why an interface rather than a record / configuration object: the
 * {@link #deployMappingsIfNeeded(File)} hook is genuinely effectful — it walks a
 * filesystem and decides where to copy a file — and platform-specific path
 * resolution is too gnarly to express as data. The other fields could be a
 * record, but keeping everything together lets each platform have one
 * cohesive context implementation.</p>
 */
public interface BedrockConverterContext {

    /**
     * Logger sink for all conversion-time messages. Reuses the mixer module's
     * {@link MixerLogger} so a platform wrapper can share a single implementation
     * across both the mix and the bedrock-conversion stages.
     */
    MixerLogger logger();

    /**
     * Plugin version string used in the Bedrock manifest's version triplet
     * (e.g. {@code "1.8.0"}). Doesn't strictly need to be a semver — Bedrock
     * cares about the triplet form, not the absolute value.
     */
    String pluginVersion();

    /**
     * True iff a Bedrock client could ever consume this output. Backend impl:
     * Geyser-Spigot OR Floodgate present. Proxy impl: always {@code true} (the
     * proxy plugin only loads when the admin deliberately installed it,
     * implying they have Bedrock players in mind).
     *
     * <p>When this returns {@code false}, {@link BedrockConversion#generate}
     * skips the entire pipeline as pure overhead.</p>
     */
    boolean isBedrockTargetPresent();

    /**
     * True iff Bedrock conversion is enabled in config. Backend reads from
     * {@code DefaultConfig.isBedrockConversionEnabled()}; proxy returns
     * {@code true} unconditionally (no config flag — the whole point of network
     * mode is Bedrock pack delivery).
     */
    boolean isBedrockConversionEnabled();

    /**
     * Deploy the newly-generated mappings JSON to the platform's Geyser
     * {@code custom_mappings/} folder. May be a no-op (e.g. when the platform
     * can't find Geyser, or the admin disabled auto-deploy). Called once per
     * successful conversion.
     */
    void deployMappingsIfNeeded(File mappingsFile);

    /**
     * Exact destination used by {@link #deployMappingsIfNeeded(File)}, when the
     * platform can expose it.  BedrockConversion uses this path to publish the
     * local pack, local mappings sidecar, and deployed Geyser mapping as one
     * rollback-capable artifact set.  A {@code null} result means deployment is
     * disabled or no local Geyser installation was found.
     */
    default File deployedMappingsFile() {
        return null;
    }

    /**
     * Previously RSPM-owned deployment target, retained independently of the
     * current auto-deploy setting. A conversion transaction removes this path
     * when deployment is disabled or moves to another Geyser installation.
     */
    default File previousDeployedMappingsFile() {
        return null;
    }

    /** Sidecar that records the exact RSPM-owned deployed mapping target. */
    default File deployedMappingsProvenanceFile() {
        return null;
    }

    /** Invalidates cached publication authority before stable paths mutate. */
    default void beginPublishedArtifactSetMutation(File outputDir) {
    }

    /**
     * Final authority commit for a fully replaced local artifact set. This hook
     * runs while BedrockConversion still owns byte-for-byte rollback snapshots.
     */
    default boolean commitPublishedArtifactSet(File outputDir) throws IOException {
        return !isCancellationRequested();
    }

    /** Fail-closed hook when byte-for-byte rollback itself cannot complete. */
    default void invalidatePublishedArtifactSet(File outputDir) {
    }

    /**
     * Persistently withdraws publication authority before an authoritative
     * disabled/no-target/no-content cleanup touches any artifact path. A false
     * result means the platform failed to persist its fail-closed state, though
     * the caller still proceeds with best-effort physical cleanup.
     */
    default boolean withdrawPublishedArtifactSet(File outputDir) {
        invalidatePublishedArtifactSet(outputDir);
        return true;
    }

    /**
     * Removes the platform-deployed Geyser mapping after an authoritative
     * withdrawal (conversion disabled, no convertible content, or an ordinary
     * conversion failure).  Cancellation deliberately does not call this hook,
     * preserving the last known-good publication.
     */
    default void removeDeployedMappingsIfNeeded() {
    }

    /**
     * True iff the operator has opted in to verbose per-item / per-bone progress
     * logging from the Bedrock conversion pipeline. When {@code false} (the
     * default), {@link BedrockLog#debug(String)} calls are no-ops and the
     * console stays quiet except for genuine errors and the per-cycle summary
     * line. Backend impl reads {@code DefaultConfig.isBedrockConverterDebug()};
     * proxy impl can fall through to the {@code false} default unless it adds
     * its own knob.
     */
    default boolean isBedrockConverterDebug() {
        return false;
    }

    /**
     * Whether the {@code optimizeResourcePack} setting is on. It makes the Bedrock pack smaller
     * without changing what a Bedrock player sees: lossless PNG recompression, item geometry and
     * animations in one file each with identical definitions shared, JSON without whitespace, a
     * leaner zip, and one shared inventory icon for FreeMinecraftModels bones. Off by default, so
     * a platform that does not read the setting keeps the pack it always made.
     */
    default boolean isPackOptimizationEnabled() {
        return false;
    }

    /**
     * True when the operator opted in to carrying custom Java sounds (every
     * {@code sounds.json} outside the {@code minecraft} namespace) into the Bedrock pack.
     * Off by default: a large songs pack makes every Bedrock player download it.
     */
    default boolean isBedrockSoundConversionEnabled() {
        return false;
    }

    /**
     * Receives what the sound conversion added once a conversion cycle that ran it
     * finishes (published, or found nothing to convert), so the platform can show it in
     * its status output. Not called when sound conversion is off.
     */
    default void soundsConverted(com.magmaguy.resourcepackmanager.bedrock.converter.SoundDefinitionConverter.Result result) {
    }

    /**
     * Java base items that installed plugins and the server's data packs assign to item
     * models, keyed by item model id ({@code namespace:path}) with {@code minecraft:<item>}
     * values. The pack alone cannot tell which item an {@code item_model} rides on, but
     * what creates the item can: Oraxen's {@code material:} puts {@code oraxen:tomato} on
     * {@code minecraft:apple}, a data pack recipe puts {@code matcha:tinder} on
     * {@code minecraft:flint_and_steel}. A model with such a base maps only under its
     * declared bases, like one with an {@code rspm_item_bases} file in its own pack
     * ({@code BaseItemResolver.DECLARED_BASES_REPLACE_GUESSES}). Only the backend can read
     * those configs and data packs, so the default declares nothing.
     */
    default Map<String, List<String>> declaredBaseItems() {
        return Map.of();
    }

    /**
     * The components of every custom item installed plugins register (CraftEngine, Nexo,
     * Oraxen, ItemsAdder, MythicMobs), read from a freshly built stack of each. Bedrock fixes
     * an item's properties when the player joins, so the Geyser mapping for an item's model
     * carries what the item changes against its base item: stack size, food, wearing,
     * durability and the rest of {@link com.magmaguy.resourcepackmanager.bedrock.generic.GeyserComponents}.
     * Only the backend can build those stacks, so the default declares nothing and the
     * mappings carry no components.
     */
    default List<com.magmaguy.resourcepackmanager.bedrock.generic.ItemComponentSnapshot> declaredItemComponents() {
        return List.of();
    }

    /**
     * True when the platform is shutting down and conversion should stop before
     * touching any more plugin classes or output files. Long-running conversion
     * phases poll this cooperatively so the platform can wait for a clean exit
     * before unloading the plugin jar.
     */
    default boolean isCancellationRequested() {
        return Thread.currentThread().isInterrupted();
    }

    /**
     * File where the previous run's mappings JSON lives, used for the boot-time
     * pre-deploy step. Returns the file even if it doesn't exist yet — callers
     * check {@code exists()} themselves.
     *
     * <p>Boot-time pre-deploy is needed because Geyser's
     * {@code GeyserDefineCustomItemsEvent} is a once-per-boot lifecycle event,
     * so the custom-item set comes from whatever's in {@code custom_mappings/}
     * at Geyser's startup. RPM's conversion finishes AFTER that point, so the
     * just-generated mappings can only take effect next boot — which we
     * accomplish by writing them to {@code output/} on this boot and copying
     * them to Geyser on the next boot.</p>
     */
    File previousMappingsFile();
}
