package com.magmaguy.resourcepackmanager.bedrock.generic;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.magmaguy.resourcepackmanager.bedrock.BedrockLog;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.Cancellation;

import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Scans a merged Java resource pack directory for 1.21.4+ items definition files
 * across every namespace, including {@code minecraft}. Modern vanilla item overrides
 * such as {@code assets/minecraft/items/carrot_on_a_stick.json} are where many packs
 * define their custom-model-data branches.
 * All plugin namespaces are processed uniformly; there is no FMM-specific carve-out.
 * A producer can leave items out of the conversion by declaring them Java-only, see
 * {@link #JAVA_ONLY_DIR}.
 *
 * <p>This is the entry point of the generic Java→Bedrock pipeline. Subsequent phases
 * (model walker, base-item resolver, geometry/attachable emission) consume the
 * {@link ItemsDefinition} list produced here.
 *
 * <p>Phase 1 scope: discovery only. Files are parsed into {@link ItemsDefinition}
 * records but no conversion is performed.
 */
public final class GenericJavaScanner {

    /**
     * Producers declare Java-only items with {@code assets/<ns>/rspm_item_java_only/<path>.json}.
     * The declaration leaves out {@code items/<path>.json} and every items definition under
     * {@code items/<path>/}, so they get no Geyser mapping, icon or attachable. Only the file's
     * presence matters; producers write {@code {}}. FreeMinecraftModels declares the sprite items
     * of each particle effect, which only its Java item displays show while Bedrock players get
     * the native particle.
     */
    static final String JAVA_ONLY_DIR = "rspm_item_java_only";

    private GenericJavaScanner() {}

    /**
     * Walks the merged pack's {@code assets/} tree and returns every parseable items
     * definition file (1.21.4+ format).
     */
    public static List<ItemsDefinition> scan(File mergedJavaPack) throws IOException {
        return scan(mergedJavaPack, () -> false);
    }

    public static List<ItemsDefinition> scan(File mergedJavaPack,
                                             BooleanSupplier cancellationRequested) throws IOException {
        List<ItemsDefinition> result = new ArrayList<>();
        File assetsDir = new File(mergedJavaPack, "assets");
        if (!assetsDir.isDirectory()) return result;

        File[] namespaceDirs = assetsDir.listFiles(File::isDirectory);
        if (namespaceDirs == null) return result;
        Arrays.sort(namespaceDirs, Comparator.comparing(File::getName));

        int javaOnlySkipped = 0;
        for (File nsDir : namespaceDirs) {
            if (isCancelled(cancellationRequested)) return result;
            String namespace = nsDir.getName();
            File itemsDir = new File(nsDir, "items");
            if (!itemsDir.isDirectory()) continue;
            javaOnlySkipped += scanItemsDir(namespace, itemsDir, "", javaOnlyDeclarations(nsDir),
                    result, cancellationRequested);
        }

        if (isCancelled(cancellationRequested)) return result;
        int modernCount = result.size();
        scanLegacyCustomModelOverrides(assetsDir, result, cancellationRequested);
        if (isCancelled(cancellationRequested)) return result;
        int legacyCount = result.size() - modernCount;

        // Per-mix scanner status — useful when debugging "why isn't my pack converting"
        // but pure noise on a clean run (the per-cycle conversion summary already says
        // how many mappings were emitted). Demoted to debug.
        BedrockLog.debug("[BedrockConverter] Generic scanner: discovered " + result.size()
                + " item definitions (" + modernCount + " modern, "
                + legacyCount + " legacy overrides) across "
                + namespaceDirs.length + " namespace(s); left out " + javaOnlySkipped
                + " Java-only path(s).");

        // Surface unsupported pack layouts on the console (not just debug). Legacy
        // custom_model_data overrides are supported above; this warning is reserved for
        // packs where neither modern definitions nor convertible legacy overrides exist,
        // and not to items their producer declared Java-only.
        if (result.isEmpty() && javaOnlySkipped == 0 && looksLikeCustomPack(assetsDir, namespaceDirs)) {
            BedrockLog.warn("[BedrockConverter] This resource pack contains custom models/textures but NO "
                    + "convertible item definitions were found. It is almost certainly in a legacy/unsupported "
                    + "format (e.g. an old ItemsAdder pack predating Minecraft 1.21.4). RSPM can only convert the "
                    + "1.21.4+ custom item system, so these models will be INVISIBLE on Bedrock (Geyser/Floodgate). "
                    + "Update/re-export the pack to the 1.21.4+ item format.");
        }
        return result;
    }

    /** @return how many files and folders a Java-only declaration left out */
    private static int scanItemsDir(String namespace, File dir, String relPath, Set<String> javaOnly,
                                    List<ItemsDefinition> out,
                                    BooleanSupplier cancellationRequested) throws IOException {
        File[] entries = dir.listFiles();
        if (entries == null) return 0;
        Arrays.sort(entries, Comparator.comparing(File::getName));
        int skipped = 0;
        for (File entry : entries) {
            if (isCancelled(cancellationRequested)) return skipped;
            if (entry.isDirectory()) {
                String childRel = relPath.isEmpty() ? entry.getName() : relPath + "/" + entry.getName();
                if (javaOnly.contains(childRel)) {
                    skipped++;
                    continue;
                }
                skipped += scanItemsDir(namespace, entry, childRel, javaOnly, out, cancellationRequested);
            } else if (entry.isFile() && entry.getName().endsWith(".json")) {
                String stem = entry.getName().substring(0, entry.getName().length() - ".json".length());
                String fullRel = relPath.isEmpty() ? stem : relPath + "/" + stem;
                if (javaOnly.contains(fullRel)) {
                    skipped++;
                    continue;
                }
                try (FileReader reader = new FileReader(entry, StandardCharsets.UTF_8)) {
                    JsonObject root = JsonParser.parseReader(reader).getAsJsonObject();
                    out.add(new ItemsDefinition(namespace, fullRel, entry, root));
                } catch (Exception e) {
                    // Java players lose this one item, so Bedrock players must not lose every other one.
                    BedrockLog.warn("[BedrockConverter] Left out " + entry.getPath()
                            + ", which is not a readable items definition: " + e.getMessage());
                }
            }
        }
        return skipped;
    }

    /** The {@code <path>} of every {@link #JAVA_ONLY_DIR} declaration in a namespace. */
    private static Set<String> javaOnlyDeclarations(File namespaceDir) {
        Set<String> declared = new HashSet<>();
        collectJavaOnlyDeclarations(new File(namespaceDir, JAVA_ONLY_DIR), "", declared);
        return declared;
    }

    private static void collectJavaOnlyDeclarations(File dir, String relPath, Set<String> out) {
        File[] entries = dir.listFiles();
        if (entries == null) return;
        for (File entry : entries) {
            String name = entry.getName();
            if (entry.isDirectory()) {
                collectJavaOnlyDeclarations(entry, relPath.isEmpty() ? name : relPath + "/" + name, out);
            } else if (entry.isFile() && name.endsWith(".json")) {
                String stem = name.substring(0, name.length() - ".json".length());
                out.add(relPath.isEmpty() ? stem : relPath + "/" + stem);
            }
        }
    }

    /**
     * ItemsAdder and older packs can still expose custom items through legacy
     * {@code assets/minecraft/models/item/<base>.json} overrides. Those files declare
     * both the Java base item and the custom model data threshold, so synthesize a
     * range_dispatch-shaped tree for the normal asset converter while preserving the
     * original value for Geyser's required {@code type=legacy} mapping.
     */
    private static void scanLegacyCustomModelOverrides(File assetsDir,
                                                       List<ItemsDefinition> out,
                                                       BooleanSupplier cancellationRequested)
            throws IOException {
        File legacyItemsDir = new File(assetsDir, "minecraft/models/item");
        if (!legacyItemsDir.isDirectory()) return;

        File[] files = legacyItemsDir.listFiles((dir, name) -> name.endsWith(".json"));
        if (files == null) return;
        Arrays.sort(files, Comparator.comparing(File::getName));

        for (File file : files) {
            if (isCancelled(cancellationRequested)) return;
            String baseStem = file.getName().substring(0, file.getName().length() - ".json".length());
            if (baseStem.contains("/") || baseStem.contains("\\")) continue;
            String baseItem = "minecraft:" + baseStem;

            try (FileReader reader = new FileReader(file, StandardCharsets.UTF_8)) {
                JsonElement parsed = JsonParser.parseReader(reader);
                if (!parsed.isJsonObject()) continue;
                JsonObject root = parsed.getAsJsonObject();
                if (!root.has("overrides") || !root.get("overrides").isJsonArray()) continue;
                scanLegacyOverridesFile(
                        file,
                        baseItem,
                        root.getAsJsonArray("overrides"),
                        out,
                        cancellationRequested);
            } catch (Exception e) {
                BedrockLog.warn("[BedrockConverter] Left out the custom model data overrides of " + file.getPath()
                        + ", which is not a readable model: " + e.getMessage());
            }
        }
    }

    private static void scanLegacyOverridesFile(File file, String baseItem, JsonArray overrides,
                                                List<ItemsDefinition> out,
                                                BooleanSupplier cancellationRequested) {
        // One number can have several states, such as a bow at rest and drawn. Geyser's legacy mapping knows only
        // the number, so the item is shown at rest: the override without other predicates, else the first.
        Set<Double> atRest = new HashSet<>();
        for (JsonElement element : overrides) {
            if (element.isJsonObject() && element.getAsJsonObject().get("predicate") instanceof JsonObject predicate
                    && predicate.size() == 1 && isNumericPrimitive(predicate.get("custom_model_data")))
                atRest.add(predicate.get("custom_model_data").getAsDouble());
        }
        Set<Double> withOtherStates = new HashSet<>();
        for (JsonElement overrideElement : overrides) {
            if (isCancelled(cancellationRequested)) return;
            if (!overrideElement.isJsonObject()) continue;
            JsonObject override = overrideElement.getAsJsonObject();
            if (!override.has("model") || !override.get("model").isJsonPrimitive()) continue;
            if (!override.has("predicate") || !override.get("predicate").isJsonObject()) continue;

            JsonElement customModelData = override.getAsJsonObject("predicate").get("custom_model_data");
            if (!isNumericPrimitive(customModelData)) continue;
            if (override.getAsJsonObject("predicate").size() > 1 && (atRest.contains(customModelData.getAsDouble())
                    || !withOtherStates.add(customModelData.getAsDouble()))) continue;

            String modelRef = normalizeReference(override.get("model").getAsString());
            ItemsDefinition def = synthesizeLegacyDefinition(file, baseItem, modelRef, customModelData);
            if (def != null) out.add(def);
        }
    }

    private static ItemsDefinition synthesizeLegacyDefinition(File file, String baseItem,
                                                              String modelRef, JsonElement customModelData) {
        int colon = modelRef.indexOf(':');
        String namespace = colon > 0 ? modelRef.substring(0, colon) : "minecraft";
        String itemsRelPath = colon > 0 ? modelRef.substring(colon + 1) : modelRef;
        if (itemsRelPath.isBlank()) return null;

        JsonObject leaf = new JsonObject();
        leaf.addProperty("type", "minecraft:model");
        leaf.addProperty("model", modelRef);

        JsonObject entry = new JsonObject();
        entry.add("threshold", customModelData.deepCopy());
        entry.add("model", leaf);

        JsonArray entries = new JsonArray();
        entries.add(entry);

        JsonObject dispatch = new JsonObject();
        dispatch.addProperty("type", "minecraft:range_dispatch");
        dispatch.addProperty("property", "minecraft:custom_model_data");
        dispatch.addProperty("scale", 1.0);
        dispatch.add("entries", entries);

        JsonObject root = new JsonObject();
        root.add("model", dispatch);
        return ItemsDefinition.legacyCustomModelData(namespace, itemsRelPath, file, root,
                baseItem, customModelData.getAsBigDecimal());
    }

    /**
     * Heuristic: does this pack look like it was meant to define custom items, even though the
     * scanner extracted zero convertible definitions? Used to distinguish "legacy/unsupported pack"
     * (worth a loud warning) from "pack with no custom items at all" (silent). Evidence is any
     * non-vanilla namespace carrying models/textures, or leftover minecraft/models/item overrides
     * that didn't yield a custom_model_data definition (e.g. damage/pulling-only legacy weapons).
     */
    private static boolean looksLikeCustomPack(File assetsDir, File[] namespaceDirs) {
        for (File nsDir : namespaceDirs) {
            String ns = nsDir.getName();
            if (ns.equals("minecraft") || ns.equals("realms")) continue;
            if (hasAnyFile(new File(nsDir, "models")) || hasAnyFile(new File(nsDir, "textures"))) return true;
        }
        File legacyItemsDir = new File(assetsDir, "minecraft/models/item");
        File[] legacy = legacyItemsDir.listFiles((dir, name) -> name.endsWith(".json"));
        return legacy != null && legacy.length > 0;
    }

    /** True if the directory exists and contains at least one regular file (recursively). */
    private static boolean hasAnyFile(File dir) {
        if (!dir.isDirectory()) return false;
        File[] entries = dir.listFiles();
        if (entries == null) return false;
        for (File entry : entries) {
            if (entry.isFile()) return true;
            if (entry.isDirectory() && hasAnyFile(entry)) return true;
        }
        return false;
    }

    private static boolean isNumericPrimitive(JsonElement element) {
        return element != null
                && element.isJsonPrimitive()
                && element.getAsJsonPrimitive().isNumber();
    }

    private static String normalizeReference(String reference) {
        return reference.contains(":") ? reference : "minecraft:" + reference;
    }

    private static boolean isCancelled(BooleanSupplier cancellationRequested) {
        return Cancellation.isCancelled(cancellationRequested);
    }
}
