package com.magmaguy.resourcepackmanager.mixer.engine;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Keeps the overlays of the merged packs in their packs' order of priority.
 *
 * <p>A client puts an active overlay above the base files of its pack. In separate packs that stops at the
 * pack's border: a lower pack's overlay stays below a higher pack. Merged into one pack it would hide the
 * higher pack's base file of the same name, and a list such as a language or font file in any overlay would
 * hide the entries of every other pack. The first is solved by leaving the hidden file out of the overlay, the
 * second by overlays of our own on top, one for each group of clients, with the lists these clients should see.</p>
 */
final class OverlayLayers {
    private static final String METADATA = ".mcmeta";

    private record Overlay(String directory, MergeOperations.PackFormatRange clients) {
        private boolean reaches(MergeOperations.PackFormat from, MergeOperations.PackFormat to) {
            return clients != null && clients.min().compareTo(from) <= 0 && to.compareTo(clients.max()) <= 0;
        }
    }

    private record Pack(Path root, List<Overlay> overlays) {
        /** The file these clients take from this pack alone: the last overlay that has it, else the base file. */
        private Path shown(String name, MergeOperations.PackFormat from, MergeOperations.PackFormat to) {
            for (int index = overlays.size() - 1; index >= 0; index--) {
                Path file = root.resolve(overlays.get(index).directory()).resolve(name);
                if (overlays.get(index).reaches(from, to) && Files.isRegularFile(file)) return file;
            }
            return Files.isRegularFile(root.resolve(name)) ? root.resolve(name) : null;
        }

        private boolean owns(String directory) {
            return overlays.stream().anyMatch(own -> own.directory().equals(directory));
        }
    }

    private final MergeOperations merge;
    private final MixerLogger logger;
    private final BooleanSupplier cancelled;

    OverlayLayers(MergeOperations merge, MixerLogger logger, BooleanSupplier cancelled) {
        this.merge = merge;
        this.logger = logger;
        this.cancelled = cancelled;
    }

    /**
     * Renames an overlay folder of a staged pack when a higher priority pack uses the same name for other
     * clients. The merged list has room for one entry per folder, so the files of one of them would load on
     * the wrong clients.
     */
    void separateSharedNames(List<File> stagedPacks) throws IOException {
        Map<String, Overlay> taken = new HashMap<>();
        for (File staged : stagedPacks) {
            Path metadata = staged.toPath().resolve("pack.mcmeta");
            JsonObject content = Files.isRegularFile(metadata) ? merge.readJsonFile(metadata.toFile()) : null;
            boolean renamed = false;
            Map<String, Overlay> own = new HashMap<>();
            for (JsonObject entry : entries(content)) {
                Overlay overlay = overlay(entry);
                if (overlay == null) continue;
                // A pack may list one folder twice, for two groups of clients.
                own.merge(overlay.directory(), overlay, OverlayLayers::either);
                Overlay other = taken.get(overlay.directory());
                Path folder = staged.toPath().resolve(overlay.directory());
                if (other == null || other.clients() == null || overlay.clients() == null
                        || other.clients().equals(overlay.clients()) || !Files.isDirectory(folder)) continue;
                int number = 2;
                while (taken.containsKey(overlay.directory() + "_" + number)
                        || own.containsKey(overlay.directory() + "_" + number)
                        || Files.exists(folder.resolveSibling(overlay.directory() + "_" + number))) number++;
                String name = overlay.directory() + "_" + number;
                Files.move(folder, folder.resolveSibling(name));
                own.remove(overlay.directory());
                own.put(name, new Overlay(name, overlay.clients()));
                for (JsonObject same : entries(content))
                    if (overlay.directory().equals(merge.readOverlayDirectory(same))) same.addProperty("directory", name);
                renamed = true;
            }
            own.forEach(taken::putIfAbsent);
            if (renamed) Files.writeString(metadata, new Gson().toJson(content), StandardCharsets.UTF_8);
        }
    }

    /** One folder listed twice. Clients that differ are not worked out: null stands for any. */
    private static Overlay either(Overlay first, Overlay second) {
        return java.util.Objects.equals(first.clients(), second.clients()) ? first : new Overlay(first.directory(), null);
    }

    /** @param stagedPacks the packs merged into {@code mergedDir}, highest priority first */
    void arrange(List<File> stagedPacks, File mergedDir) throws IOException {
        List<Pack> packs = new ArrayList<>();
        Set<String> directories = new LinkedHashSet<>();
        for (File staged : stagedPacks) {
            Path metadata = staged.toPath().resolve("pack.mcmeta");
            Pack pack = new Pack(staged.toPath(), new ArrayList<>());
            if (Files.isRegularFile(metadata)) for (JsonObject entry : entries(merge.readJsonFile(metadata.toFile()))) {
                Overlay overlay = overlay(entry);
                if (overlay == null) continue;
                pack.overlays().add(overlay);
                directories.add(overlay.directory());
            }
            packs.add(pack);
        }
        if (packs.size() < 2 || directories.isEmpty()) return;

        Path merged = mergedDir.toPath();
        Set<String> lists = new TreeSet<>();
        Set<String> described = new HashSet<>();
        Map<String, List<String>> files = new LinkedHashMap<>();
        for (String directory : directories) {
            Path folder = merged.resolve(directory);
            if (!Files.isDirectory(folder.resolve("assets"))) continue;
            try (Stream<Path> walk = Files.walk(folder.resolve("assets"))) {
                files.put(directory, walk.filter(Files::isRegularFile)
                        .map(file -> folder.relativize(file).toString().replace(File.separatorChar, '/')).sorted().toList());
            }
            for (String name : files.get(directory)) {
                if (name.endsWith(METADATA)) described.add(name.substring(0, name.length() - METADATA.length()));
                else if (merge.isMergeableJsonFile(folder.resolve(name).toFile())) lists.add(name);
            }
        }
        for (var overlay : files.entrySet()) for (String name : overlay.getValue()) {
            com.magmaguy.resourcepackmanager.mixer.engine.internal.Cancellation.check(cancelled, "Resource pack mix cancelled");
            if (!lists.contains(name)) keepBelowHigherPacks(packs, overlay.getKey(), merged, name, described);
        }
        layLists(packs, lists, mergedDir);
    }

    /** The first pack that has the file in this overlay, or null when a higher priority pack has it among its base files. */
    private static Pack owner(List<Pack> packs, String directory, String owned, String base) {
        for (Pack pack : packs) {
            if (pack.owns(directory) && Files.isRegularFile(pack.root().resolve(directory).resolve(owned))) return pack;
            if (Files.isRegularFile(pack.root().resolve(base))) return null;
        }
        return null;
    }

    private void keepBelowHigherPacks(List<Pack> packs, String directory, Path merged, String name, Set<String> described)
            throws IOException {
        Path file = merged.resolve(directory).resolve(name);
        boolean metadata = name.endsWith(METADATA);
        String base = metadata ? name.substring(0, name.length() - METADATA.length()) : name;
        Pack owner = owner(packs, directory, name, base);
        if (owner == null) {
            Files.delete(file);
            logger.collision("Left out of the overlay (a higher priority pack has this file): " + file);
            return;
        }
        // A client that finds no metadata here takes that of another layer, which can be another pack's.
        Path own = Path.of(file + METADATA);
        if (metadata || Files.exists(own)
                || !described.contains(name) && !Files.exists(merged.resolve(name + METADATA))) return;
        for (Overlay other : owner.overlays())
            if (Files.exists(owner.root().resolve(other.directory()).resolve(name + METADATA))) return;
        Path inherited = owner.root().resolve(name + METADATA);
        if (Files.isRegularFile(inherited)) Files.copy(inherited, own);
        else Files.writeString(own, "{}");
    }

    /** Adds the overlays with the joined lists, on top of all others. */
    private void layLists(List<Pack> packs, Set<String> lists, File mergedDir) throws IOException {
        TreeSet<MergeOperations.PackFormat> starts = new TreeSet<>();
        for (Pack pack : packs) for (Overlay overlay : pack.overlays()) if (overlay.clients() != null) {
            starts.add(overlay.clients().min());
            starts.add(overlay.clients().max().next());
        }
        File metadataFile = new File(mergedDir, "pack.mcmeta");
        JsonObject metadata = null;
        Map<String, List<Path>> previous = Map.of();
        JsonObject entry = null;
        int number = 0;
        for (MergeOperations.PackFormat from : starts) {
            if (from.equals(starts.last())) break;
            MergeOperations.PackFormat to = starts.higher(from).previous();
            Map<String, List<Path>> joined = new LinkedHashMap<>();
            for (String name : lists) {
                List<Path> parts = new ArrayList<>();
                boolean overlaid = false;
                for (Pack pack : packs) {
                    Path part = pack.shown(name, from, to);
                    if (part == null) continue;
                    parts.add(part);
                    overlaid |= !part.equals(pack.root().resolve(name));
                }
                if (overlaid && parts.size() > 1) joined.put(name, parts);
            }
            if (!joined.isEmpty()) {
                if (metadata == null) metadata = merge.readJsonFile(metadataFile);
                if (joined.equals(previous)) {
                    merge.declareClients(entry, entry.get("min_format"), to);
                } else {
                    String directory;
                    do directory = "rspm_lists_" + ++number; while (new File(mergedDir, directory).exists());
                    for (var list : joined.entrySet()) {
                        Path file = mergedDir.toPath().resolve(directory).resolve(list.getKey());
                        Files.createDirectories(file.getParent());
                        Files.copy(list.getValue().get(0), file);
                        for (Path lower : list.getValue().subList(1, list.getValue().size()))
                            merge.mergeColliding(lower.toFile(), file.toFile());
                    }
                    entry = new JsonObject();
                    entry.addProperty("directory", directory);
                    merge.declareClients(entry, from.toJson(false), to);
                    metadata.getAsJsonObject("overlays").getAsJsonArray("entries").add(entry);
                    logger.collision("Joined the lists of several packs in an overlay of their own: " + directory + " " + joined.keySet());
                }
            }
            previous = joined;
        }
        if (metadata == null) return;
        merge.addLegacyFormatsRequiredByCombinedList(metadata.getAsJsonObject("overlays").getAsJsonArray("entries"));
        Files.writeString(metadataFile.toPath(), new Gson().toJson(metadata), StandardCharsets.UTF_8);
    }

    private static List<JsonObject> entries(JsonObject metadata) {
        List<JsonObject> entries = new ArrayList<>();
        if (metadata != null && metadata.get("overlays") instanceof JsonObject overlays
                && overlays.get("entries") instanceof JsonArray list)
            for (JsonElement entry : list) if (entry.isJsonObject()) entries.add(entry.getAsJsonObject());
        return entries;
    }

    /** Null for an entry without a usable folder name; {@link MergeOperations} refuses those that leave the pack. */
    private Overlay overlay(JsonObject entry) {
        String directory = merge.readOverlayDirectory(entry);
        return directory == null ? null : new Overlay(directory, merge.overlayClients(entry));
    }
}
