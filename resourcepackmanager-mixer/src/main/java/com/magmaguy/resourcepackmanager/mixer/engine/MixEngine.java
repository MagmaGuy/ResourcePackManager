package com.magmaguy.resourcepackmanager.mixer.engine;

import com.magmaguy.resourcepackmanager.mixer.engine.internal.AsyncDirectoryCleaner;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.Cancellation;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.JsonDepth;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.Sha1;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.ZipUtil;
import com.magmaguy.resourcepackmanager.mixer.optimize.SoundCompression;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Platform-neutral resource-pack mixing pipeline. Given an ordered list of
 * input packs (zip files or already-unzipped directories), produces a single
 * merged zip plus its SHA-1, resolving JSON collisions via {@link MergeOperations}.
 *
 * <p>The engine has no dependency on Bukkit, MagmaCore, or the
 * {@code com.magmaguy.resourcepackmanager} module — it is callable from proxy
 * plugins or test harnesses that want the same merge logic without dragging in
 * a server runtime.</p>
 *
 * <p>The engine deliberately leaves the unzipped merged staging folder
 * ({@code <outputDir>/<outputName>/}) on disk after zipping; see
 * {@link MixOutput#mergedDir()}. Cleanup of per-pack unzipped staging dirs is
 * performed before return.</p>
 */
public final class MixEngine {
    /** Begins the folder a pack is unpacked to. A number and the name of the pack follow. */
    static final String STAGE_PREFIX = ".rspm_stage_";
    /** Suffix of the second merged folder the Bedrock converter reads when packs are left out of it. */
    public static final String BEDROCK_INPUT_SUFFIX = "_bedrock_input";
    /** Suffix of the sounds-only folder the Bedrock converter reads when packs' sounds are left out of it. */
    public static final String BEDROCK_SOUND_INPUT_SUFFIX = "_bedrock_sounds";
    private final MixerLogger logger;
    private final BooleanSupplier cancellationRequested;

    public MixEngine(MixerLogger logger, BooleanSupplier cancellationRequested) {
        this.logger = logger;
        this.cancellationRequested = cancellationRequested == null ? () -> false : cancellationRequested;
    }

    public MixOutput run(MixInput input) throws IOException {
        checkCancelled();
        // 1. Setup.
        File outputDir = input.outputDir();
        if (!outputDir.exists()) outputDir.mkdirs();

        // Run-scoped state. We allocate it inside run() rather than as fields so the
        // engine remains safe to reuse across calls and to share between threads — each
        // invocation has its own collision list and its own MergeOperations.
        List<String> collisionLog = new ArrayList<>();

        // Decorate the injected logger so any logger.collision(...) call coming out of
        // MergeOperations (e.g. mergePackMcmeta, mergeBaseAtlasSourcesIntoOverlays)
        // feeds into this run's collisionLog. info/warn still forward to the
        // platform logger. The engine itself routes its own collision entries through the
        // same wrapped.collision(...) channel so everything funnels through one place.
        MixerLogger wrapped = new MixerLogger() {
            @Override public void info(String m) { logger.info(m); }
            @Override public void warn(String m) { logger.warn(m); }
            @Override public void collision(String m) { collisionLog.add(m); }
        };
        MergeOperations merge = new MergeOperations(wrapped);

        // Track every staging directory we materialize so we can clean it up later
        // without scanning outputDir blindly (which would also nuke unrelated artifacts
        // dropped there by platform-side post-processing — e.g. Bedrock outputs).
        List<File> stagingDirs = new ArrayList<>();

        try {
            // 2. Unzip phase: expand each input pack into outputDir under a per-pack folder
            //    (or copy if the input is already a directory). Maintain the ordering so
            //    higher-priority packs win collisions in the assembly phase.
            pruneStaleStageDirectories(outputDir);
            List<File> unzippedPackDirs = new ArrayList<>();
            // Staged packs the Bedrock converter reads: all of them unless the input leaves some out.
            List<File> bedrockPackDirs = new ArrayList<>();
            Set<File> excluded = input.bedrockExcludedPacks();
            Set<File> keptForBedrock = new HashSet<>();
            // Staged packs whose sounds the converter reads, with the pack each was staged from.
            List<File> soundPackDirs = new ArrayList<>();
            Map<File, String> sourceNameByStaged = new HashMap<>();
            Set<File> soundExcluded = input.bedrockSoundExcludedPacks();
            Set<File> keptForBedrockSounds = new HashSet<>();
            List<File> uniqueInputs = removeExactDuplicateFileInputs(input.orderedPacks(), excluded, keptForBedrock,
                    soundExcluded, keptForBedrockSounds);
            for (int inputIndex = 0; inputIndex < uniqueInputs.size(); inputIndex++) {
                File pack = uniqueInputs.get(inputIndex);
                checkCancelled();
                if (pack == null) {
                    throw new IOException("Resource pack input #" + inputIndex
                            + " was null by the time it was meant to be staged");
                }
                try {
                    File staged = stagePack(pack, outputDir, inputIndex);
                    if (staged != null) {
                        stagingDirs.add(staged);
                        checkUsable(staged, pack.getName(), uniqueInputs.size() > 1, merge);
                        unzippedPackDirs.add(staged);
                        if (!excluded.contains(pack) || keptForBedrock.contains(pack)) bedrockPackDirs.add(staged);
                        if ((!excluded.contains(pack) && !soundExcluded.contains(pack))
                                || keptForBedrockSounds.contains(pack)) soundPackDirs.add(staged);
                        sourceNameByStaged.put(staged, pack.getName());
                    }
                } catch (CancellationException cancelled) {
                    throw cancelled;
                } catch (java.util.zip.ZipException e) {
                    // Typed so the caller can quarantine this exact pack. A bad pack fails
                    // identically on every attempt, so an untyped failure leaves the caller
                    // with nothing to act on but the message string.
                    throw new PackStagingException(pack, "Failed to stage enabled resource pack "
                            + pack.getAbsolutePath() + ": " + e.getMessage()
                            + ". Exclude or repair this pack instead of publishing an incomplete merge.", e);
                }
            }

            // 3. Assembly: wipe the merged staging dir, then walk-copy every pack into it
            //    in priority order. Collisions are routed to resolveFileCollision below.
            File mergedDir = new File(outputDir, input.outputName());
            new OverlayLayers(merge, wrapped, cancellationRequested).separateSharedNames(unzippedPackDirs);
            assemble(unzippedPackDirs, mergedDir, merge, wrapped, true);

            // 4. Zip.
            File mergedZip = new File(outputDir, input.outputName() + ".zip");
            byte[] sha1Bytes;
            String sha1Hex;
            if (input.reusableArchiveSha1() != null) {
                // Revalidate after expanded input assembly: a concurrent replacement must not
                // acquire the old Java identity. No recompression is needed for unchanged inputs.
                sha1Hex = Sha1.hex(mergedZip);
                if (!input.reusableArchiveSha1().equalsIgnoreCase(sha1Hex))
                    throw new IOException("Previously verified Java archive changed during Bedrock rebuild");
                sha1Bytes = java.util.HexFormat.of().parseHex(sha1Hex);
            } else {
                SoundCompression sounds = input.optimizeJavaPack() && input.compressSounds()
                        ? new SoundCompression(input.soundCacheDir() == null ? null : input.soundCacheDir().toPath())
                        : null;
                ZipUtil.ZipResult zipResult = ZipUtil.zipJavaResourcePackWithSha1(
                        mergedDir, mergedZip.getAbsolutePath(), cancellationRequested,
                        input.optimizeJavaPack(), sounds);
                // Sounds no pack has shipped for a month no longer need their stored result.
                if (sounds != null && zipResult.success()) sounds.removeUnused(java.time.Duration.ofDays(30));
                checkCancelled();
                if (!zipResult.success())
                    throw new IOException("Failed to zip merged resource pack into " + mergedZip.getAbsolutePath());
                sha1Bytes = zipResult.sha1Bytes();
                sha1Hex = Sha1.bytesToHexString(sha1Bytes);
            }

            // 6. Collision log. Written to collisionLogDir (the plugin data folder on the
            //    Bukkit side) rather than outputDir, matching the legacy on-disk path so
            //    users and scripts referencing dataFolder/collision_log.txt keep working.
            if (input.writeCollisionLog()) {
                writeCollisionLog(input.collisionLogDir(), collisionLog);
            }

            // 6b. Bedrock input. When packs are left out of the conversion, the converter reads a
            //    second merge of the same staged packs without them, so shared files such as
            //    items/paper.json lose only the left-out packs' entries. It repeats the first
            //    merge's collisions and warnings, so it reports nothing itself.
            File bedrockInputDir = new File(outputDir, input.outputName() + BEDROCK_INPUT_SUFFIX);
            if (bedrockPackDirs.size() == unzippedPackDirs.size()) {
                deleteDirectoryOffCriticalPath(bedrockInputDir);
                bedrockInputDir = mergedDir;
            } else {
                MixerLogger silent = MixerLogger.SILENT;
                assemble(bedrockPackDirs, bedrockInputDir, new MergeOperations(silent), silent, false);
            }

            // 6c. Bedrock sounds. The converter reports what each source pack added, so the sound
            //    files are attributed to the pack that wins them (the first, as in the merge). When
            //    packs' sounds are left out, it reads a sounds-only merge of the other packs instead
            //    of a whole second merge: their items still convert from bedrockInputDir.
            File bedrockSoundInputDir = new File(outputDir, input.outputName() + BEDROCK_SOUND_INPUT_SUFFIX);
            Map<String, String> soundSources = Map.of();
            if (!input.bedrockSounds() || soundPackDirs.size() == bedrockPackDirs.size()) {
                deleteDirectoryOffCriticalPath(bedrockSoundInputDir);
                bedrockSoundInputDir = bedrockInputDir;
            } else {
                MixerLogger silent = MixerLogger.SILENT;
                assembleSounds(soundPackDirs, bedrockSoundInputDir, new MergeOperations(silent), silent);
            }
            if (input.bedrockSounds()) soundSources = soundFileSources(soundPackDirs, sourceNameByStaged);

            return new MixOutput(
                    mergedZip,
                    mergedDir,
                    sha1Hex,
                    sha1Bytes,
                    Collections.unmodifiableList(collisionLog),
                    bedrockInputDir,
                    bedrockSoundInputDir,
                    soundSources
            );
        } finally {
            // 7. Cleanup: only the per-pack staging dirs we materialized. The merged
            //    unzipped folder is left in place because downstream wrappers (Bedrock
            //    conversion, reroute-copy, etc.) need filesystem access to it. Done in
            //    finally so a mid-assembly exception doesn't leave staging litter behind.
            // A cancellation is a latency-sensitive shutdown path. Retain any
            // partial run-scoped staging trees and let the next mix's mandatory
            // wipe-before-stage remove them, instead of making disable spend
            // seconds recursively deleting thousands of expanded pack files.
            if (!isCancelled()) {
                for (File staged : stagingDirs) {
                    if (staged.exists()) {
                        deleteDirectoryOffCriticalPath(staged);
                    }
                }
            }
        }
    }

    /**
     * Copies the staged packs into {@code mergedDir} in priority order, resolving collisions, then runs the
     * whole-pack passes that read the merged result. The previous tree at that path is cleared first.
     */
    private void assemble(List<File> packDirs, File mergedDir, MergeOperations merge, MixerLogger wrapped,
                          boolean warnNestedRoots) throws IOException {
        checkCancelled();
        if (mergedDir.exists()) {
            // Renaming the previous cycle's merged tree aside frees the path instantly, so
            // assembly starts now instead of after ~25k unlink calls.
            deleteDirectoryOffCriticalPath(mergedDir);
        }
        checkCancelled();
        if (!mergedDir.mkdirs() && !mergedDir.exists()) {
            throw new IOException("Failed to create merged staging directory: " + mergedDir.getAbsolutePath());
        }

        for (File packDir : packDirs) {
            checkCancelled();
            if (!packDir.isDirectory())
                throw new IOException("Required staged pack directory is unavailable: " + packDir.getAbsolutePath());
            File[] subFiles = sortedChildren(packDir);
            if (warnNestedRoots) warnOnLikelyNestedRoot(packDir, subFiles);
            for (File subFile : subFiles) {
                checkCancelled();
                recursivelyCopyDirectory(subFile, mergedDir, merge, wrapped);
            }
        }

        // Check overlay directory containment before any code resolves those directories on
        // disk. Format metadata is intentionally preserved from the source packs.
        checkCancelled();
        merge.normalizeAndValidateOverlayMetadata(mergedDir);
        checkCancelled();
        new OverlayLayers(merge, wrapped, cancellationRequested).arrange(packDirs, mergedDir);
        if (packDirs.size() > 1) merge.settleOverlayFormats(mergedDir);
        checkCancelled();

        // Atlas-overlay reconciliation must happen AFTER all packs have merged into mergedDir,
        // because it reads pack.mcmeta (which itself was JSON-merged from every input).
        merge.mergeBaseAtlasSourcesIntoOverlays(mergedDir);
        checkCancelled();
        new BlocksAtlasSanitizer(wrapped).sanitize(mergedDir);
        checkCancelled();
        merge.sanitizeMergedModels(mergedDir);
        checkCancelled();
        merge.reportTooLarge();
    }

    /**
     * Copies only {@code assets/<ns>/sounds.json} and {@code assets/<ns>/sounds/**} of the staged packs
     * into {@code soundDir} in priority order, merging sounds.json collisions like the main merge.
     */
    private void assembleSounds(List<File> packDirs, File soundDir, MergeOperations merge, MixerLogger silent)
            throws IOException {
        checkCancelled();
        if (soundDir.exists()) deleteDirectoryOffCriticalPath(soundDir);
        if (!soundDir.mkdirs() && !soundDir.exists()) {
            throw new IOException("Failed to create Bedrock sound staging directory: " + soundDir.getAbsolutePath());
        }
        for (File packDir : packDirs) {
            checkCancelled();
            File assets = new File(packDir, "assets");
            if (!assets.isDirectory()) continue;
            for (File namespace : sortedChildren(assets)) {
                if (!namespace.isDirectory()) continue;
                File soundsJson = new File(namespace, "sounds.json");
                File sounds = new File(namespace, "sounds");
                if (!soundsJson.isFile() && !sounds.isDirectory()) continue;
                File target = new File(new File(soundDir, "assets"), namespace.getName());
                if (!target.mkdirs() && !target.isDirectory()) {
                    throw new IOException("Failed to create Bedrock sound staging directory: " + target.getAbsolutePath());
                }
                if (soundsJson.isFile()) recursivelyCopyDirectory(soundsJson, target, merge, silent);
                if (sounds.isDirectory()) recursivelyCopyDirectory(sounds, target, merge, silent);
            }
        }
    }

    /**
     * The source pack name of every file under {@code assets/<ns>/sounds/} of the staged packs, keyed by
     * its pack path. The first pack holding a path wins it, as in the merge.
     */
    private Map<String, String> soundFileSources(List<File> packDirs, Map<File, String> sourceNameByStaged)
            throws IOException {
        Map<String, String> sources = new HashMap<>();
        for (File packDir : packDirs) {
            checkCancelled();
            File assets = new File(packDir, "assets");
            if (!assets.isDirectory()) continue;
            String sourceName = sourceNameByStaged.getOrDefault(packDir, packDir.getName());
            for (File namespace : sortedChildren(assets)) {
                Path sounds = namespace.toPath().resolve("sounds");
                if (!Files.isDirectory(sounds)) continue;
                String prefix = "assets/" + namespace.getName() + "/sounds/";
                try (java.util.stream.Stream<Path> files = Files.walk(sounds)) {
                    for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                        String relative = sounds.relativize(file).toString().replace(File.separatorChar, '/');
                        sources.putIfAbsent(prefix + relative, sourceName);
                    }
                }
            }
        }
        return sources;
    }

    /**
     * Drop only byte-for-byte duplicate file inputs while preserving the first
     * occurrence (and therefore the configured priority order).
     *
     * <p>Several plugins can legitimately expose the same shaded/shared
     * resource pack under different filenames. Feeding every copy through the
     * merger wastes an unzip, a complete tree copy, and collision processing.
     * It can also multiply entries in mergeable JSON arrays such as font
     * providers. Files are bucketed by length before a cancellable byte comparison so
     * the normal case of differently-sized packs adds metadata checks only;
     * directories and unreadable/non-regular inputs retain the old staging
     * path unchanged.</p>
     *
     * <p>A kept representative that is left out of the Bedrock conversion while a
     * dropped copy is not goes into {@code keptForBedrock}, so the conversion still
     * reads those bytes. Likewise {@code keptForBedrockSounds} for a dropped copy whose
     * sounds the conversion keeps.</p>
     */
    private List<File> removeExactDuplicateFileInputs(List<File> orderedPacks, Set<File> bedrockExcluded,
                                                      Set<File> keptForBedrock, Set<File> soundExcluded,
                                                      Set<File> keptForBedrockSounds) {
        Map<Long, List<File>> representativesByLength = new HashMap<>();
        List<File> unique = new ArrayList<>(orderedPacks.size());

        for (File pack : orderedPacks) {
            checkCancelled();
            if (pack == null || !pack.isFile()) {
                unique.add(pack);
                continue;
            }

            try {
                long length = Files.size(pack.toPath());
                List<File> representatives = representativesByLength
                        .computeIfAbsent(length, ignored -> new ArrayList<>());

                File duplicateOf = null;
                for (File representative : representatives) {
                    checkCancelled();
                    if (filesEqual(representative, pack)) {
                        duplicateOf = representative;
                        break;
                    }
                }

                if (duplicateOf != null) {
                    logger.info("Skipping byte-identical resource pack " + pack.getName()
                            + "; it duplicates " + duplicateOf.getName() + ".");
                    if (!bedrockExcluded.contains(pack)) keptForBedrock.add(duplicateOf);
                    if (!bedrockExcluded.contains(pack) && !soundExcluded.contains(pack))
                        keptForBedrockSounds.add(duplicateOf);
                    continue;
                }

                representatives.add(pack);
            } catch (IOException ignored) {
                // Preserve the old behavior for files that cannot be inspected:
                // the staging phase below will either read them or emit its
                // existing actionable warning.
            }
            unique.add(pack);
        }

        return unique;
    }

    /**
     * Materialize a single input pack inside {@code outputDir}. Zip files are
     * unzipped under {@code <outputDir>/<name-without-.zip>/}; directories are
     * copied under {@code <outputDir>/cluster_<dirname>/} (matching the legacy
     * {@code Mix.copyClusterDirectoriesToOutput} behaviour, which keeps the
     * extra wrapper so the assembly-phase walk treats it uniformly).
     *
     * <p>The destination is wiped before staging so that leftovers from a prior
     * crashed run (or from a pack that shrank between runs) can't leak into the
     * merged output. The legacy pipeline got this for free via the end-of-run
     * outputFolder-wide sweep; this engine only deletes its own tracked staging
     * dirs in cleanup, so the per-stage pre-wipe matters here.</p>
     */
    private File stagePack(File pack, File outputDir, int inputIndex) throws IOException {
        checkCancelled();
        File destination;
        boolean isDirectoryInput = pack.isDirectory();
        String stagePrefix = String.format(java.util.Locale.ROOT, STAGE_PREFIX + "%04d_", inputIndex);
        if (isDirectoryInput) {
            destination = new File(outputDir, stagePrefix + "cluster_" + pack.getName());
        } else {
            // Strip the .zip suffix if present so the staged folder name matches the
            // pack name (callers may pass non-zip files; treat them as raw copies).
            String name = pack.getName();
            String staged = isZipName(name) ? name.substring(0, name.length() - 4) : name;
            destination = new File(outputDir, stagePrefix + staged);
        }

        // Wipe-before-stage: previous-run leftovers (crashed cleanup, removed files
        // in the new pack version) must not bleed into the new assembly.
        if (destination.exists()) {
            deleteDirectoryOffCriticalPath(destination);
        }
        checkCancelled();
        // Pre-create the staging root the unzip/copy will populate.
        destination.mkdirs();

        if (isDirectoryInput) {
            recursivelyCopyDirectoryRaw(pack, destination);
        } else {
            String name = pack.getName();
            if (isZipName(name)) {
                List<String> tooDeep = new ArrayList<>();
                List<String> leftOut = ZipUtil.unzip(pack, destination, cancellationRequested, tooDeep);
                if (!leftOut.isEmpty()) logger.warn("Resource pack " + name + " has " + leftOut.size() + " file(s) whose name"
                        + " cannot be stored on this system, so they are left out: " + MergeOperations.firstOf(leftOut));
                if (!tooDeep.isEmpty()) logger.warn("Resource pack " + name + " has " + tooDeep.size() + " file(s) nested more"
                        + " than " + JsonDepth.LIMIT + " levels deep, which Minecraft cannot read, so they are left out: "
                        + MergeOperations.firstOf(tooDeep));
            } else {
                // Non-zip, non-directory input (rare): copy verbatim into the destination.
                copyFile(pack, new File(destination, name), true);
            }
        }
        checkCancelled();
        return destination;
    }

    /** Whether a file is named like a pack. Windows shows PACK.ZIP and pack.zip as the same kind of file. */
    public static boolean isZipName(String name) {
        return name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip");
    }

    /** Refuses a pack that would stop the merge of all packs later, where nothing says any more which one it was. */
    private static void checkUsable(File staged, String packName, boolean mergedWithOthers, MergeOperations merge) throws java.util.zip.ZipException {
        try {
            merge.normalizeAndValidateOverlayMetadata(staged);
            // On its own a pack only costs its own content, and its author's metadata stays untouched.
            if (mergedWithOthers) merge.leaveOutWhatTheClientRefuses(staged, packName);
        } catch (IOException unsafe) {
            throw new java.util.zip.ZipException(unsafe.getMessage());
        }
        String reserved = "assets/" + BlocksAtlasSanitizer.INTERNAL_NAMESPACE;
        if (new File(staged, reserved).exists())
            throw new java.util.zip.ZipException("it contains " + reserved + ", so it is a pack ResourcePackManager merged itself");
    }

    /**
     * Recursively copy a single tree under {@code target}, with collision-aware
     * merging for JSON files. This is the assembly-phase workhorse; it threads
     * the run-scoped {@code merge} + {@code wrapped} logger so collision entries
     * flow into the same per-run list that {@link MergeOperations} writes to.
     */
    private void recursivelyCopyDirectory(File source, File target, MergeOperations merge, MixerLogger wrapped) {
        checkCancelled();
        if (source.isDirectory()) {
            String sourceName = source.getName();
            File nestedTarget = new File(target.getAbsolutePath() + File.separatorChar + sourceName);
            nestedTarget.mkdir();
            Set<String> copiedNames = new HashSet<>();
            for (File file : sortedChildren(source)) {
                checkCancelled();
                String name = file.getName();
                File copy = new File(nestedTarget, name);
                // A higher pack's texture without metadata is a still picture. The client never
                // animates it with the metadata of a lower pack, so that must not be copied beside it.
                if (name.endsWith(".mcmeta") && !copy.exists()) {
                    String described = name.substring(0, name.length() - ".mcmeta".length());
                    if (!copiedNames.contains(described) && new File(nestedTarget, described).isFile()) {
                        wrapped.collision("Left out (its texture comes from a higher priority pack): " + copy.getPath());
                        continue;
                    }
                }
                if (!copy.exists()) copiedNames.add(name);
                recursivelyCopyDirectory(file, nestedTarget, merge, wrapped);
            }
        } else {
            try {
                Path targetPath = Path.of(target.getPath() + File.separatorChar + source.getName());
                if (targetPath.toFile().exists()) {
                    resolveFileCollision(source, targetPath.toFile(), merge, wrapped);
                    return;
                }
                Path parent = targetPath.getParent();
                if (parent != null) parent.toFile().mkdirs();
                copyFile(source, targetPath.toFile(), false);
            } catch (IOException e) {
                throw new RuntimeException("Failed to copy file " + source.getAbsolutePath(), e);
            }
        }
    }

    /**
     * Plain-copy version used while staging cluster directories: no collision
     * handling, just mirror the tree. The merge stage above is where collisions
     * actually get resolved.
     */
    private void recursivelyCopyDirectoryRaw(File source, File target) throws IOException {
        checkCancelled();
        if (source.isDirectory()) {
            File nestedTarget = new File(target, source.getName());
            if (!nestedTarget.exists()) nestedTarget.mkdirs();
            for (File file : sortedChildren(source)) {
                checkCancelled();
                recursivelyCopyDirectoryRaw(file, nestedTarget);
            }
        } else {
            File parent = target;
            if (!parent.exists()) parent.mkdirs();
            File dest = new File(parent, source.getName());
            copyFile(source, dest, true);
        }
    }

    private boolean filesEqual(File first, File second) throws IOException {
        return Cancellation.contentEquals(first.toPath(), second.toPath(), cancellationRequested,
                "Resource pack mix cancelled");
    }

    private void copyFile(File source, File destination, boolean replaceExisting) throws IOException {
        if (!replaceExisting && destination.exists()) {
            throw new java.nio.file.FileAlreadyExistsException(destination.getPath());
        }
        File parent = destination.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (BufferedInputStream input = new BufferedInputStream(new FileInputStream(source));
             BufferedOutputStream output = new BufferedOutputStream(new FileOutputStream(destination, false))) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                checkCancelled();
                output.write(buffer, 0, read);
            }
        } catch (CancellationException cancelled) {
            try {
                Files.deleteIfExists(destination.toPath());
            } catch (IOException ignored) {
            }
            throw cancelled;
        }
    }

    private boolean isCancelled() {
        return Cancellation.isCancelled(cancellationRequested);
    }

    private void checkCancelled() {
        Cancellation.check(cancellationRequested, "Resource pack mix cancelled");
    }

    /**
     * Reclaims a staging tree without blocking the caller. The tree's path is freed synchronously
     * (via rename) so the next mix can reuse it immediately; the tens of thousands of unlink calls
     * happen on a background thread. Falls back to the synchronous delete when the rename fails.
     */
    private void deleteDirectoryOffCriticalPath(File directory) {
        if (directory == null || !directory.exists()) return;
        AsyncDirectoryCleaner.delete(directory);
    }

    /**
     * A zip whose contents are wrapped in a single top-level folder
     * ("Pack Name/assets/...") merges nothing usable and used to do so silently
     * — pack.mcmeta and assets/ must sit at the archive root.
     */
    private void warnOnLikelyNestedRoot(File packDir, File[] children) {
        if (children.length != 1 || !children[0].isDirectory()) return;
        File wrapper = children[0];
        String wrapperName = wrapper.getName();
        if (wrapperName.equals("assets") || wrapperName.equals("overlays")) return;
        if (new File(wrapper, "pack.mcmeta").exists() || new File(wrapper, "assets").isDirectory()) {
            logger.warn("Resource pack '" + packDir.getName() + "' wraps its contents in a top-level folder ('"
                    + wrapperName + "/'), so it will contribute nothing to the merge. pack.mcmeta and assets/ "
                    + "must be at the root of the zip - re-zip it from inside the '" + wrapperName + "' folder.");
        }
    }

    private static File[] sortedChildren(File directory) {
        File[] children = directory == null ? null : directory.listFiles();
        if (children == null)
            throw new java.io.UncheckedIOException(new IOException("Could not list required pack directory: " + directory));
        if (children.length == 0) return children;
        Arrays.sort(children, Comparator.comparing(File::getName));
        return children;
    }

    private void pruneStaleStageDirectories(File outputDir) {
        // Trash left by a crash or a shutdown mid-delete: already uniquely named, so it can go
        // straight to the background cleaner.
        AsyncDirectoryCleaner.sweepTrash(outputDir);
        for (File child : sortedChildren(outputDir)) {
            if (child.getName().startsWith(STAGE_PREFIX)) {
                deleteDirectoryOffCriticalPath(child);
            }
        }
    }

    /**
     * Decide how a single file collision should be resolved during assembly.
     * The rules mirror legacy Mix.java behaviour exactly:
     * <ul>
     *   <li>{@code pack.mcmeta}: structurally merge (overlay entries, format ranges).</li>
     *   <li>Non-JSON: keep target (target is higher priority).</li>
     *   <li>Non-mergeable JSON (models, blockstates, equipment): keep target.</li>
     *   <li>Mergeable JSON: deep-merge via the format-specific helper in {@link MergeOperations}.</li>
     * </ul>
     */
    private void resolveFileCollision(File sourceFile, File targetFile, MergeOperations merge, MixerLogger wrapped) throws IOException {
        switch (merge.mergeColliding(sourceFile, targetFile)) {
            case KEPT_NON_JSON ->
                    wrapped.collision("Kept (higher priority): " + targetFile.getPath());
            case KEPT_NON_MERGEABLE_JSON ->
                    wrapped.collision("Kept (higher priority, non-mergeable JSON): " + targetFile.getPath());
            case KEPT_NOTHING_TO_ADD ->
                    wrapped.collision("Kept (higher priority, the other pack has no custom items to combine): "
                            + targetFile.getPath());
            case KEPT_TOO_LARGE ->
                    wrapped.collision("Kept (higher priority, too large together): " + targetFile.getPath());
            case BOTH_UNREADABLE ->
                    wrapped.warn("Both JSON files unreadable during merge, skipping: " + targetFile.getPath());
            case REPLACED_UNREADABLE_TARGET ->
                    wrapped.collision("Replaced (unreadable target JSON): " + targetFile.getPath());
            case MERGED ->
                    wrapped.collision("Merged: " + targetFile.getPath());
            case MERGED_PACK_MCMETA, KEPT_SOURCE_UNREADABLE -> {
                // mergePackMcmeta already emits its own logger.collision(...) entry, which the
                // wrapped logger routes into the run-scoped list; an unreadable source keeps the
                // target silently. No additional logging here.
            }
        }
    }

    private void writeCollisionLog(File collisionLogDir, List<String> collisionLog) {
        if (collisionLog == null || collisionLog.isEmpty()) return;
        if (collisionLogDir == null) {
            logger.warn("Collision log requested but no collisionLogDir was supplied — skipping.");
            return;
        }
        if (!collisionLogDir.exists()) collisionLogDir.mkdirs();
        File logFile = new File(collisionLogDir, "collision_log.txt");
        try (Writer writer = new BufferedWriter(new FileWriter(logFile, false), 1 << 16)) {
            writer.write("Resource Pack Collision Log\n");
            writer.write("Generated: " + java.time.LocalDateTime.now() + "\n");
            writer.write("================================================\n\n");
            for (String entry : collisionLog) {
                writer.write(entry + "\n");
            }
        } catch (IOException e) {
            logger.warn("Failed to write collision log file.");
        }
    }
}
