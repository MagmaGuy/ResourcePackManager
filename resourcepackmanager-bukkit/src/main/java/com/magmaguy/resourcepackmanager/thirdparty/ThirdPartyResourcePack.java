package com.magmaguy.resourcepackmanager.thirdparty;

import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.utils.RSPLogger;
import com.magmaguy.magmacore.util.ZipFile;
import com.magmaguy.resourcepackmanager.ResourcePackManager;
import com.magmaguy.resourcepackmanager.mixer.Mix;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.magmaguy.resourcepackmanager.config.compatibleplugins.CompatiblePluginConfigFields;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.Sha1;
import lombok.Getter;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.util.Timeout;
import org.bukkit.Bukkit;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

public class ThirdPartyResourcePack {
    public static Set<ThirdPartyResourcePack> thirdPartyResourcePacks = ConcurrentHashMap.newKeySet();
    private static final Set<String> configurationExcludedPluginNames = ConcurrentHashMap.newKeySet();
    private static final Set<String> configurationExcludedMixerEntries = ConcurrentHashMap.newKeySet();
    private static final PendingPackSources pendingSources = new PendingPackSources();

    @Getter
    private final String pluginName;
    @Getter
    private final String mixerFilename;
    private final String localPath;
    private final String url;
    private File file = null;
    private boolean zips;
    private boolean cluster;
    @Getter
    private boolean isEnabled;
    private String SHA1;
    @Getter
    private File mixerResourcePack = null;
    @Getter
    private int priority = -1;
    @Getter
    private boolean done = false;

    /** Failed attempts in a row before the merge goes on without waiting for a source. */
    private static final int STAGING_ATTEMPTS = 3;
    private static final long RETRY_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(5);
    /** Merges in a row that failed although every source was ready, such as on a full disk. */
    private static volatile int failedMerges = 0;
    private static volatile long lastFailedMergeNanos;
    private volatile int stagingFailures = 0;
    private volatile long lastAttemptNanos;
    private final Object stagingLock = new Object();

    private static volatile boolean mixInProgress = false;
    private static final Object MIX_COMPLETION_MONITOR = new Object();
    private static volatile MixCancellation activeMixCancellation = null;
    private static volatile long watchdogGeneration = 0;
    private int ticksWithoutChange = 0;
    private boolean consideredStable = false;
    private boolean stableResourcePackSent = false;
    private String observedMetadata;
    private String observedFingerprint;
    private long lastObservationNanos;
    private long lastContentCheckNanos;
    private String stagedSourceFingerprint;
    private String stagedArchiveFingerprint;
    private volatile String lastPublishedSourceFingerprint;
    private record SourceRevision(String metadata, String fingerprint) { }
    private record PendingSourcePublication(String before, java.util.function.Consumer<Boolean> completion) { }
    private final java.util.concurrent.atomic.AtomicReference<PendingSourcePublication> pendingSourcePublication =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** Hooks command completion into the existing source watcher; does not start another poller. */
    public static Runnable awaitNextSourcePublication(String pluginName, java.util.function.Consumer<Boolean> completion) throws IOException {
        for (ThirdPartyResourcePack pack : thirdPartyResourcePacks) {
            if (!pack.isEnabled || !pack.pluginName.equalsIgnoreCase(pluginName) || pack.file == null) continue;
            PendingSourcePublication request = new PendingSourcePublication(fileMetadata(pack.file), completion);
            if (!pack.pendingSourcePublication.compareAndSet(null, request))
                throw new IOException("An export is already pending for " + pluginName);
            return () -> pack.pendingSourcePublication.compareAndSet(request, null);
        }
        throw new IOException("No enabled resource pack source is monitored for " + pluginName);
    }

    private static String fileMetadata(File file) throws IOException {
        var attributes = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes.class);
        return attributes.size() + "|" + attributes.lastModifiedTime() + "|" + attributes.fileKey();
    }

    private void finishPendingSourcePublication(SourceRevision revision, boolean success) {
        PendingSourcePublication request = pendingSourcePublication.get();
        // No fingerprint: the file is being replaced, so the publication is still to come.
        if (request == null || revision == null || revision.fingerprint() == null || Objects.equals(request.before(), revision.metadata())
                || !Objects.equals(SHA1, revision.fingerprint())) return;
        if (!pendingSourcePublication.compareAndSet(request, null)) return;
        var plugin = ResourcePackManager.plugin;
        long generation = watchdogGeneration;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (generation == watchdogGeneration && plugin == ResourcePackManager.plugin && plugin.isEnabled())
                request.completion().accept(success);
        });
    }

    public ThirdPartyResourcePack(String pluginName, String localPath, String url, boolean zips, boolean cluster, String reloadCommand) {
        this(pluginName, localPath, url, zips, cluster, reloadCommand, "");
    }

    public ThirdPartyResourcePack(String pluginName, String localPath, String url, boolean zips, boolean cluster, String reloadCommand, String mixerFilenameSuffix) {
        this(pluginName, localPath, url, zips, cluster, mixerFilenameSuffix, false);
    }

    /** @param awaited whether a local pack that is missing now is monitored anyway and merged once it appears */
    private ThirdPartyResourcePack(String pluginName, String localPath, String url, boolean zips, boolean cluster, String mixerFilenameSuffix, boolean awaited) {
        this.pluginName = pluginName;
        this.mixerFilename = mixerFilename(pluginName, mixerFilenameSuffix);
        this.url = url;
        this.localPath = localPath;
        this.zips = zips;
        this.cluster = cluster;

        if (isConfigurationExcludedPlugin(pluginName)) {
            isEnabled = false;
            done = true;
            return;
        }

        isEnabled = Bukkit.getPluginManager().isPluginEnabled(pluginName);
        if (!isEnabled) {
            done = true;
            return;
        }

        if (localPath != null && !processLocal(localPath, awaited)) {
            done = true;
            return;
        } else if (localPath == null && url == null) {
            Logger.warn("Plugin " + pluginName + " has no resource pack path specified! ResourcePackManager will not be able to merge the resource pack from this plugin.");
            isEnabled = false;
            done = true;
            return;
        }

        if (localPath != null) SHA1 = getSourceFingerprint();

        // Check if source file matches existing mixer file - if so, no changes occurred and it's stable
        if (!cluster && zips && localPath != null) {
            File existingMixerFile = getTarget().toFile();
            if (existingMixerFile.exists()) {
                String existingMixerSHA1 = getSHA1(existingMixerFile);
                if (Objects.equals(SHA1, existingMixerSHA1)) {
                    consideredStable = true;
                }
            }
        }
        if (localPath == null && url != null) {
            consideredStable = true;
        }

        if (DefaultConfig.getPriorityOrder().contains(pluginName))
            priority = DefaultConfig.getPriorityOrder().indexOf(pluginName);

        // Two sources for one mixer file would keep overwriting each other: the latest registration counts.
        thirdPartyResourcePacks.removeIf(pack -> pack.mixerFilename.equals(mixerFilename));
        thirdPartyResourcePacks.add(this);
        failedMerges = 0;
        done = true;
    }

    /**
     * Registers again what plugins registered through the API. {@link #shutdown()} forgets every source, and
     * after a reload those plugins do not call the API a second time, not even when a pack that is missing now
     * is back.
     */
    public static void restoreApiRegistrations(java.util.Map<String, ThirdPartyResourcePack> registrations) {
        registrations.replaceAll((name, pack) -> thirdPartyResourcePacks.contains(pack) ? pack
                : new ThirdPartyResourcePack(pack.pluginName, pack.localPath, pack.url, pack.zips, pack.cluster, "", true));
    }

    private static BukkitTask resourcePackChangeWatcher = null;

    /**
     * Checks whether a monitored plugin has finished its Magmacore initialization.
     * Uses System properties published by each plugin's shaded Magmacore instance.
     */
    private static boolean isPluginInitialized(String pluginName) {
        String state = System.getProperty("magmacore.init." + pluginName);
        // If no state is published, the plugin doesn't use Magmacore — treat as ready.
        // Across shaded MagmaCore copies, the useful blocking state is INITIALIZING;
        // FAILED/UNINITIALIZED should not deadlock RSPM forever.
        if (state == null) return true;
        return !"INITIALIZING".equals(state);
    }

    public static void startResourcePackChangeWatchdog() {
        if (resourcePackChangeWatcher != null) {
            resourcePackChangeWatcher.cancel();
        }
        long generation;
        synchronized (MIX_COMPLETION_MONITOR) {
            generation = ++watchdogGeneration;
        }
        resourcePackChangeWatcher = new BukkitRunnable() {
            private boolean allPluginsReady = false;

            @Override
            public void run() {
                if (generation != watchdogGeneration) return;
                // A pack written after startup joins the monitored set here; being new and
                // unsent, it starts the usual stability wait and then a remix.
                if (!mixInProgress) registerArrivedSources();
                // Phase 1: Wait for all monitored plugins to finish initializing
                if (!allPluginsReady) {
                    for (ThirdPartyResourcePack thirdPartyResourcePack : thirdPartyResourcePacks) {
                        if (!thirdPartyResourcePack.isEnabled) continue;
                        if (!isPluginInitialized(thirdPartyResourcePack.pluginName)) {
                            return; // Still waiting — check again next tick
                        }
                    }
                    allPluginsReady = true;
                    RSPLogger.detail("All monitored plugins are initialized. Starting resource pack stability checks.");
                }

                // Check if any monitored plugin has gone back to initializing (reload detected)
                for (ThirdPartyResourcePack thirdPartyResourcePack : thirdPartyResourcePacks) {
                    if (!thirdPartyResourcePack.isEnabled) continue;
                    if (!isPluginInitialized(thirdPartyResourcePack.pluginName)) {
                        RSPLogger.detail("Plugin " + thirdPartyResourcePack.pluginName + " is reloading. Pausing resource pack processing.");
                        allPluginsReady = false;
                        // Reset stability for all packs since a reload may change them
                        for (ThirdPartyResourcePack pack : thirdPartyResourcePacks) {
                            pack.consideredStable = false;
                            pack.stableResourcePackSent = false;
                            pack.ticksWithoutChange = 0;
                            pack.observedMetadata = null;
                            pack.observedFingerprint = null;
                        }
                        return;
                    }
                }

                // Phase 2: SHA1 stability checks (same logic, but no arbitrary extra delay)
                boolean readyToSend = true;
                boolean stableAlreadySent = true;
                for (ThirdPartyResourcePack thirdPartyResourcePack : thirdPartyResourcePacks) {
                    if (!thirdPartyResourcePack.isEnabled) continue;
                    thirdPartyResourcePack.retryFailedSource(generation);
                    // Null while the source is missing or unreadable. That settles like any other state, and
                    // staging then decides whether the merge goes on without it.
                    String sourceFingerprint = thirdPartyResourcePack.getSourceFingerprint();
                    if (!Objects.equals(sourceFingerprint, thirdPartyResourcePack.SHA1)) {
                        thirdPartyResourcePack.ticksWithoutChange = 0;
                        failedMerges = 0;
                        thirdPartyResourcePack.SHA1 = sourceFingerprint;
                        if (thirdPartyResourcePack.consideredStable) {
                            thirdPartyResourcePack.consideredStable = false;
                            thirdPartyResourcePack.stableResourcePackSent = false;
                            RSPLogger.detail("Resource pack for " + thirdPartyResourcePack.pluginName + " has changed, considering it unstable.");
                        }
                    }
                    if (Objects.equals(sourceFingerprint, thirdPartyResourcePack.lastPublishedSourceFingerprint))
                        thirdPartyResourcePack.finishPendingSourcePublication(new SourceRevision(
                                thirdPartyResourcePack.observedMetadata, sourceFingerprint), true);
                    if (!thirdPartyResourcePack.stableResourcePackSent) stableAlreadySent = false;
                    if (!thirdPartyResourcePack.consideredStable) readyToSend = false;
                    if (thirdPartyResourcePack.consideredStable) continue;
                    thirdPartyResourcePack.ticksWithoutChange++;
                    if (thirdPartyResourcePack.ticksWithoutChange == 3) {
                        thirdPartyResourcePack.consideredStable = true;
                        RSPLogger.detail("Resource pack for " + thirdPartyResourcePack.pluginName + " has not changed for 3 seconds, considering it stable.");
                    }
                }

                if (!stableAlreadySent && readyToSend && !mixInProgress && !waitsAfterFailedMerges()) {
                    MixCancellation cancellation = new MixCancellation();
                    synchronized (MIX_COMPLETION_MONITOR) {
                        if (generation != watchdogGeneration || mixInProgress) return;
                        mixInProgress = true;
                        activeMixCancellation = cancellation;
                    }
                    java.util.Map<ThirdPartyResourcePack, SourceRevision> sourceRevisions = new java.util.HashMap<>();
                    for (ThirdPartyResourcePack pack : thirdPartyResourcePacks)
                        sourceRevisions.put(pack, new SourceRevision(pack.observedMetadata, pack.SHA1));
                    notifyResourcePackSending();
                    tagAsResourcePackSent();
                    RSPLogger.detail("Sending resource pack now.");
                    try {
                        Bukkit.getScheduler().runTaskAsynchronously(ResourcePackManager.plugin, () -> {
                            boolean mixSucceeded = false;
                            try {
                                mixSucceeded = Mix.mixResourcePacks(cancellation);
                            } catch (RuntimeException | Error mixFailure) {
                                Logger.warn("Resource pack mixing failed unexpectedly: " + mixFailure);
                                countFailedMerge();
                            } finally {
                                synchronized (MIX_COMPLETION_MONITOR) {
                                    if (activeMixCancellation == cancellation) {
                                        if (!mixSucceeded
                                                && !isMixRunCancelled(cancellation, generation)) {
                                            rearmResourcePackSending();
                                        }
                                        if (mixSucceeded) failedMerges = 0;
                                        if (!isMixRunCancelled(cancellation, generation)) {
                                            for (var entry : sourceRevisions.entrySet()) {
                                                boolean published = mixSucceeded && entry.getKey().stagingFailures == 0;
                                                if (published) entry.getKey().lastPublishedSourceFingerprint = entry.getValue().fingerprint();
                                                entry.getKey().finishPendingSourcePublication(entry.getValue(), published);
                                            }
                                        }
                                        activeMixCancellation = null;
                                        mixInProgress = false;
                                    }
                                    MIX_COMPLETION_MONITOR.notifyAll();
                                }
                            }
                        });
                    } catch (RuntimeException schedulingFailure) {
                        synchronized (MIX_COMPLETION_MONITOR) {
                            if (activeMixCancellation == cancellation) {
                                if (!isMixRunCancelled(cancellation, generation)) {
                                    rearmResourcePackSending();
                                    Logger.warn("Could not schedule resource pack mixing; it will retry: "
                                            + schedulingFailure.getMessage());
                                }
                                activeMixCancellation = null;
                                mixInProgress = false;
                            }
                            MIX_COMPLETION_MONITOR.notifyAll();
                        }
                    }
                }
            }
        }.runTaskTimerAsynchronously(ResourcePackManager.plugin, 20, 20);
    }

    public static void tagAsResourcePackSent(){
        for (ThirdPartyResourcePack thirdPartyResourcePack : thirdPartyResourcePacks) {
            thirdPartyResourcePack.stableResourcePackSent = true;
        }
    }

    public static void rearmResourcePackSending() {
        for (ThirdPartyResourcePack thirdPartyResourcePack : thirdPartyResourcePacks) {
            thirdPartyResourcePack.stableResourcePackSent = false;
        }
    }

    /**
     * Counts a merge that failed although every source was ready. The same packs fail the same way again, so
     * after {@link #STAGING_ATTEMPTS} in a row the next attempt waits instead of repeating the work every second.
     */
    public static void countFailedMerge() {
        lastFailedMergeNanos = System.nanoTime();
        if (failedMerges < STAGING_ATTEMPTS && ++failedMerges == STAGING_ATTEMPTS)
            Logger.warn("The resource packs could not be merged " + STAGING_ATTEMPTS + " times in a row. "
                    + "ResourcePackManager tries again every 5 minutes, and at once when a plugin's pack changes or you run /rspm reload.");
    }

    private static boolean waitsAfterFailedMerges() {
        return failedMerges >= STAGING_ATTEMPTS && System.nanoTime() - lastFailedMergeNanos < RETRY_NANOS;
    }

    public static void markResourcePackStagingFailed() {
        for (ThirdPartyResourcePack thirdPartyResourcePack : thirdPartyResourcePacks) {
            thirdPartyResourcePack.stableResourcePackSent = false;
            thirdPartyResourcePack.consideredStable = false;
            thirdPartyResourcePack.ticksWithoutChange = 0;
        }
    }

    public static boolean prepareResourcePacksForMix(BooleanSupplier cancellationRequested) {
        boolean allPrepared = true;
        for (ThirdPartyResourcePack thirdPartyResourcePack : thirdPartyResourcePacks) {
            if (cancellationRequested != null && cancellationRequested.getAsBoolean()) return false;
            if (!thirdPartyResourcePack.isEnabled) continue;
            if (thirdPartyResourcePack.stageLatestSource()) {
                thirdPartyResourcePack.stagingFailures = 0;
                continue;
            }
            if (cancellationRequested != null && cancellationRequested.getAsBoolean()) return false;
            if (!thirdPartyResourcePack.goesOnWithoutSource()) allPrepared = false;
        }
        return allPrepared;
    }

    /**
     * Counts a failed attempt. A source that keeps failing must not hold back every other pack, so after
     * {@link #STAGING_ATTEMPTS} in a row the merge uses the copy of its last success, or leaves it out.
     */
    private boolean goesOnWithoutSource() {
        if (stagingFailures < STAGING_ATTEMPTS && ++stagingFailures == STAGING_ATTEMPTS) {
            Logger.warn("The resource pack of " + pluginName + " could not be read " + STAGING_ATTEMPTS
                    + " times in a row, so the other packs are merged without waiting for it. "
                    + (mixerCloneExists()
                    ? "Its last good copy stays in the merged pack; delete mixer/" + mixerFilename + " to leave it out. "
                    : "It is missing from the merged pack. ")
                    + "Check " + (localPath == null ? url : file.getPath()) + ". The pack is merged again once "
                    + (localPath == null ? "the download works." : "it can be read."));
        }
        return stagingFailures >= STAGING_ATTEMPTS;
    }

    /**
     * Tries a failed source again now and then: neither a URL nor a file that was only locked shows that it works
     * again. A missing file has no fingerprint and needs no attempt, because its return is a change.
     */
    private void retryFailedSource(long generation) {
        if (stagingFailures < STAGING_ATTEMPTS || SHA1 == null || mixInProgress
                || System.nanoTime() - lastAttemptNanos < RETRY_NANOS) return;
        lastAttemptNanos = System.nanoTime();
        Bukkit.getScheduler().runTaskAsynchronously(ResourcePackManager.plugin, () -> {
            if (generation != watchdogGeneration || !stageLatestSource()) return;
            Logger.info("The resource pack of " + pluginName + " can be read again. Merging it now.");
            stagingFailures = 0;
            stableResourcePackSent = false;
        });
    }

    /** A staging problem: a warning while attempts count, silent narration once the merge goes on without the source. */
    private void warnStaging(String message) {
        if (stagingFailures < STAGING_ATTEMPTS) Logger.warn(message);
        else RSPLogger.detail(message);
    }

    private static void notifyResourcePackSending() {
        String message = "&eAll resource packs are stable. Mixing and sending now.";
        RSPLogger.detail("All resource packs are stable. Mixing and sending now.");
        Runnable notifyOperators = () -> {
            for (org.bukkit.entity.Player player : Bukkit.getOnlinePlayers()) {
                if (player.isOp()) {
                    player.sendMessage(com.magmaguy.magmacore.util.ChatColorConverter.convert(message));
                }
            }
        };
        if (Bukkit.isPrimaryThread()) {
            notifyOperators.run();
        } else {
            Bukkit.getScheduler().runTask(ResourcePackManager.plugin, notifyOperators);
        }
    }

    public static void shutdown() {
        if (resourcePackChangeWatcher != null) {
            resourcePackChangeWatcher.cancel();
            resourcePackChangeWatcher = null;
        }
        synchronized (MIX_COMPLETION_MONITOR) {
            watchdogGeneration++;
            MixCancellation cancellation = activeMixCancellation;
            if (cancellation != null) cancellation.cancel();
        }
        waitForActiveMix();
        for (ThirdPartyResourcePack pack : thirdPartyResourcePacks) pack.pendingSourcePublication.set(null);
        thirdPartyResourcePacks.clear();
        failedMerges = 0;
        pendingSources.clear();
        configurationExcludedPluginNames.clear();
        configurationExcludedMixerEntries.clear();
        // A reload is an explicit "try again" from the operator, so quarantines start
        // over rather than persisting across the cycle that was meant to clear them.
        com.magmaguy.resourcepackmanager.mixer.PackQuarantine.reset();
    }

    private static void waitForActiveMix() {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        synchronized (MIX_COMPLETION_MONITOR) {
            while (mixInProgress) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    Logger.warn("Timed out waiting for resource pack mixing to stop during shutdown.");
                    return;
                }
                try {
                    java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(
                            MIX_COMPLETION_MONITOR,
                            remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private static boolean isMixRunCancelled(MixCancellation cancellation, long generation) {
        return cancellation.getAsBoolean()
                || generation != watchdogGeneration
                || com.magmaguy.magmacore.MagmaCore.isShutdownRequested(ResourcePackManager.plugin);
    }

    /**
     * Cancellation belongs to one concrete mix run. It must never be represented
     * solely by MagmaCore's plugin-wide shutdown flag because /rspm reload clears
     * that flag for the new enable cycle; an old conversion that outlives disable
     * would then resume and race the new one.
     */
    static final class MixCancellation implements BooleanSupplier {
        private final AtomicBoolean cancellationRequested = new AtomicBoolean();

        void cancel() {
            cancellationRequested.set(true);
        }

        @Override
        public boolean getAsBoolean() {
            return cancellationRequested.get() || Thread.currentThread().isInterrupted();
        }
    }

    public static void initializeThirdPartyResourcePack(CompatiblePluginConfigFields compatiblePluginConfigFields) {
        if (!compatiblePluginConfigFields.isEnabled()) {
            excludeCompatiblePlugin(compatiblePluginConfigFields);
            return;
        }

        boolean registered = false;
        String local = blankToNull(compatiblePluginConfigFields.getLocalPath());
        if (local != null && localSourceExists(local)) {
            new ThirdPartyResourcePack(
                    compatiblePluginConfigFields.getPluginName(),
                    local,
                    compatiblePluginConfigFields.getUrl(),
                    compatiblePluginConfigFields.isZips(),
                    compatiblePluginConfigFields.isCluster(),
                    compatiblePluginConfigFields.getReloadCommand());
            registered = true;
        }

        String additional = blankToNull(compatiblePluginConfigFields.getAdditionalLocalPath());
        if (additional != null && localSourceExists(additional)) {
            new ThirdPartyResourcePack(
                    compatiblePluginConfigFields.getPluginName(),
                    additional,
                    null,
                    false,
                    true,
                    compatiblePluginConfigFields.getReloadCommand(),
                    "_shared");
            registered = true;
        }

        if (registered) return;

        String url = blankToNull(compatiblePluginConfigFields.getUrl());
        if (url != null) {
            new ThirdPartyResourcePack(
                    compatiblePluginConfigFields.getPluginName(),
                    null,
                    url,
                    compatiblePluginConfigFields.isZips(),
                    compatiblePluginConfigFields.isCluster(),
                    compatiblePluginConfigFields.getReloadCommand());
            return;
        }

        if (!Bukkit.getPluginManager().isPluginEnabled(compatiblePluginConfigFields.getPluginName())) return;
        if (local == null && additional == null) {
            Logger.warn("Plugin " + compatiblePluginConfigFields.getPluginName() + " has no resource pack path specified! ResourcePackManager will not be able to merge the resource pack from this plugin.");
            return;
        }
        // Plugins such as CraftEngine write their pack after startup. Wait for it instead of
        // giving up; the watchdog registers it when it appears and the rest mixes meanwhile.
        pendingSources.add(compatiblePluginConfigFields);
        String reloadCommand = blankToNull(compatiblePluginConfigFields.getReloadCommand());
        Logger.info("Found " + compatiblePluginConfigFields.getPluginName() + ", but its resource pack is not at "
                + describeConfiguredPaths(local, additional) + " yet. ResourcePackManager will merge it as soon as it appears"
                + (reloadCommand == null ? "." : "; /" + reloadCommand + " usually generates it."));
    }

    /**
     * Installed integrations still waiting for their pack file, as
     * {@code PluginName (expected path)}, for {@code /rspm status}.
     */
    public static List<String> pendingSourceDescriptions() {
        return pendingSources.snapshot().stream()
                .map(fields -> fields.getPluginName() + " (" + describeConfiguredPaths(
                        blankToNull(fields.getLocalPath()), blankToNull(fields.getAdditionalLocalPath())) + ")")
                .toList();
    }

    public static boolean isPendingSource(String pluginName) {
        return pendingSources.snapshot().stream().anyMatch(fields -> fields.getPluginName().equalsIgnoreCase(pluginName));
    }

    /** Registers waiting integrations whose pack file now exists. Runs on the watchdog. */
    private static void registerArrivedSources() {
        if (pendingSources.isEmpty()) return;
        for (CompatiblePluginConfigFields fields : pendingSources.takeArrived(ThirdPartyResourcePack::localSourceExists)) {
            Logger.info(fields.getPluginName() + " wrote its resource pack. ResourcePackManager is merging it now.");
            initializeThirdPartyResourcePack(fields);
        }
    }

    /**
     * Returns whether a mixer entry is owned by an integration whose
     * {@code compatible_plugins/*.yml} file has {@code isEnabled: false}.
     *
     * <p>The mixer also accepts arbitrary user-provided ZIPs. Without this
     * explicit ownership check, a generated integration ZIP left behind by an
     * older enabled run is indistinguishable from a manual ZIP and is merged
     * again even though the integration is disabled.</p>
     */
    public static boolean isConfigurationExcludedMixerEntry(String fileName) {
        return fileName != null
                && configurationExcludedMixerEntries.contains(fileName.toLowerCase(Locale.ROOT));
    }

    public static boolean isConfigurationExcludedPlugin(String pluginName) {
        return pluginName != null
                && configurationExcludedPluginNames.contains(pluginName.trim().toLowerCase(Locale.ROOT));
    }

    private static void excludeCompatiblePlugin(CompatiblePluginConfigFields fields) {
        String pluginName = blankToNull(fields.getPluginName());
        if (pluginName == null) {
            Logger.warn("Ignoring disabled compatible-plugin entry " + fields.getFilename()
                    + " because pluginName is blank.");
            return;
        }

        configurationExcludedPluginNames.add(pluginName.toLowerCase(Locale.ROOT));
        thirdPartyResourcePacks.stream()
                .filter(pack -> pluginName.equalsIgnoreCase(pack.pluginName))
                .forEach(pack -> pack.isEnabled = false);
        thirdPartyResourcePacks.removeIf(pack -> pluginName.equalsIgnoreCase(pack.pluginName));

        for (String entryName : ownedMixerEntryNames(pluginName)) {
            configurationExcludedMixerEntries.add(entryName.toLowerCase(Locale.ROOT));
            deleteOwnedMixerEntry(entryName, pluginName);
        }

        RSPLogger.detail("Resource pack integration " + pluginName
                + " is disabled in " + fields.getFilename() + "; excluding it from the merge.");
    }

    private static List<String> ownedMixerEntryNames(String pluginName) {
        String primaryZip = mixerFilename(pluginName, "");
        String sharedZip = mixerFilename(pluginName, "_shared");
        return List.of(
                primaryZip,
                sharedZip,
                primaryZip.replace("_resource_pack.zip", "_cluster_temp"),
                sharedZip.replace("_resource_pack.zip", "_cluster_temp"));
    }

    private static String mixerFilename(String pluginName, String suffix) {
        return pluginName + (suffix == null ? "" : suffix) + "_resource_pack.zip";
    }

    private static void deleteOwnedMixerEntry(String entryName, String pluginName) {
        if (ResourcePackManager.plugin == null) return;
        Path mixerRoot = ResourcePackManager.plugin.getDataFolder().toPath()
                .resolve("mixer").toAbsolutePath().normalize();
        Path entry = mixerRoot.resolve(entryName).normalize();
        if (!mixerRoot.equals(entry.getParent())) {
            Logger.warn("Refusing to clean an invalid mixer entry for disabled integration " + pluginName + ".");
            return;
        }
        if (!Files.exists(entry)) return;

        try {
            if (Files.isDirectory(entry)) {
                Mix.recursivelyDeleteDirectory(entry.toFile());
            } else {
                Files.delete(entry);
            }
            if (Files.exists(entry)) {
                Logger.warn("Could not remove stale mixer entry for disabled integration "
                        + pluginName + ": " + entry);
            } else {
                RSPLogger.detail("Removed stale mixer entry for disabled integration "
                        + pluginName + ": " + entry.getFileName());
            }
        } catch (Exception exception) {
            Logger.warn("Could not remove stale mixer entry for disabled integration "
                    + pluginName + ": " + entry);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static boolean localSourceExists(String localPath) {
        return getPluginRelativeFile(localPath).exists();
    }

    private static File getPluginRelativeFile(String localPath) {
        // Integration paths are plugins-relative on every host, including configs copied from Windows.
        return new File(ResourcePackManager.plugin.getDataFolder().getParentFile(), localPath.replace('\\', '/'));
    }

    private static String describeConfiguredPaths(String local, String additional) {
        if (local != null && additional != null) return getPluginRelativeFile(local).getPath() + ", " + getPluginRelativeFile(additional).getPath();
        if (local != null) return getPluginRelativeFile(local).getPath();
        if (additional != null) return getPluginRelativeFile(additional).getPath();
        return "none";
    }

    private boolean zipThirdPartyPack() {
        if (zipStagedSource(file)) {
            mixerResourcePack = getTarget().toFile();
            return true;
        }
        warnStaging("Failed to zip resource pack for " + pluginName + " from " + file.getPath());
        mixerResourcePack = null;
        return false;
    }

    // Named after mixerFilename so multiple registrations under the same pluginName don't collide.
    private File clusterTemp() {
        return getTarget().resolveSibling(mixerFilename.replace("_resource_pack.zip", "_cluster_temp")).toFile();
    }

    private boolean processCluster() {
        if (!file.isDirectory()) {
            warnStaging("Cluster path for " + pluginName + " is not a directory: " + file.getPath());
            mixerResourcePack = null;
            return false;
        }

        File[] clusterContents = file.listFiles();
        if (clusterContents == null) throw new java.io.UncheckedIOException(
                new IOException("Could not enumerate resource pack cluster: " + file));
        if (clusterContents.length == 0) {
            warnStaging("Cluster directory for " + pluginName + " is empty: " + file.getPath());
            mixerResourcePack = null;
            return false;
        }
        // The first pack wins a clash. Linux lists a folder in no particular order.
        java.util.Arrays.sort(clusterContents);

        File mixerDir = new File(ResourcePackManager.plugin.getDataFolder().toString() + File.separatorChar + "mixer");
        if (!mixerDir.exists()) mixerDir.mkdir();

        // Merge all cluster sub-packs into a temporary directory
        File clusterTemp = clusterTemp();
        com.magmaguy.resourcepackmanager.mixer.engine.internal.AsyncDirectoryCleaner.delete(clusterTemp);
        if (!clusterTemp.mkdirs()) throw new IllegalStateException("Could not create cluster staging: " + clusterTemp);

        RSPLogger.detail("Processing cluster for " + pluginName + " with " + clusterContents.length + " resource packs");

        for (File resourcePackFolder : clusterContents) {
            if (!resourcePackFolder.isDirectory()) {
                RSPLogger.detail("Skipping non-directory in cluster: " + resourcePackFolder.getName());
                continue;
            }

            File[] resourcePackContents = resourcePackFolder.listFiles();
            if (resourcePackContents == null) throw new java.io.UncheckedIOException(
                    new IOException("Could not enumerate resource pack directory: " + resourcePackFolder));

            for (File contentFolder : resourcePackContents) {
                if (!contentFolder.isDirectory()) continue;

                Mix.recursivelyCopyDirectory(contentFolder, clusterTemp);
            }
        }

        // Zip the merged cluster content so it participates in priority ordering like any other pack
        File targetZip = getTarget().toFile();
        if (zipStagedSource(clusterTemp)) {
            mixerResourcePack = targetZip;
            RSPLogger.detail("Created merged cluster pack: " + targetZip.getAbsolutePath());
        } else {
            warnStaging("Failed to zip merged cluster for " + pluginName);
            mixerResourcePack = null;
        }

        // Clean up temp directory
        Mix.recursivelyDeleteDirectory(clusterTemp);
        RSPLogger.detail("Finished processing cluster for " + pluginName);
        return mixerResourcePack != null;
    }

    private boolean processLocal(String localPath, boolean awaited) {
        this.file = getPluginRelativeFile(localPath);

        if (!file.exists() && !awaited) {
            Logger.warn("Found " + pluginName + " but could not find resource pack at location " + file.getPath() + " ! ResourcePackManager will not be able to merge the resource pack from this plugin.");
            isEnabled = false;
            return false;
        }

        return true;
    }

    public boolean process() {
        if (!isEnabled) return false;

        //Check if a copy already exists in the mixer folder and if it is up-to-date
        if (localPath != null && zips && mixerCloneExists()) {
            // getSHA1 returns null when hashing fails — treat that as "not
            // up-to-date" (re-clone) instead of NPEing on the compare.
            String existingCloneSHA1 = getSHA1(getTarget().toFile());
            if (existingCloneSHA1 != null && existingCloneSHA1.equals(SHA1)) {
                mixerResourcePack = getTarget().toFile();
                return true;
            }
        }

        return cloneResourcePackFile();
    }

    private String getSHA1(File file) {
        try {
            return Sha1.hex(file);
        } catch (Exception e) {
            Logger.warn("Failed to generate SHA1 for " + file.getAbsolutePath());
            return null;
        }
    }

    private boolean cloneResourcePackFile() {
        if (localPath != null) return cloneLocalRSP();
        return cloneRemoteRSP();
    }

    private boolean cloneLocalRSP() {
        if (!zips) return zipThirdPartyPack();
        File mixerFolder = new File(ResourcePackManager.plugin.getDataFolder().toString(), "mixer");
        if (!mixerFolder.exists()) mixerFolder.mkdirs();
        return attemptClone();
    }

    private boolean attemptClone() {
        try {
            RSPLogger.detail("Cloning resource pack from " + file.toPath());
            publishToMixer(candidate -> Files.copy(file.toPath(), candidate, StandardCopyOption.REPLACE_EXISTING));
            return true;
        } catch (java.util.zip.ZipException e) {
            warnStaging("The resource pack of " + pluginName + " at " + file.getPath() + " is not a readable zip: " + e.getMessage());
        } catch (java.nio.file.FileSystemException e) {
            warnStaging("Resource pack file is locked for " + pluginName + "; staging will retry after the source settles.");
        } catch (Exception e) {
            warnStaging("Failed to clone resource pack from " + file.getPath() + " to the mixer folder! " + e);
        }
        mixerResourcePack = null;
        return false;
    }

    private interface CandidateWriter {
        void write(Path candidate) throws IOException;
    }

    /**
     * Replaces the pack's copy in the mixer folder in one step, and only with a complete, readable zip. Until
     * then the copy of the last success stays, so a source that fails keeps its content in the merged pack.
     */
    private void publishToMixer(CandidateWriter writer) throws IOException {
        Files.createDirectories(getTarget().getParent());
        // Not named .zip: the merge takes every zip in this folder.
        Path candidate = Files.createTempFile(getTarget().getParent(), ".rspm-source-", ".tmp");
        try {
            writer.write(candidate);
            // Every entry, as the merge will: a pack that opens but cannot be unpacked is no replacement either.
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(candidate.toFile())) {
                for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                    try (InputStream content = zip.getInputStream(entries.nextElement())) {
                        content.transferTo(java.io.OutputStream.nullOutputStream());
                    }
                }
            }
            com.magmaguy.resourcepackmanager.mixer.engine.internal.ZipUtil.publishAtomically(candidate, getTarget());
            mixerResourcePack = getTarget().toFile();
        } finally {
            Files.deleteIfExists(candidate);
        }
    }

    /** More than any pack a client accepts, as for the packs a proxy fetches. */
    private static long maxDownloadBytes = 1L << 30;
    /** A server that keeps sending without an end, however slowly, must not hold up the other packs for good. */
    private static final long MAX_DOWNLOAD_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(5);

    private static void download(InputStream from, Path to, long generation) throws IOException {
        long deadline = System.nanoTime() + MAX_DOWNLOAD_NANOS;
        long total = 0L;
        byte[] buffer = new byte[64 * 1024];
        try (var out = Files.newOutputStream(to)) {
            for (int read; (read = from.read(buffer)) >= 0; out.write(buffer, 0, read)) {
                if ((total += read) > maxDownloadBytes) throw new IOException("the answer is too large, more than " + (maxDownloadBytes >> 20) + " MB");
                if (System.nanoTime() > deadline) throw new IOException("the download took longer than 5 minutes");
                if (generation != watchdogGeneration) throw new IOException("the plugin is reloading");
            }
        }
    }

    // A server that accepts nothing or sends nothing must not hold up the merge for minutes.
    private static CloseableHttpClient downloadClient() {
        return HttpClients.custom()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                        .setDefaultConnectionConfig(ConnectionConfig.custom()
                                .setConnectTimeout(Timeout.ofSeconds(10))
                                .setSocketTimeout(Timeout.ofSeconds(30))
                                .build())
                        .build())
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setResponseTimeout(Timeout.ofSeconds(30))
                        .build())
                .build();
    }

    private boolean cloneRemoteRSP() {
        RSPLogger.detail("Getting resource pack from remote URL! This is not ideal but not optional for some plugins. URL: " + url);
        // Ask the server whether the copy downloaded last time is still current. The validators
        // are only sent while that copy is intact, so a 304 always reuses the exact bytes the
        // server last sent; a changed pack still comes back as a full 200 download.
        RemoteValidators validators = readRemoteValidators();
        long generation = watchdogGeneration;
        try (CloseableHttpClient httpClient = downloadClient()) {
            HttpGet httpGet = new HttpGet(url);
            if (validators != null) {
                if (validators.etag() != null) httpGet.addHeader("If-None-Match", validators.etag());
                if (validators.lastModified() != null) httpGet.addHeader("If-Modified-Since", validators.lastModified());
            }
            try (CloseableHttpResponse response = httpClient.execute(httpGet)) {
                int statusCode = response.getCode();
                RSPLogger.detail("Response status code: " + statusCode);

                if (statusCode == 304 && validators != null) {
                    RSPLogger.detail("The remote resource pack is unchanged since the last download; reusing "
                            + getTarget().toFile().getAbsolutePath());
                    mixerResourcePack = getTarget().toFile();
                    return true;
                }
                if (statusCode == 200) {
                    HttpEntity responseEntity = response.getEntity();
                    if (responseEntity != null) {
                        try (InputStream inStream = responseEntity.getContent()) {
                            // The sidecar names the SHA-1 of the copy it describes, so an old one is ignored.
                            publishToMixer(candidate -> {
                                try {
                                    download(inStream, candidate, generation);
                                } catch (IOException given) {
                                    // Closing an answer reads the rest of it first, which may have no end.
                                    httpGet.abort();
                                    throw given;
                                }
                            });
                            RSPLogger.detail("Successfully downloaded the resource pack to " + getTarget());
                            writeRemoteValidators(getTarget().toFile(),
                                    response.getFirstHeader("ETag") == null ? null : response.getFirstHeader("ETag").getValue(),
                                    response.getFirstHeader("Last-Modified") == null ? null : response.getFirstHeader("Last-Modified").getValue());
                            return true;
                        } catch (java.util.zip.ZipException e) {
                            warnStaging(url + " did not answer with a readable zip for the resource pack of " + pluginName + ": " + e.getMessage());
                        } catch (Exception e) {
                            warnStaging("Failed to write resource pack from remote! " + e);
                        }
                    } else {
                        warnStaging("Response entity is null");
                    }
                } else {
                    warnStaging("Unexpected response status " + statusCode + " from " + url + " for the resource pack of " + pluginName);
                }
            } catch (Exception e) {
                warnStaging("Failed to communicate with remote server when downloading resource pack for plugin " + pluginName + "!");
            }
        } catch (Exception e) {
            warnStaging("Failed to connect to url " + url + " to download resource pack for plugin " + pluginName);
        }
        mixerResourcePack = null;
        return false;
    }

    /** HTTP validators of the last full download of a remote pack, with the SHA-1 of the copy it wrote. */
    private record RemoteValidators(String etag, String lastModified) {
    }

    private Path remoteValidatorsPath() {
        return getTarget().resolveSibling(getTarget().getFileName() + ".remote-validators");
    }

    /**
     * The validators to send, or null when there is no intact earlier download of this same URL to
     * fall back on: no sidecar, another URL, no validator, or a local copy whose bytes changed.
     */
    private RemoteValidators readRemoteValidators() {
        try {
            File zipFile = getTarget().toFile();
            if (!zipFile.isFile() || !Files.isRegularFile(remoteValidatorsPath())) return null;
            java.util.Properties properties = new java.util.Properties();
            try (InputStream input = Files.newInputStream(remoteValidatorsPath())) {
                properties.load(input);
            }
            if (!Objects.equals(url, properties.getProperty("url"))) return null;
            String etag = blankToNull(properties.getProperty("etag"));
            String lastModified = blankToNull(properties.getProperty("lastModified"));
            if (etag == null && lastModified == null) return null;
            String sha1 = properties.getProperty("sha1");
            if (sha1 == null || !sha1.equals(Sha1.hex(zipFile))) return null;
            return new RemoteValidators(etag, lastModified);
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private void writeRemoteValidators(File zipFile, String etag, String lastModified) {
        if (blankToNull(etag) == null && blankToNull(lastModified) == null) return;
        Path pending = null;
        try {
            java.util.Properties properties = new java.util.Properties();
            properties.setProperty("url", url);
            if (blankToNull(etag) != null) properties.setProperty("etag", etag);
            if (blankToNull(lastModified) != null) properties.setProperty("lastModified", lastModified);
            properties.setProperty("sha1", Sha1.hex(zipFile));
            pending = Files.createTempFile(getTarget().getParent(), ".rspm-remote-validators-", ".tmp");
            try (java.io.OutputStream output = Files.newOutputStream(pending)) {
                properties.store(output, null);
            }
            com.magmaguy.resourcepackmanager.mixer.engine.internal.ZipUtil.publishAtomically(pending, remoteValidatorsPath());
        } catch (IOException | RuntimeException unavailable) {
            // Disposable cache metadata: without it the next mix downloads the pack in full.
            deleteRemoteValidators();
        } finally {
            if (pending != null) try { Files.deleteIfExists(pending); } catch (IOException ignored) { }
        }
    }

    private void deleteRemoteValidators() {
        try {
            Files.deleteIfExists(remoteValidatorsPath());
        } catch (IOException ignored) {
            // A stale sidecar is ignored anyway once the copy's SHA-1 no longer matches.
        }
    }

    private boolean mixerCloneExists() {
        return Files.exists(getTarget());
    }

    private Path getTarget() {
        return Path.of(ResourcePackManager.plugin.getDataFolder().toString(), "mixer", mixerFilename);
    }

    private boolean stageLatestSource() {
        // A retry and a merge must not write the same staging folder at once.
        synchronized (stagingLock) {
            lastAttemptNanos = System.nanoTime();
            return stageSource();
        }
    }

    /** What a staged copy was made from and how. The number goes up when several packs are joined differently. */
    private String stagingIdentity() throws IOException {
        return (cluster ? "stage-v3" : "stage-v2") + "|cluster=" + cluster + "|" + directoryContentFingerprint();
    }

    private boolean stageSource() {
        if (!isEnabled) return true;
        if (localPath != null && !file.exists()) {
            warnStaging("Resource pack source for " + pluginName + " is missing: " + file.getPath());
            return false;
        }
        if (file != null && file.isDirectory()) {
            try {
                String sourceFingerprint = stagingIdentity();
                if (stagedSourceFingerprint == null) readStagedSourceIdentity();
                if (sourceFingerprint.equals(stagedSourceFingerprint) && stagedArchiveFingerprint != null
                        && stagedArchiveFingerprint.equals(getSHA1(getTarget().toFile()))) {
                    mixerResourcePack = getTarget().toFile();
                    return true;
                }
                boolean staged = cluster ? processCluster() : process();
                if (!staged) return false;
                if (!sourceFingerprint.equals(stagingIdentity())) {
                    throw new IOException("Resource pack source changed while staging " + file);
                }
                stagedSourceFingerprint = sourceFingerprint;
                stagedArchiveFingerprint = getSHA1(getTarget().toFile());
                if (stagedArchiveFingerprint != null) writeStagedSourceIdentity();
                return stagedArchiveFingerprint != null;
            } catch (IOException | RuntimeException failure) {
                // A half-merged cluster folder would be taken for a pack of its own.
                com.magmaguy.resourcepackmanager.mixer.engine.internal.AsyncDirectoryCleaner.delete(clusterTemp());
                warnStaging("Could not stage resource pack " + pluginName + ": " + failure.getMessage());
                return false;
            }
        }
        SHA1 = getSourceFingerprint();
        return process();
    }

    private Path stagedSourceIdentityPath() {
        return getTarget().resolveSibling(getTarget().getFileName() + ".source-identity");
    }

    private void readStagedSourceIdentity() {
        try {
            List<String> lines = Files.readAllLines(stagedSourceIdentityPath(), StandardCharsets.UTF_8);
            if (lines.size() != 2 || !lines.get(1).matches("[0-9a-fA-F]{40}")) return;
            stagedSourceFingerprint = lines.get(0);
            stagedArchiveFingerprint = lines.get(1);
        } catch (IOException unavailableCache) {
            // This is disposable cache metadata, never authority for admitting source content.
        }
    }

    private void writeStagedSourceIdentity() {
        Path pending = null;
        try {
            pending = Files.createTempFile(getTarget().getParent(), ".rspm-source-identity-", ".tmp");
            Files.write(pending, List.of(stagedSourceFingerprint, stagedArchiveFingerprint), StandardCharsets.UTF_8);
            com.magmaguy.resourcepackmanager.mixer.engine.internal.ZipUtil.publishAtomically(pending, stagedSourceIdentityPath());
        } catch (IOException unavailableCache) {
            RSPLogger.detail("Could not retain source staging identity for " + pluginName + ": " + unavailableCache.getMessage());
        } finally {
            if (pending != null) try { Files.deleteIfExists(pending); } catch (IOException ignored) { }
        }
    }

    private synchronized String getSourceFingerprint() {
        if (localPath == null && url != null) {
            return "REMOTE:" + url;
        }
        if (file == null || !file.exists()) {
            observedMetadata = null;
            observedFingerprint = null;
            return null;
        }
        try {
            long now = System.nanoTime();
            boolean directory = file.isDirectory();
            if (directory && stableResourcePackSent && observedFingerprint != null
                    && now - lastObservationNanos < java.util.concurrent.TimeUnit.SECONDS.toNanos(5)) {
                return observedFingerprint;
            }
            String metadata;
            if (!directory) {
                metadata = fileMetadata(file);
            } else {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            Path root = file.toPath();
            try (Stream<Path> stream = Files.walk(root)) {
                stream.filter(Files::isRegularFile)
                        .sorted()
                        .forEach(path -> updateDirectoryFingerprint(digest, root, path));
            }
                metadata = Sha1.bytesToHexString(digest.digest());
            }
            // Periodically reconcile bytes as well: identical size/restored timestamps are not permanent authority.
            if (observedFingerprint == null || !metadata.equals(observedMetadata)
                    || now - lastContentCheckNanos >= java.util.concurrent.TimeUnit.MINUTES.toNanos(1)) {
                String content = directory ? directoryContentFingerprint() : Sha1.hex(file);
                observedFingerprint = directory ? metadata + "|" + content : content;
                observedMetadata = metadata;
                lastContentCheckNanos = now;
            }
            lastObservationNanos = now;
            return observedFingerprint;
        } catch (Exception e) {
            warnStaging("Failed to fingerprint resource pack directory for " + pluginName + ": " + file.getPath());
            return null;
        }
    }

    private static void updateDirectoryFingerprint(MessageDigest digest, Path root, Path path) {
        try {
            String relativePath = root.relativize(path).toString().replace(File.separatorChar, '/');
            digest.update(relativePath.getBytes(StandardCharsets.UTF_8));
            digest.update(Long.toString(Files.size(path)).getBytes(StandardCharsets.UTF_8));
            digest.update(Long.toString(Files.getLastModifiedTime(path).toMillis()).getBytes(StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    private String directoryContentFingerprint() throws IOException {
        var files = com.magmaguy.resourcepackmanager.mixer.engine.internal.PackFileIndex.sortedRegularFiles(file.toPath());
        return com.magmaguy.resourcepackmanager.mixer.engine.internal.PackFileIndex.sha256Hex(files,
                () -> Thread.currentThread().isInterrupted());
    }

    private boolean zipStagedSource(File source) {
        Path candidate = null;
        try {
            Files.createDirectories(getTarget().getParent());
            // An emptied folder must not replace the copy that still has content.
            if (mixerCloneExists() && com.magmaguy.resourcepackmanager.mixer.engine.internal.PackFileIndex
                    .sortedRegularFiles(source.toPath()).isEmpty()) throw new IOException("it has no files");
            candidate = Files.createTempFile(getTarget().getParent(), ".rspm-source-", ".zip");
            if (!ZipFile.zip(source, candidate.toString())) return false;
            com.magmaguy.resourcepackmanager.mixer.engine.internal.ZipUtil.publishAtomically(candidate, getTarget());
            return true;
        } catch (IOException failure) {
            warnStaging("Failed to publish staged resource pack " + pluginName + ": " + failure.getMessage());
            return false;
        } finally {
            if (candidate != null) {
                try { Files.deleteIfExists(candidate); } catch (IOException ignored) { }
            }
        }
    }

    /** Deletes what a server that was killed while staging a pack left in the mixer folder. Call before any staging. */
    public static void removeUnfinishedCopies(File mixerFolder) {
        File[] leftovers = mixerFolder.listFiles((folder, name) -> isUnfinishedCopy(name));
        if (leftovers != null) for (File leftover : leftovers) {
            if (leftover.isFile() && !leftover.delete()) RSPLogger.detail("Could not delete " + leftover.getPath());
        }
    }

    /** Whether a file of the mixer folder is a copy still being written, not a pack. */
    public static boolean isUnfinishedCopy(String fileName) {
        return fileName.startsWith(".rspm-");
    }
}
