package com.magmaguy.resourcepackmanager.bedrock;

import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.ResourcePackManager;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.magmaguy.resourcepackmanager.network.NetworkMode;
import com.magmaguy.resourcepackmanager.utils.RSPLogger;
import org.bukkit.Bukkit;
import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.bedrock.SessionLoadResourcePacksEvent;
import org.geysermc.geyser.api.pack.PackCodec;
import org.geysermc.geyser.api.pack.ResourcePack;

import java.io.File;

/**
 * Serves the latest mixed Bedrock resource pack per-session via Geyser's
 * {@link SessionLoadResourcePacksEvent}. This replaces the previous approach of
 * copying the pack zip into {@code <Geyser>/packs/} at startup — that copy was
 * always one server-boot behind because Geyser only scans {@code packs/} at its
 * own startup, so the pack served to Bedrock clients was the pack from the
 * PREVIOUS run, not the current mix. Worse, that stale pack stayed in Geyser's
 * memory for the rest of the session even after RSPM regenerated the pack on
 * disk, so the only way to recover was to delete the output folder and restart.
 * <p>
 * Every Bedrock joiner gets the version that is published at that moment, from a
 * copy of its own that never changes ({@link GeyserPackCopies}). A new version
 * counts for the NEXT player to join, with no server restart, and a download that
 * is under way ends with the version it began with. The pack of the last run is
 * offered from {@code onEnable} on: Geyser opens its port as soon as the server
 * is up, which is long before a new mix is ready.
 * <p>
 * Currently-connected Bedrock players keep the pack they received at their own
 * join time — that's a Bedrock protocol constraint (pack handshake happens at
 * connection time), not something this code controls.
 * <p>
 * Custom-item mappings ({@code rspm_geyser_mappings.json}) are NOT served by
 * this class — they're boot-frozen by Geyser, so {@link GeyserDeployer} still
 * copies them to disk for next boot.
 */
public final class GeyserPackProvider {

    /** One version of the pack, and the Geyser pack every player who joins shares, so it is read and hashed once. */
    private record Offer(String sha1, File copy, ResourcePack pack) {
    }

    private static volatile boolean registered = false;
    /** What players who join now get, or null. A new version replaces it, and only a withdrawal takes it away. */
    private static volatile Offer offer;
    /** Whether the published pack was looked at since {@link #register()}. */
    private static volatile boolean prepared;
    /** Held while a version is prepared, never by {@link #packWithdrawn()}. */
    private static final Object PREPARING = new Object();
    /** Held for a moment only, so that a pack withdrawn while it is prepared is not offered after all. */
    private static final Object OFFER_LOCK = new Object();
    private static long withdrawals;

    private GeyserPackProvider() {
    }

    /**
     * Registers a {@link SessionLoadResourcePacksEvent} subscriber so every
     * Bedrock joiner gets the published pack. Called in {@code onEnable}, before
     * Geyser lets anyone in. Safe to call even when Geyser isn't installed —
     * checks the plugin presence first.
     */
    public static void register() {
        if (registered) return;
        if (Bukkit.getPluginManager().getPlugin("Geyser-Spigot") != null) {
            // Geyser has already scanned packs/ by the time this soft-depend loads.
            // Deleting an already-scanned legacy copy here leaves Geyser holding a
            // codec for a path that no longer exists; registering the live provider
            // as well can also duplicate the same pack UUID. Fail closed for this
            // boot and require a full stop/delete/start migration.
            if (legacyPackBlocksRegistration()) return;
        }
        if (!DefaultConfig.isBedrockConversionEnabled()) return;
        if (NetworkMode.isActive()) {
            // Backend is behind a proxy that owns Geyser. We don't register a
            // SessionLoadResourcePacks subscriber here because Geyser isn't on
            // this JVM. The proxy plugin handles Bedrock pack registration from
            // its side; backend RSPM only needs to ensure the pack zip is
            // produced so the proxy can fetch it. Silent on the routine
            // "we're a backend in network mode" case — /rspm status surfaces
            // the same info on demand and the network-mode boot banner only
            // added noise to every backend's startup.
            return;
        }
        if (Bukkit.getPluginManager().getPlugin("Geyser-Spigot") == null) {
            // Standalone server with no Geyser at all. Nothing to do.
            return;
        }
        try {
            GeyserApi api = GeyserApi.api();
            api.eventBus().subscribe(
                    EventRegistrar.of(ResourcePackManager.plugin),
                    SessionLoadResourcePacksEvent.class,
                    GeyserPackProvider::onSessionLoadResourcePacks);
            prepared = false;
            registered = true;
            // Ready before the first player, without holding up the start. Whoever is faster waits for it.
            Bukkit.getScheduler().runTaskAsynchronously(ResourcePackManager.plugin, GeyserPackProvider::prepareOnce);
        } catch (Throwable t) {
            // Defensive: any incompatibility with the running Geyser version (the API
            // surface we compile against is 2.9.6, runtime may differ) shouldn't kill
            // the rest of RSPM's startup. Fall back silently — admins still get a
            // working Java pack, Bedrock clients just won't get RSPM's pack.
            Logger.warn("Failed to register Geyser pack provider; Bedrock clients will not receive the RSPM pack until you restart with a compatible Geyser. Reason: " + t.getMessage());
        }
    }

    private static boolean legacyPackBlocksRegistration() {
        try {
            java.nio.file.Path geyserPacksDir = GeyserApi.api().packDirectory();
            if (geyserPacksDir == null) return false;
            java.nio.file.Path legacy = geyserPacksDir.resolve("ResourcePackManager_Bedrock.zip");
            if (!java.nio.file.Files.isRegularFile(legacy)) return false;
            Logger.warn("Legacy RSPM Bedrock pack detected at " + legacy.toAbsolutePath() + ".");
            Logger.warn("Geyser already scanned that file, so RSPM will not register its live pack provider this boot.");
            Logger.warn("Fully stop the server, delete only that legacy file, then start the server again.");
            return true;
        } catch (Throwable t) {
            Logger.warn("Could not inspect Geyser's legacy pack folder; live RSPM pack registration was skipped safely: "
                    + t.getMessage());
            return true;
        }
    }

    /**
     * Unregisters all our Geyser event subscriptions. Called from plugin shutdown
     * so a {@code /reload} doesn't leak duplicate subscribers across reloads.
     */
    public static void unregister() {
        if (!registered) return;
        try {
            GeyserApi.api().eventBus().unregisterAll(EventRegistrar.of(ResourcePackManager.plugin));
        } catch (Throwable ignored) {
            // Best-effort; if Geyser is already torn down there's nothing to clean.
        }
        registered = false;
    }

    private static void onSessionLoadResourcePacks(SessionLoadResourcePacksEvent event) {
        prepareOnce();
        Offer current = offer;
        if (current != null && !isStillThatVersion(current)) {
            // Someone emptied the output folder, or the published file itself was offered and has changed.
            prepare();
            current = offer;
        }
        // Nothing was ever converted, conversion is off, or a new version is being written at this moment.
        if (current == null || !isStillThatVersion(current)) return;
        try {
            event.unregister(current.pack().uuid());
            if (!event.register(current.pack())) {
                Logger.warn("Geyser refused the current RSPM Bedrock pack after same-UUID replacement (UUID "
                        + current.pack().uuid() + ").");
            }
        } catch (Throwable t) {
            Logger.warn("Failed to register Bedrock pack for session: " + t.getMessage());
        }
    }

    /** A copy never changes. The published file, offered where no copy can be made, is replaced under its name. */
    private static boolean isStillThatVersion(Offer offered) {
        if (!offered.copy().isFile()) return false;
        if (GeyserPackCopies.isCopy(offered.copy())) return true;
        BedrockOutputPublication.Snapshot published = BedrockOutputPublication.servable(outputDir());
        return published != null && published.packSha1().equals(offered.sha1());
    }

    private static File outputDir() {
        return new File(ResourcePackManager.plugin.getDataFolder(), "output");
    }

    /** A new version was published. Called after its marker is written, so it is complete and checked. */
    static void packPublished() {
        if (registered) prepare();
    }

    /** The published pack may not be handed out any more. */
    static void packWithdrawn() {
        Offer withdrawn;
        synchronized (OFFER_LOCK) {
            withdrawals++;
            withdrawn = offer;
            offer = null;
        }
        if (withdrawn != null) GeyserPackCopies.replaced(withdrawn.copy());
    }

    private static void prepareOnce() {
        if (prepared) return;
        synchronized (PREPARING) {
            if (!prepared) prepare();
        }
    }

    /**
     * Makes the published version the one that is offered. While it is being replaced there is none for a
     * moment; the version offered so far then stays until the new one is complete.
     */
    private static void prepare() {
        File outputDir = outputDir();
        synchronized (PREPARING) {
            try {
                for (int attempt = 1; ; attempt++) {
                    long seen;
                    synchronized (OFFER_LOCK) {
                        seen = withdrawals;
                    }
                    BedrockOutputPublication.Snapshot published = BedrockOutputPublication.servable(outputDir);
                    if (published == null) return;
                    Offer before = offer;
                    if (before != null && before.sha1().equals(published.packSha1()) && before.copy().isFile()) return;
                    File copy;
                    try {
                        copy = GeyserPackCopies.keep(published.pack(), published.packSha1());
                    } catch (java.io.IOException failure) {
                        if (attempt < 3) continue;
                        throw failure;
                    }
                    Offer next = new Offer(published.packSha1(), copy, ResourcePack.create(PackCodec.path(copy.toPath())));
                    boolean stillPublished;
                    synchronized (OFFER_LOCK) {
                        stillPublished = seen == withdrawals;
                        if (stillPublished) offer = next;
                    }
                    if (!stillPublished) GeyserPackCopies.replaced(copy);
                    else if (before != null) GeyserPackCopies.replaced(before.copy());
                    if (stillPublished) RSPLogger.detail("Bedrock players who join from now on get the pack with SHA-1 "
                            + next.sha1().substring(0, 8) + ".");
                    return;
                }
            } catch (Throwable failure) {
                Logger.warn("Could not prepare the Bedrock pack for Geyser, so Bedrock players who join now get "
                        + (offer == null ? "none" : "the previous one") + ": " + failure.getMessage());
            } finally {
                prepared = true;
            }
        }
    }
}
