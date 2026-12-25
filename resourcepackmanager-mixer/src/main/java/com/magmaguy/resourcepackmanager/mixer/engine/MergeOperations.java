package com.magmaguy.resourcepackmanager.mixer.engine;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;

import java.io.File;
import java.io.FileReader;
import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class MergeOperations {
    private static final int LAST_PRE_MINOR_CLIENT_PACK_FORMAT = 64;

    private final MixerLogger logger;

    public MergeOperations(MixerLogger logger) {
        this.logger = logger;
    }

    /**
     * How {@link #mergeColliding(File, File)} resolved a single file collision. Callers that log
     * collisions map each outcome to their own message; callers that do not can ignore the result.
     */
    public enum CollisionOutcome {
        MERGED_PACK_MCMETA,
        KEPT_NON_JSON,
        KEPT_NON_MERGEABLE_JSON,
        BOTH_UNREADABLE,
        KEPT_SOURCE_UNREADABLE,
        REPLACED_UNREADABLE_TARGET,
        MERGED
    }

    /**
     * Resolves a collision between {@code sourceFile} (lower priority) and {@code targetFile}
     * (higher priority) in place, mutating {@code targetFile} when a merge or replacement applies.
     *
     * @return the outcome describing how the collision was resolved
     */
    public CollisionOutcome mergeColliding(File sourceFile, File targetFile) throws IOException {
        if (targetFile.getName().equals("pack.mcmeta")) {
            this.mergePackMcmeta(sourceFile, targetFile);
            return CollisionOutcome.MERGED_PACK_MCMETA;
        }

        if (!targetFile.getName().endsWith(".json")) {
            return CollisionOutcome.KEPT_NON_JSON;
        }

        if (!this.isMergeableJsonFile(targetFile)) {
            return CollisionOutcome.KEPT_NON_MERGEABLE_JSON;
        }

        JsonObject json1 = this.readJsonFile(sourceFile);
        JsonObject json2 = this.readJsonFile(targetFile);

        if (json1 == null && json2 == null) {
            return CollisionOutcome.BOTH_UNREADABLE;
        }
        if (json1 == null) return CollisionOutcome.KEPT_SOURCE_UNREADABLE;
        if (json2 == null) {
            Files.copy(sourceFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return CollisionOutcome.REPLACED_UNREADABLE_TARGET;
        }

        JsonObject mergedJson;
        try {
            mergedJson = this.join(json1, json2, targetFile);
        } catch (RuntimeException malformed) {
            // A list or number where another kind of value belongs. That must not stop the other packs.
            logger.warn("Could not join " + sourceFile.getPath() + " with the same file of a higher priority pack, so its"
                    + " entries are left out. One of the two holds a value of the wrong kind: " + malformed.getMessage());
            return CollisionOutcome.KEPT_SOURCE_UNREADABLE;
        }

        try (Writer writer = new BufferedWriter(new FileWriter(targetFile), 1 << 16)) {
            new Gson().toJson(mergedJson, writer);
        }

        return CollisionOutcome.MERGED;
    }

    private JsonObject join(JsonObject json1, JsonObject json2, File targetFile) {
        boolean legacyItemModel = this.isLegacyItemModel(targetFile);
        JsonObject mergedJson;
        if (legacyItemModel) {
            mergedJson = this.mergeLegacyItemModelOverrides(json1, json2);
        } else if (this.isItemsFile(targetFile)) {
            mergedJson = this.mergeItemsModels(json1, json2);
        } else if (targetFile.getName().equals("sounds.json")) {
            mergedJson = this.mergeSoundsJson(json1, json2);
        } else if (pathInPack(targetFile).contains("/font/")) {
            // The client draws a character with the first provider in the list that has it.
            mergedJson = this.mergeJsonObjects(json1, json2);
            if (json1.get("providers") instanceof JsonArray lower && json2.get("providers") instanceof JsonArray higher)
                mergedJson.add("providers", this.mergeJsonArrays(higher, lower));
        } else {
            mergedJson = this.mergeJsonObjects(json1, json2);
        }

        // Legacy item models (pre-1.21.4) sort overrides by custom_model_data so
        // numeric ordering survives a deep merge — without this the higher CMD
        // entries can leapfrog lower ones and the wrong model resolves at runtime.
        // The last matching override wins there, so those without a number come first:
        // a vanilla "pulling" state must not replace the model of every custom bow.
        if (legacyItemModel && mergedJson.has("overrides")) {
            this.sortModelOverrides(mergedJson);
        }
        return mergedJson;
    }

    JsonObject readJsonFile(File file) {
        try (FileReader reader = new FileReader(file)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        } catch (Exception e) {
            logger.warn("Malformed JSON: " + file.getAbsolutePath());
            try (FileReader reader = new FileReader(file);
                 JsonReader jsonReader = new JsonReader(reader)) {
                jsonReader.setStrictness(Strictness.LENIENT);
                return JsonParser.parseReader(jsonReader).getAsJsonObject();
            } catch (Exception ex) {
                logger.warn("Unreadable JSON: " + file.getAbsolutePath());
                return null;
            }
        }
    }

    /**
     * Checks if a JSON file is designed to be merged (content can be combined).
     * Files like sounds.json, lang files, atlases, fonts, and vanilla item model overrides can be merged.
     * Custom model files, blockstates, equipment layers, etc. have fixed-size arrays that break when concatenated.
     */
    /** Only the path inside the pack says what a file is. The server may be in a folder called "lang" itself. */
    private static String pathInPack(File file) {
        String path = file.getPath().replace("\\", "/");
        return path.substring(Math.max(0, path.lastIndexOf("/assets/")));
    }

    boolean isMergeableJsonFile(File file) {
        String path = pathInPack(file);
        String fileName = file.getName();

        // sounds.json files should be merged
        if (fileName.equals("sounds.json")) {
            return true;
        }

        // Language files should be merged
        if (path.contains("/lang/") || path.contains("/languages/")) {
            return true;
        }

        // Legacy vanilla item model override files get a special non-recursive merge:
        // only the `overrides` array is combined, while display/texture arrays remain
        // higher-priority-wins. ItemsAdder and older packs can still emit these even
        // on newer servers.
        if (isLegacyItemModel(file)) {
            return true;
        }

        // Atlas files should be merged (sources array)
        if (path.contains("/atlases/")) {
            return true;
        }

        // Font files should be merged (providers array)
        if (path.contains("/font/")) {
            return true;
        }

        // 1.21.4+ item model definitions should be merged (range_dispatch entries, select cases)
        if (path.contains("/items/")) {
            return true;
        }

        // All other JSON files (custom models, blockstates, equipment layers, etc.) should not be merged
        return false;
    }

    private JsonObject mergeJsonObjects(JsonObject json1, JsonObject json2) {
        JsonObject mergedJson = new JsonObject();

        for (String key : json1.keySet()) {
            if (json2.has(key)) {
                JsonElement value1 = json1.get(key);
                JsonElement value2 = json2.get(key);
                if (value1.isJsonObject() && value2.isJsonObject()) {
                    mergedJson.add(key, mergeJsonObjects(value1.getAsJsonObject(), value2.getAsJsonObject()));
                } else if (value1.isJsonArray() && value2.isJsonArray()) {
                    mergedJson.add(key, mergeJsonArrays(value1.getAsJsonArray(), value2.getAsJsonArray()));
                } else {
                    mergedJson.add(key, value2); // Override with the value from json2
                }
            } else {
                mergedJson.add(key, json1.get(key));
            }
        }

        for (String key : json2.keySet()) {
            if (!json1.has(key)) {
                mergedJson.add(key, json2.get(key));
            }
        }

        return mergedJson;
    }

    private JsonArray mergeJsonArrays(JsonArray array1, JsonArray array2) {
        JsonArray mergedArray = new JsonArray();

        for (JsonElement element : array1) {
            mergedArray.add(element);
        }

        for (JsonElement element : array2) {
            mergedArray.add(element);
        }

        return mergedArray;
    }

    /**
     * After all packs are merged, overlay directories may contain atlas files that shadow the base atlas.
     * When Minecraft activates an overlay, its atlas file replaces the base — so any sources defined only
     * in the base are lost. This method copies base atlas sources into each overlay atlas file to prevent that.
     */
    public void mergeBaseAtlasSourcesIntoOverlays(File resourcePackRoot) {
        File packMcmeta = new File(resourcePackRoot, "pack.mcmeta");
        if (!packMcmeta.exists()) return;

        JsonObject mcmeta = readJsonFile(packMcmeta);
        if (mcmeta == null || !(mcmeta.get("overlays") instanceof JsonObject overlays)
                || !(overlays.get("entries") instanceof JsonArray entries)) return;

        for (JsonElement entry : entries) {
            if (!entry.isJsonObject()) continue;
            JsonObject overlayEntry = entry.getAsJsonObject();
            if (!overlayEntry.has("directory")) continue;
            JsonElement directory = overlayEntry.get("directory");
            if (!directory.isJsonPrimitive() || !directory.getAsJsonPrimitive().isString()) continue;
            String overlayDir = directory.getAsString();

            File overlayRoot = new File(resourcePackRoot, overlayDir);
            if (!overlayRoot.exists() || !overlayRoot.isDirectory()) continue;

            mergeBaseAtlasesForOverlay(resourcePackRoot, overlayRoot);
        }
    }

    private void mergeBaseAtlasesForOverlay(File resourcePackRoot, File overlayRoot) {
        File overlayAssets = new File(overlayRoot, "assets");
        if (!overlayAssets.exists() || !overlayAssets.isDirectory()) return;

        File[] namespaces = overlayAssets.listFiles(File::isDirectory);
        if (namespaces == null) return;

        for (File namespace : namespaces) {
            File atlasesDir = new File(namespace, "atlases");
            if (!atlasesDir.exists() || !atlasesDir.isDirectory()) continue;

            File[] atlasFiles = atlasesDir.listFiles((dir, name) -> name.endsWith(".json"));
            if (atlasFiles == null) continue;

            for (File overlayAtlas : atlasFiles) {
                String relativePath = "assets" + File.separatorChar + namespace.getName()
                        + File.separatorChar + "atlases" + File.separatorChar + overlayAtlas.getName();
                File baseAtlas = new File(resourcePackRoot, relativePath);
                if (!baseAtlas.exists()) continue;
                mergeBaseSourcesIntoOverlayAtlas(baseAtlas, overlayAtlas);
            }
        }
    }

    private void mergeBaseSourcesIntoOverlayAtlas(File baseAtlas, File overlayAtlas) {
        JsonObject baseJson = readJsonFile(baseAtlas);
        JsonObject overlayJson = readJsonFile(overlayAtlas);

        if (baseJson == null || overlayJson == null) return;
        if (!(baseJson.get("sources") instanceof JsonArray baseSources)
                || !(overlayJson.get("sources") instanceof JsonArray overlaySources)) return;

        Set<String> existingSignatures = new HashSet<>();
        for (JsonElement e : overlaySources) {
            existingSignatures.add(e.toString());
        }

        JsonArray merged = new JsonArray();
        int addedCount = 0;
        for (JsonElement baseSource : baseSources) {
            if (!existingSignatures.contains(baseSource.toString())) {
                merged.add(baseSource);
                addedCount++;
            }
        }
        for (JsonElement overlaySource : overlaySources) {
            merged.add(overlaySource);
        }

        if (addedCount == 0) return;

        overlayJson.add("sources", merged);

        writeJsonAtomically(overlayAtlas, overlayJson);

        logger.collision("Merged base atlas sources into overlay: " + overlayAtlas.getPath()
                + " (" + addedCount + " sources added from base)");
    }

    public void sanitizeMergedModels(File resourcePackRoot) {
        File assetsDir = new File(resourcePackRoot, "assets");
        if (!assetsDir.exists() || !assetsDir.isDirectory()) return;

        int[] stats = new int[2];
        sanitizeModelsRecursively(assetsDir, stats);
        if (stats[0] > 0 || stats[1] > 0) {
            logger.collision("Sanitized merged models: added particle textures to " + stats[0]
                    + " models, clamped invalid UVs in " + stats[1] + " models");
        }
    }

    private void sanitizeModelsRecursively(File file, int[] stats) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children == null) return;
            for (File child : children) {
                sanitizeModelsRecursively(child, stats);
            }
            return;
        }

        String path = file.getPath().replace("\\", "/");
        if (!path.endsWith(".json") || !path.contains("/models/")) return;

        JsonObject json = readJsonFile(file);
        if (json == null) return;

        boolean addedParticle = addMissingParticleTexture(json);
        boolean clampedUvs = clampModelUvs(json);
        if (!addedParticle && !clampedUvs) return;

        writeJsonAtomically(file, json);

        if (addedParticle) stats[0]++;
        if (clampedUvs) stats[1]++;
    }

    private static void writeJsonAtomically(File file, JsonObject json) {
        java.nio.file.Path pending = null;
        try {
            pending = Files.createTempFile(file.toPath().toAbsolutePath().getParent(), ".rspm-json-", ".tmp");
            try (Writer writer = Files.newBufferedWriter(pending, java.nio.charset.StandardCharsets.UTF_8)) {
                new Gson().toJson(json, writer);
            }
            com.magmaguy.resourcepackmanager.mixer.engine.internal.ZipUtil.publishAtomically(pending, file.toPath());
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException("Failed to write staged JSON " + file, failure);
        } finally {
            if (pending != null) {
                try { Files.deleteIfExists(pending); } catch (IOException ignored) { }
            }
        }
    }

    private boolean addMissingParticleTexture(JsonObject json) {
        if (!json.has("textures") || !json.get("textures").isJsonObject()) return false;
        JsonObject textures = json.getAsJsonObject("textures");
        if (textures.has("particle")) return false;

        for (String key : textures.keySet()) {
            JsonElement value = textures.get(key);
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) continue;
            String texture = value.getAsString();
            if (texture == null || texture.isBlank() || texture.startsWith("#")) continue;
            textures.addProperty("particle", texture);
            return true;
        }

        return false;
    }

    private boolean clampModelUvs(JsonObject json) {
        if (!json.has("elements") || !json.get("elements").isJsonArray()) return false;

        boolean changed = false;
        for (JsonElement element : json.getAsJsonArray("elements")) {
            if (!element.isJsonObject()) continue;
            JsonObject elementObject = element.getAsJsonObject();
            if (!elementObject.has("faces") || !elementObject.get("faces").isJsonObject()) continue;

            JsonObject faces = elementObject.getAsJsonObject("faces");
            for (String faceName : faces.keySet()) {
                JsonElement faceElement = faces.get(faceName);
                if (!faceElement.isJsonObject()) continue;
                JsonObject face = faceElement.getAsJsonObject();
                if (!face.has("uv") || !face.get("uv").isJsonArray()) continue;

                JsonArray uv = face.getAsJsonArray("uv");
                for (int i = 0; i < uv.size(); i++) {
                    JsonElement coordinate = uv.get(i);
                    if (!coordinate.isJsonPrimitive() || !coordinate.getAsJsonPrimitive().isNumber()) continue;

                    double value = coordinate.getAsDouble();
                    double clamped = Math.max(0.0, Math.min(16.0, value));
                    if (Double.compare(value, clamped) != 0) {
                        uv.set(i, new JsonPrimitive(clamped));
                        changed = true;
                    }
                }
            }
        }

        return changed;
    }

    private void mergePackMcmeta(File sourceFile, File targetFile) throws IOException {
        JsonObject source = readJsonFile(sourceFile);
        JsonObject target = readJsonFile(targetFile);

        if (source == null) return;
        if (target == null) {
            Files.copy(sourceFile.toPath(), targetFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return;
        }

        // Take the highest pack_format
        if (!(target.get("pack") instanceof JsonObject)) target.remove("pack");
        if (source.get("pack") instanceof JsonObject sourcePack && target.get("pack") instanceof JsonObject targetPack) {
            boolean normalizedFormats = false;
            try {
                normalizedFormats = mergePackFormatDeclaration(sourcePack, targetPack);
            } catch (RuntimeException malformed) {
                logger.warn("Could not read the format numbers of " + sourceFile.getPath() + " or of a higher priority pack: "
                        + malformed.getMessage());
            }
            for (String key : sourcePack.keySet()) {
                if (!targetPack.has(key) && !(normalizedFormats && isPackFormatField(key))) {
                    targetPack.add(key, sourcePack.get(key).deepCopy());
                }
            }
        }

        // Merge overlay entries from both packs
        JsonArray mergedEntries = new JsonArray();

        JsonObject targetOverlays = target.has("overlays") && target.get("overlays").isJsonObject()
                ? target.getAsJsonObject("overlays") : null;
        JsonObject sourceOverlays = source.has("overlays") && source.get("overlays").isJsonObject()
                ? source.getAsJsonObject("overlays") : null;
        boolean targetEntriesArray = targetOverlays != null && targetOverlays.has("entries")
                && targetOverlays.get("entries").isJsonArray();
        boolean sourceEntriesArray = sourceOverlays != null && sourceOverlays.has("entries")
                && sourceOverlays.get("entries").isJsonArray();

        // The client puts the last overlay of the list on top, so the higher priority pack's come last.
        Set<String> targetDirs = new HashSet<>();
        if (targetEntriesArray) {
            for (JsonElement e : targetOverlays.getAsJsonArray("entries")) {
                if (e.isJsonObject() && e.getAsJsonObject().get("directory") instanceof JsonPrimitive directory)
                    targetDirs.add(directory.getAsString());
            }
        }
        if (sourceEntriesArray) {
            for (JsonElement e : sourceOverlays.getAsJsonArray("entries")) {
                // Malformed/extended entries are preserved so the source author can diagnose
                // them in the published pack instead of silently losing metadata.
                if (!e.isJsonObject() || !(e.getAsJsonObject().get("directory") instanceof JsonPrimitive directory)
                        || !targetDirs.contains(directory.getAsString())) mergedEntries.add(e);
            }
        }
        if (targetEntriesArray) mergedEntries.addAll(targetOverlays.getAsJsonArray("entries"));

        int completedEntries = 0;
        if (mergedEntries.size() > 0 || targetEntriesArray || sourceEntriesArray) {
            // Preserve the overlay objects and each entry as supplied. There is no safe general
            // rewrite for the two Minecraft metadata dialects: an author's formats and
            // min_format/max_format fields may intentionally describe different client eras.
            // The merge operations are concatenating distinct directories, where duplicate paths
            // retain the higher-priority entry because their files share one directory, and
            // completing the list-wide formats requirement the concatenation itself can create.
            completedEntries = addLegacyFormatsRequiredByCombinedList(mergedEntries);
            JsonObject overlays = targetOverlays == null ? new JsonObject() : targetOverlays.deepCopy();
            if (sourceOverlays != null) {
                for (String key : sourceOverlays.keySet()) {
                    if (!overlays.has(key) && !key.equals("entries")) {
                        overlays.add(key, sourceOverlays.get(key).deepCopy());
                    }
                }
            }
            overlays.add("entries", mergedEntries);
            target.add("overlays", overlays);
        } else if (targetOverlays == null && sourceOverlays != null) {
            // A malformed/non-array source declaration cannot be combined. Preserve it verbatim
            // rather than replacing it with an empty entries array.
            target.add("overlays", sourceOverlays.deepCopy());
        }

        // Preserve any non-standard top-level keys from source (e.g. "sodium" with ignored_shaders).
        // Unknown metadata belongs to the pack author; dropping it during a collision changes the
        // source pack even when the mixer has no reason to interpret that key.
        for (String key : source.keySet()) {
            if (!target.has(key)) {
                target.add(key, source.get(key).deepCopy());
            }
        }

        try (Writer writer = new BufferedWriter(new FileWriter(targetFile), 1 << 16)) {
            new Gson().toJson(target, writer);
        }

        logger.collision("Merged pack.mcmeta: " + targetFile.getPath());
        if (completedEntries > 0) {
            logger.collision("Added the formats range to " + completedEntries
                    + " overlay entries so the combined overlay list stays loadable: " + targetFile.getPath());
        }
    }

    /**
     * Minecraft 1.21.9+ validates overlay format fields across the whole list: once any overlay
     * reaches resource-pack format 64 or lower, every overlay must also declare {@code formats},
     * or the client rejects the pack's metadata and loads none of the merged pack. Two lists that
     * are each valid can break that rule once concatenated, so an entry declaring only
     * min_format/max_format gains the equivalent formats range. The range selects the same
     * clients as the entry's own bounds, so no overlay changes meaning; entries that already
     * declare formats, or whose bounds do not parse, stay exactly as their author wrote them.
     */
    int addLegacyFormatsRequiredByCombinedList(JsonArray entries) {
        boolean required = false;
        for (JsonElement element : entries) {
            if (!element.isJsonObject()) continue;
            Integer effectiveMin = effectiveOverlayMinMajor(element.getAsJsonObject());
            if (effectiveMin != null && effectiveMin <= LAST_PRE_MINOR_CLIENT_PACK_FORMAT) {
                required = true;
                break;
            }
        }
        if (!required) return 0;

        int completed = 0;
        for (int index = 0; index < entries.size(); index++) {
            JsonElement element = entries.get(index);
            if (!element.isJsonObject() || element.getAsJsonObject().has("formats")) continue;
            JsonObject entry = element.getAsJsonObject();
            PackFormat min = readFormatBound(entry.get("min_format"), false);
            PackFormat max = readFormatBound(entry.get("max_format"), true);
            if (min == null || max == null || min.compareTo(max) > 0) continue;

            // Minecraft accepts a formats maximum equal to max_format or to 64. A range that
            // starts at 64 or lower is capped at 64 because only those clients read formats.
            JsonObject formats = new JsonObject();
            formats.addProperty("min_inclusive", min.major());
            formats.addProperty("max_inclusive", min.major() <= LAST_PRE_MINOR_CLIENT_PACK_FORMAT
                    ? Math.min(max.major(), LAST_PRE_MINOR_CLIENT_PACK_FORMAT)
                    : max.major());
            JsonObject completedEntry = entry.deepCopy();
            completedEntry.add("formats", formats);
            entries.set(index, completedEntry);
            completed++;
        }
        return completed;
    }

    // Mirrors Minecraft's effective lower bound: the lower of min_format and formats.
    private Integer effectiveOverlayMinMajor(JsonObject entry) {
        PackFormat min = readFormatBound(entry.get("min_format"), false);
        int[] formats;
        try {
            formats = parseSupportedFormatsRange(entry.get("formats"));
        } catch (RuntimeException malformed) {
            formats = null;
        }
        if (min != null) return formats == null ? min.major() : Math.min(min.major(), formats[0]);
        return formats == null ? null : formats[0];
    }

    /** The clients an overlay entry is for, by either of its two declarations, or null when neither can be read. */
    PackFormatRange overlayClients(JsonObject entry) {
        PackFormat min = readFormatBound(entry.get("min_format"), false);
        PackFormat max = readFormatBound(entry.get("max_format"), true);
        try {
            int[] formats = parseSupportedFormatsRange(entry.get("formats"));
            if (formats != null) {
                PackFormat legacyMin = new PackFormat(formats[0], 0);
                PackFormat legacyMax = new PackFormat(formats[1], Integer.MAX_VALUE);
                if (min == null || legacyMin.compareTo(min) < 0) min = legacyMin;
                if (max == null || legacyMax.compareTo(max) > 0) max = legacyMax;
            }
        } catch (RuntimeException malformed) {
            return null;
        }
        return min == null || max == null ? null : new PackFormatRange(min, max);
    }

    /** Declares the clients of an overlay entry. {@code formats}, for clients before 1.21.9, is added where the whole list needs it. */
    void declareClients(JsonObject entry, JsonElement min, PackFormat max) {
        entry.add("min_format", min);
        entry.add("max_format", max.toJson(true));
        entry.remove("formats");
    }

    private boolean mergePackFormatDeclaration(JsonObject sourcePack, JsonObject targetPack) {
        boolean sourceHasRange = hasExplicitFormatRange(sourcePack);
        boolean targetHasRange = hasExplicitFormatRange(targetPack);

        if (!sourceHasRange && !targetHasRange) {
            if (sourcePack.has("pack_format") && targetPack.has("pack_format")) {
                int sourceFormat = sourcePack.get("pack_format").getAsInt();
                int targetFormat = targetPack.get("pack_format").getAsInt();
                targetPack.addProperty("pack_format", Math.max(sourceFormat, targetFormat));
            }
            return false;
        }

        PackFormatRange sourceRange = readPackFormatRange(sourcePack);
        PackFormatRange targetRange = readPackFormatRange(targetPack);

        if (sourceRange == null && targetRange == null) return false;
        if (sourceRange == null) {
            normalizePackFormatDeclaration(targetPack, targetRange.min(), targetRange.max());
            return true;
        }
        if (targetRange == null) {
            normalizePackFormatDeclaration(targetPack, sourceRange.min(), sourceRange.max());
            return true;
        }

        normalizePackFormatDeclaration(
                targetPack,
                sourceRange.min().compareTo(targetRange.min()) < 0 ? sourceRange.min() : targetRange.min(),
                sourceRange.max().compareTo(targetRange.max()) > 0 ? sourceRange.max() : targetRange.max());
        return true;
    }

    private boolean isPackFormatField(String key) {
        return key.equals("pack_format") || key.equals("supported_formats")
                || key.equals("min_format") || key.equals("max_format");
    }

    private boolean hasExplicitFormatRange(JsonObject pack) {
        return pack.has("min_format") || pack.has("max_format") || pack.has("supported_formats");
    }

    private PackFormatRange readPackFormatRange(JsonObject pack) {
        int packFormat = pack.has("pack_format") ? pack.get("pack_format").getAsInt() : -1;
        int[] supportedRange = parseSupportedFormatsRange(pack.get("supported_formats"));

        if (pack.has("min_format") || pack.has("max_format")) {
            PackFormat min = readFormatBound(pack.get("min_format"), false);
            PackFormat max = readFormatBound(pack.get("max_format"), true);

            if (min == null) {
                int major = supportedRange != null ? supportedRange[0] : packFormat;
                if (major >= 0) min = new PackFormat(major, 0);
            }
            if (max == null) {
                int major = supportedRange != null ? supportedRange[1] : packFormat;
                if (major >= 0) max = new PackFormat(major, Integer.MAX_VALUE);
            }
            if (min != null && max != null) return new PackFormatRange(min, max);
        }

        if (supportedRange != null) return new PackFormatRange(
                new PackFormat(supportedRange[0], 0), new PackFormat(supportedRange[1], Integer.MAX_VALUE));
        if (packFormat >= 0) return new PackFormatRange(
                new PackFormat(packFormat, 0), new PackFormat(packFormat, Integer.MAX_VALUE));
        return null;
    }

    private void normalizePackFormatDeclaration(JsonObject pack, PackFormat min, PackFormat max) {
        if (min.compareTo(max) > 0) {
            PackFormat swap = min;
            min = max;
            max = swap;
        }

        if (max.major() > LAST_PRE_MINOR_CLIENT_PACK_FORMAT) {
            pack.add("min_format", min.toJson(false));
            pack.add("max_format", max.toJson(true));

            if (min.major() <= LAST_PRE_MINOR_CLIENT_PACK_FORMAT) {
                JsonArray supportedFormats = new JsonArray();
                supportedFormats.add(min.major());
                supportedFormats.add(LAST_PRE_MINOR_CLIENT_PACK_FORMAT);
                pack.add("supported_formats", supportedFormats);
                ensurePackFormatInRange(pack, min.major(), max.major(), min.major());
            } else {
                pack.remove("supported_formats");
                ensurePackFormatInRange(pack, min.major(), max.major(), min.major());
            }
        } else {
            pack.remove("min_format");
            pack.remove("max_format");
            JsonArray supportedFormats = new JsonArray();
            supportedFormats.add(min.major());
            supportedFormats.add(max.major());
            pack.add("supported_formats", supportedFormats);
            ensurePackFormatInRange(pack, min.major(), max.major(), max.major());
        }
    }

    private void ensurePackFormatInRange(JsonObject pack, int min, int max, int fallback) {
        if (!pack.has("pack_format")
                || !pack.get("pack_format").isJsonPrimitive()
                || !pack.getAsJsonPrimitive("pack_format").isNumber()) {
            pack.addProperty("pack_format", fallback);
            return;
        }

        int packFormat = pack.get("pack_format").getAsInt();
        if (packFormat < min || packFormat > max) {
            pack.addProperty("pack_format", fallback);
        }
    }

    // Unlike supported_formats, these arrays are one [major, minor] version, not a range.
    // An omitted minor means zero for a lower bound and every minor for an upper bound.
    private PackFormat readFormatBound(JsonElement element, boolean upper) {
        if (element == null) return null;
        JsonElement major = element;
        JsonElement minor = null;
        if (element.isJsonArray()) {
            JsonArray parts = element.getAsJsonArray();
            // The client reads up to 256 numbers here and uses the first two.
            if (parts.isEmpty() || parts.size() > 256) return null;
            major = parts.get(0);
            if (parts.size() > 1) minor = parts.get(1);
        }
        Integer majorNumber = readNonNegativeInteger(major);
        Integer minorNumber = minor == null ? (upper ? Integer.MAX_VALUE : 0) : readNonNegativeInteger(minor);
        return majorNumber == null || minorNumber == null ? null : new PackFormat(majorNumber, minorNumber);
    }

    private Integer readNonNegativeInteger(JsonElement element) {
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) return null;
        try {
            // The client cuts off what follows the decimal point.
            java.math.BigDecimal number = element.getAsBigDecimal();
            return number.signum() < 0 || number.compareTo(java.math.BigDecimal.valueOf(Integer.MAX_VALUE)) > 0
                    ? null : number.intValue();
        } catch (NumberFormatException malformed) {
            return null;
        }
    }

    record PackFormatRange(PackFormat min, PackFormat max) { }

    record PackFormat(int major, int minor) implements Comparable<PackFormat> {
        @Override
        public int compareTo(PackFormat other) {
            int majorOrder = Integer.compare(major, other.major);
            return majorOrder != 0 ? majorOrder : Integer.compare(minor, other.minor);
        }

        /** The next higher one. There is none after the very last, which stands for "no upper limit". */
        PackFormat next() {
            if (major == Integer.MAX_VALUE) return new PackFormat(major, Integer.MAX_VALUE);
            return minor == Integer.MAX_VALUE ? new PackFormat(major + 1, 0) : new PackFormat(major, minor + 1);
        }

        PackFormat previous() {
            return minor == 0 ? new PackFormat(major - 1, Integer.MAX_VALUE) : new PackFormat(major, minor - 1);
        }

        JsonElement toJson(boolean upper) {
            if (minor == (upper ? Integer.MAX_VALUE : 0)) return new JsonPrimitive(major);
            JsonArray parts = new JsonArray();
            parts.add(major);
            parts.add(minor);
            return parts;
        }
    }

    /**
     * Parse `supported_formats` in any of its three documented shapes (int, 2-int array,
     * {min_inclusive, max_inclusive} object) into a [min, max] pair. Returns null when
     * the field is missing or malformed so the caller can fall back to "use the other
     * side's value" instead of corrupting the field.
     */
    private int[] parseSupportedFormatsRange(JsonElement el) {
        if (el == null) return null;
        if (el.isJsonPrimitive()) {
            int v = el.getAsInt();
            return new int[]{v, v};
        }
        if (el.isJsonArray()) {
            JsonArray arr = el.getAsJsonArray();
            if (arr.size() >= 2) return new int[]{arr.get(0).getAsInt(), arr.get(1).getAsInt()};
            return null;
        }
        if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            if (!obj.has("min_inclusive") || !obj.has("max_inclusive")) return null;
            return new int[]{obj.get("min_inclusive").getAsInt(), obj.get("max_inclusive").getAsInt()};
        }
        return null;
    }

    /**
     * Performs the one metadata check that belongs to the mixer: an overlay directory must not
     * escape the assembled pack root. Format declarations are deliberately left byte-for-byte
     * alone. A pack author owns the meaning and validity of those fields, and rewriting them can
     * silently change which clients receive an overlay. This method is retained as the publication
     * boundary called by {@link MixEngine}; it no longer normalizes a single input pack.
     */
    public void normalizeAndValidateOverlayMetadata(File resourcePackRoot) throws IOException {
        File packMcmeta = new File(resourcePackRoot, "pack.mcmeta");
        if (!packMcmeta.exists()) return;

        JsonObject mcmeta = readJsonFile(packMcmeta);
        if (mcmeta == null) return;
        if (!mcmeta.has("overlays")) return;

        JsonElement overlaysElement = mcmeta.get("overlays");
        if (!overlaysElement.isJsonObject()) return;
        JsonObject overlays = overlaysElement.getAsJsonObject();
        if (!overlays.has("entries")) return;

        JsonElement entriesElement = overlays.get("entries");
        if (!entriesElement.isJsonArray()) return;
        for (JsonElement element : entriesElement.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            JsonElement directory = element.getAsJsonObject().get("directory");
            if (directory == null) continue;
            if (!directory.isJsonPrimitive() || !directory.getAsJsonPrimitive().isString()
                    || readOverlayDirectory(element.getAsJsonObject()) == null) {
                throw new IOException("Overlay entry has an unsafe directory");
            }
        }
    }

    /**
     * Minecraft refuses a whole pack over one overlay entry it cannot read, or over a feature it does not
     * know. In the merged pack that would take the content of every plugin from every player, so a pack with
     * such an entry goes without its overlays. Features are only switched on by data packs.
     */
    void leaveOutWhatTheClientRefuses(File packRoot, String packName) throws IOException {
        File packMcmeta = new File(packRoot, "pack.mcmeta");
        JsonObject content = packMcmeta.isFile() ? readJsonFile(packMcmeta) : null;
        if (content == null) return;
        boolean changed = content.remove("features") != null;
        JsonElement unreadable = content.has("overlays") ? unreadableOverlay(content.get("overlays")) : null;
        if (unreadable != null) {
            logger.warn("Resource pack " + packName + " is merged without its overlays. Minecraft refuses a pack that has"
                    + " this in the overlays of its pack.mcmeta: " + unreadable);
            content.remove("overlays");
            changed = true;
        }
        if (changed) writeJsonAtomically(packMcmeta, content);
        settleOverlayFormats(packRoot);
    }

    private JsonElement unreadableOverlay(JsonElement section) {
        if (!(section instanceof JsonObject overlays) || !(overlays.get("entries") instanceof JsonArray entries)) return section;
        for (JsonElement entry : entries) if (!isReadableOverlay(entry)) return entry;
        return null;
    }

    private boolean isReadableOverlay(JsonElement element) {
        if (!(element instanceof JsonObject entry) || !(entry.get("directory") instanceof JsonPrimitive directory)
                || !directory.isString() || !directory.getAsString().matches("[-_a-zA-Z0-9.]+")) return false;
        // Without any format the client passes the entry over.
        if (!declares(entry, "min_format") && !declares(entry, "max_format") && !declares(entry, "formats")) return true;
        if (declares(entry, "min_format") && readFormatBound(entry.get("min_format"), false) == null
                || declares(entry, "max_format") && readFormatBound(entry.get("max_format"), true) == null
                || declares(entry, "formats") && readFormats(entry) == null) return false;
        PackFormatRange range = declaredRange(entry);
        return range != null && range.min().compareTo(range.max()) <= 0;
    }

    private static boolean declares(JsonObject entry, String field) {
        return entry.has(field) && !entry.get(field).isJsonNull();
    }

    /** The first and last format of {@code formats} in any of its three forms, or null when it is absent or unreadable. */
    private int[] readFormats(JsonObject entry) {
        if (!declares(entry, "formats")) return null;
        JsonElement first = entry.get("formats");
        JsonElement last = first;
        if (first instanceof JsonArray list) {
            if (list.size() != 2) return null;
            first = list.get(0);
            last = list.get(1);
        } else if (first instanceof JsonObject range) {
            last = range.get("max_inclusive");
            first = range.get("min_inclusive");
        }
        if (first == null || last == null) return null;
        Integer from = readNonNegativeInteger(first);
        Integer to = readNonNegativeInteger(last);
        return from == null || to == null || from > to ? null : new int[]{from, to};
    }

    /** What the author meant: the new fields where they are given, the old one for the rest. */
    private PackFormatRange declaredRange(JsonObject entry) {
        PackFormat min = declares(entry, "min_format") ? readFormatBound(entry.get("min_format"), false) : null;
        PackFormat max = declares(entry, "max_format") ? readFormatBound(entry.get("max_format"), true) : null;
        int[] formats = readFormats(entry);
        if (min == null && formats != null) min = new PackFormat(formats[0], 0);
        if (max == null && formats != null) max = new PackFormat(formats[1], Integer.MAX_VALUE);
        return min == null || max == null ? null : new PackFormatRange(min, max);
    }

    /**
     * Minecraft judges the formats of all overlay entries together, and refuses the pack when they do not add
     * up: an old field that ends after 64 without the new ones, two fields that disagree, or the old field
     * where no overlay is for a client that reads it. Entries it objects to get the same range in the form it
     * accepts. All others stay as their author wrote them.
     */
    void settleOverlayFormats(File packRoot) {
        File packMcmeta = new File(packRoot, "pack.mcmeta");
        JsonObject content = packMcmeta.isFile() ? readJsonFile(packMcmeta) : null;
        if (content == null || !(content.get("overlays") instanceof JsonObject overlays)
                || !(overlays.get("entries") instanceof JsonArray entries)) return;
        boolean oldClients = false;
        for (JsonElement element : entries) {
            Integer first = element instanceof JsonObject entry ? effectiveOverlayMinMajor(entry) : null;
            oldClients |= first != null && first <= LAST_PRE_MINOR_CLIENT_PACK_FORMAT;
        }
        boolean changed = false;
        for (JsonElement element : entries) {
            if (!(element instanceof JsonObject entry) || isAcceptedRange(entry, oldClients)) continue;
            PackFormatRange range = declaredRange(entry);
            if (range == null) continue;
            declareClients(entry, range.min().toJson(false), range.max());
            int first = range.min().major();
            int last = range.max().major();
            if (oldClients) {
                JsonObject formats = new JsonObject();
                formats.addProperty("min_inclusive", first);
                formats.addProperty("max_inclusive", first <= LAST_PRE_MINOR_CLIENT_PACK_FORMAT
                        ? Math.min(last, LAST_PRE_MINOR_CLIENT_PACK_FORMAT) : last);
                entry.add("formats", formats);
            }
            changed = true;
        }
        if (changed) writeJsonAtomically(packMcmeta, content);
    }

    /** Minecraft's own rule. {@code oldClients} is whether any entry of the list is for format 64 or lower. */
    private boolean isAcceptedRange(JsonObject entry, boolean oldClients) {
        boolean min = declares(entry, "min_format");
        int[] formats = readFormats(entry);
        if (!min && !declares(entry, "max_format") && formats == null) return true;
        if (min != declares(entry, "max_format") || oldClients && formats == null) return false;
        if (!min) return formats[1] <= LAST_PRE_MINOR_CLIENT_PACK_FORMAT;
        PackFormatRange range = declaredRange(entry);
        if (range == null) return false;
        if (range.min().major() > LAST_PRE_MINOR_CLIENT_PACK_FORMAT && !oldClients) return formats == null;
        return formats != null && formats[0] == range.min().major()
                && (formats[1] == range.max().major() || formats[1] == LAST_PRE_MINOR_CLIENT_PACK_FORMAT);
    }

    String readOverlayDirectory(JsonObject entry) {
        if (!entry.has("directory")) return null;
        JsonElement directory = entry.get("directory");
        if (!directory.isJsonPrimitive() || !directory.getAsJsonPrimitive().isString()) return null;
        String value = directory.getAsString();
        if (value.isBlank() || value.indexOf('\0') >= 0) return null;
        java.nio.file.Path path;
        try {
            path = java.nio.file.Paths.get(value).normalize();
        } catch (RuntimeException exception) {
            return null;
        }
        if (path.isAbsolute() || path.startsWith("..")) return null;
        return value;
    }

    private boolean isLegacyItemModel(File file) {
        return pathInPack(file).contains("/minecraft/models/item/");
    }

    private JsonObject mergeLegacyItemModelOverrides(JsonObject source, JsonObject target) {
        if (!source.has("overrides") || !source.get("overrides").isJsonArray()) {
            return target;
        }

        JsonObject merged = target.deepCopy();
        JsonArray mergedOverrides = new JsonArray();
        JsonArray targetOverrides = target.get("overrides") instanceof JsonArray own ? own : new JsonArray();
        Set<String> targetKeys = new HashSet<>();
        for (JsonElement element : targetOverrides) targetKeys.add(legacyOverrideKey(element));

        // The last override that matches wins, so the higher priority pack's come after the others.
        for (JsonElement element : source.getAsJsonArray("overrides")) {
            // An item can have several overrides for one number, such as a bow's pulling states.
            if (!targetKeys.contains(legacyOverrideKey(element))) {
                mergedOverrides.add(element);
            }
        }
        mergedOverrides.addAll(targetOverrides);

        if (mergedOverrides.size() > 0) {
            merged.add("overrides", mergedOverrides);
        }
        return merged;
    }

    private String legacyOverrideKey(JsonElement override) {
        try {
            JsonObject object = override.getAsJsonObject();
            JsonObject predicate = object.getAsJsonObject("predicate");
            JsonElement customModelData = predicate.get("custom_model_data");
            if (customModelData != null) {
                return "custom_model_data:" + customModelData;
            }
        } catch (Exception ignored) {
            // Fall through to full JSON signature.
        }
        return override.toString();
    }

    private boolean isItemsFile(File file) {
        String path = pathInPack(file);
        return path.contains("/items/") && !path.contains("/models/item/");
    }

    private void sortModelOverrides(JsonObject modelJson) {
        JsonArray overrides = modelJson.getAsJsonArray("overrides");
        if (overrides == null || overrides.size() <= 1) return;

        List<JsonElement> sorted = new ArrayList<>();
        for (JsonElement e : overrides) sorted.add(e);

        sorted.sort((a, b) -> {
            int cmdA = getCustomModelData(a);
            int cmdB = getCustomModelData(b);
            return Integer.compare(cmdA, cmdB);
        });

        JsonArray sortedArray = new JsonArray();
        for (JsonElement e : sorted) sortedArray.add(e);
        modelJson.add("overrides", sortedArray);
    }

    private int getCustomModelData(JsonElement override) {
        try {
            return override.getAsJsonObject()
                    .getAsJsonObject("predicate")
                    .get("custom_model_data").getAsInt();
        } catch (Exception e) {
            return Integer.MIN_VALUE;
        }
    }

    private JsonObject mergeItemsModels(JsonObject source, JsonObject target) {
        // Items definitions (assets/<ns>/items/*.json, 1.21.4+) are only safely
        // mergeable when both files have a `model` block of the SAME dispatch
        // type (range_dispatch or select) with the same property. Those have a
        // documented "entries/cases" array semantics that can combine across packs.
        //
        // Every other shape — plain `model`, `composite`, `bundle/selected_item`,
        // `special`, `empty`, or two dispatch types that don't match — is NOT
        // safely mergeable. Falling through to a generic deep-merge would:
        //   - concatenate `transformation.translation/scale/rotation` (fixed-length
        //     numeric arrays) into invalid 6-element arrays,
        //   - concatenate `tints` RGB triplets into double-length nonsense,
        //   - concatenate `composite.models` arrays, stacking layers from the
        //     lower-priority pack on top of the higher one (wrong render order).
        // In all those cases the higher-priority pack wins atomically — the same
        // policy vanilla itself uses for stacked-pack collisions.

        if (!source.has("model") || !target.has("model")) {
            return target;
        }

        JsonObject sourceModel = source.getAsJsonObject("model");
        JsonObject targetModel = target.getAsJsonObject("model");

        String sourceType = sourceModel.has("type") ? sourceModel.get("type").getAsString().replace("minecraft:", "") : "";
        String targetType = targetModel.has("type") ? targetModel.get("type").getAsString().replace("minecraft:", "") : "";

        if (sourceType.equals(targetType) && sameDispatch(sourceModel, targetModel)
                && (sourceType.equals("range_dispatch") || sourceType.equals("select"))) {
            if (sourceType.equals("range_dispatch")) mergeRangeDispatchEntries(sourceModel, targetModel);
            else mergeSelectCases(sourceModel, targetModel);
            copyNonModelKeys(source, target);
            return target;
        }

        // Incompatible types or non-dispatch model: higher priority (target) wins atomically.
        return target;
    }

    /**
     * Copies every top-level key except {@code model} from {@code source} into
     * {@code target} when the target doesn't already define it (higher priority
     * wins on conflicts).
     */
    private void copyNonModelKeys(JsonObject source, JsonObject target) {
        for (String key : source.keySet()) {
            if (!key.equals("model") && !target.has(key)) {
                target.add(key, source.get(key));
            }
        }
    }

    private void mergeRangeDispatchEntries(JsonObject sourceModel, JsonObject targetModel) {
        JsonArray sourceEntries = sourceModel.has("entries") ? sourceModel.getAsJsonArray("entries") : new JsonArray();
        JsonArray targetEntries = targetModel.has("entries") ? targetModel.getAsJsonArray("entries") : new JsonArray();

        // Collect all entries, target (higher priority) wins on threshold conflicts
        Map<Double, JsonElement> entryMap = new LinkedHashMap<>();
        for (JsonElement e : sourceEntries) {
            double threshold = e.getAsJsonObject().has("threshold")
                    ? e.getAsJsonObject().get("threshold").getAsDouble() : 0;
            entryMap.put(threshold, e);
        }
        for (JsonElement e : targetEntries) {
            double threshold = e.getAsJsonObject().has("threshold")
                    ? e.getAsJsonObject().get("threshold").getAsDouble() : 0;
            entryMap.put(threshold, e);
        }

        List<Map.Entry<Double, JsonElement>> sorted = new ArrayList<>(entryMap.entrySet());
        sorted.sort(Comparator.comparingDouble(Map.Entry::getKey));

        JsonArray merged = new JsonArray();
        for (Map.Entry<Double, JsonElement> entry : sorted) {
            merged.add(entry.getValue());
        }

        targetModel.add("entries", merged);
    }

    private void mergeSelectCases(JsonObject sourceModel, JsonObject targetModel) {
        JsonArray sourceCases = sourceModel.has("cases") ? sourceModel.getAsJsonArray("cases") : new JsonArray();
        JsonArray targetCases = targetModel.has("cases") ? targetModel.getAsJsonArray("cases") : new JsonArray();

        Map<String, JsonElement> caseMap = new LinkedHashMap<>();
        addSelectCases(caseMap, sourceCases);
        addSelectCases(caseMap, targetCases);

        JsonArray merged = new JsonArray();
        for (JsonElement e : caseMap.values()) {
            merged.add(e);
        }

        targetModel.add("cases", merged);
    }

    /** Whether two dispatches look at the same value of the item, however their packs spell it. */
    private static boolean sameDispatch(JsonObject source, JsonObject target) {
        return dispatchParameters(source).equals(dispatchParameters(target));
    }

    private static JsonObject dispatchParameters(JsonObject dispatch) {
        JsonObject parameters = dispatch.deepCopy();
        for (String key : List.of("type", "entries", "cases", "fallback")) parameters.remove(key);
        for (String key : List.of("property", "component"))
            if (parameters.has(key) && parameters.get(key).isJsonPrimitive())
                parameters.addProperty(key, parameters.get(key).getAsString().replace("minecraft:", ""));
        // The defaults mean the same whether or not a pack writes them out.
        if (new JsonPrimitive(0).equals(parameters.get("index"))) parameters.remove("index");
        if (new JsonPrimitive(1).equals(parameters.get("scale"))) parameters.remove("scale");
        return parameters;
    }

    private static void addSelectCases(Map<String, JsonElement> cases, JsonArray input) {
        for (JsonElement element : input) {
            JsonObject definition = element.getAsJsonObject();
            JsonElement when = definition.get("when");
            if (when == null) continue;
            Iterable<JsonElement> values = when.isJsonArray() ? when.getAsJsonArray() : List.of(when);
            for (JsonElement value : values) {
                JsonObject scalarCase = definition.deepCopy();
                scalarCase.add("when", value);
                cases.put(value.isJsonPrimitive() ? value.getAsString() : value.toString(), scalarCase);
            }
        }
    }

    private JsonObject mergeSoundsJson(JsonObject source, JsonObject target) {
        JsonObject merged = new JsonObject();

        // Start with all source (lower priority) events
        for (String key : source.keySet()) {
            merged.add(key, source.get(key));
        }

        // Apply target (higher priority) events
        for (String key : target.keySet()) {
            JsonElement targetEvent = target.get(key);
            if (!merged.has(key)) {
                merged.add(key, targetEvent);
                continue;
            }

            if (targetEvent.isJsonObject()) {
                JsonObject targetObj = targetEvent.getAsJsonObject();
                boolean replace = targetObj.has("replace") && targetObj.get("replace").getAsBoolean();

                if (replace) {
                    merged.add(key, targetEvent);
                } else {
                    JsonObject sourceObj = merged.get(key).isJsonObject()
                            ? merged.get(key).getAsJsonObject() : new JsonObject();
                    JsonObject mergedEvent = new JsonObject();

                    JsonArray mergedSounds = new JsonArray();
                    if (sourceObj.has("sounds")) {
                        mergedSounds.addAll(sourceObj.getAsJsonArray("sounds"));
                    }
                    if (targetObj.has("sounds")) {
                        mergedSounds.addAll(targetObj.getAsJsonArray("sounds"));
                    }
                    mergedEvent.add("sounds", mergedSounds);

                    for (String prop : sourceObj.keySet()) {
                        if (!prop.equals("sounds") && !prop.equals("replace")) {
                            mergedEvent.add(prop, sourceObj.get(prop));
                        }
                    }
                    for (String prop : targetObj.keySet()) {
                        if (!prop.equals("sounds") && !prop.equals("replace")) {
                            mergedEvent.add(prop, targetObj.get(prop));
                        }
                    }

                    // The source replaces the vanilla event; an addition on top of it does not undo that.
                    if (sourceObj.has("replace") && sourceObj.get("replace").getAsBoolean())
                        mergedEvent.addProperty("replace", true);

                    merged.add(key, mergedEvent);
                }
            } else {
                merged.add(key, targetEvent);
            }
        }

        return merged;
    }
}
