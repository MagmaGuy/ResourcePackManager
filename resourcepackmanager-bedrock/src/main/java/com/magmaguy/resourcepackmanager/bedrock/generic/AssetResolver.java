package com.magmaguy.resourcepackmanager.bedrock.generic;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.magmaguy.resourcepackmanager.bedrock.BedrockLog;

import java.io.File;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Reads and caches Java resource-pack assets — items definitions, models (with parent chain),
 * and equipment files — from the merged Java pack. One instance per conversion run.
 *
 * <p>Parent-chain merge rules: child overrides parent's keys; {@code textures} and {@code display}
 * are merged per-slot (shallow); {@code elements} replaces the parent's array entirely; chain
 * capped at {@link #MAX_PARENT_DEPTH} (per Option J plan, Phase 9 hardening).
 *
 * <p>Flat-builtin and handheld detection mirrors Rainbow's
 * {@code BedrockGeometryContext.java:22-24, 40}.
 */
public final class AssetResolver {

    private static final int MAX_PARENT_DEPTH = 10;
    private static final int MAX_MODEL_CACHE_ENTRIES = 64;
    private static final int MAX_EQUIPMENT_CACHE_ENTRIES = 32;
    private static final Set<String> FLAT_BUILTIN_ROOTS = Set.of(
            "minecraft:item/generated",
            "minecraft:builtin/generated"
    );
    private static final Set<String> HANDHELD_PARENTS = Set.of(
            "minecraft:item/handheld",
            "minecraft:item/handheld_rod",
            "minecraft:item/handheld_mace"
    );

    private final File mergedJavaPack;
    // A large merged pack can contain thousands of complex Blockbench models.
    // Keeping every parsed source and merged parent tree alive until the end of
    // conversion can exhaust a modest server heap. These access-ordered caches
    // retain hot parent/model reuse without making memory scale with pack size.
    private final Map<String, Optional<JsonObject>> rawModelCache =
            boundedCache(MAX_MODEL_CACHE_ENTRIES);
    private final Map<String, Optional<ResolvedModel>> resolvedModelCache =
            boundedCache(MAX_MODEL_CACHE_ENTRIES);
    private final Map<String, Optional<JsonObject>> equipmentCache =
            boundedCache(MAX_EQUIPMENT_CACHE_ENTRIES);
    // Lazily built on first model resolution (lazy so a pack with no convertible
    // models never pays the pack-walk cost). Maps atlas sprite names back to real
    // texture resources — see AtlasSpriteIndex.
    private AtlasSpriteIndex atlasSpriteIndex;

    public AssetResolver(File mergedJavaPack) {
        this.mergedJavaPack = mergedJavaPack;
    }

    private static <K, V> Map<K, V> boundedCache(int maximumEntries) {
        return new LinkedHashMap<>(maximumEntries + 1, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > maximumEntries;
            }
        };
    }

    private AtlasSpriteIndex atlasSprites() {
        if (atlasSpriteIndex == null) {
            atlasSpriteIndex = AtlasSpriteIndex.build(mergedJavaPack);
        }
        return atlasSpriteIndex;
    }

    public Optional<JsonObject> getRawModel(String modelRef) {
        return rawModelCache.computeIfAbsent(modelRef, this::loadRawModel);
    }

    public Optional<ResolvedModel> resolveModel(String modelRef) {
        return resolvedModelCache.computeIfAbsent(modelRef, this::resolveModelImpl);
    }

    public Optional<JsonObject> getEquipment(String equipmentRef) {
        return equipmentCache.computeIfAbsent(equipmentRef, this::loadEquipment);
    }

    private Optional<JsonObject> loadRawModel(String modelRef) {
        return loadJsonAt(referenceToPath(modelRef, "models"));
    }

    private Optional<JsonObject> loadEquipment(String equipmentRef) {
        return loadJsonAt(referenceToPath(equipmentRef, "equipment"));
    }

    /** Converts {@code "ns:path"} (or just {@code "path"}) into {@code assets/ns/<kind>/path.json}. */
    private File referenceToPath(String reference, String kind) {
        String namespace;
        String path;
        int colon = reference.indexOf(':');
        if (colon >= 0) {
            namespace = reference.substring(0, colon);
            path = reference.substring(colon + 1);
        } else {
            namespace = "minecraft";
            path = reference;
        }
        return new File(mergedJavaPack, "assets/" + namespace + "/" + kind + "/" + path + ".json");
    }

    private Optional<JsonObject> loadJsonAt(File file) {
        if (!file.isFile()) return Optional.empty();
        try (FileReader reader = new FileReader(file, StandardCharsets.UTF_8)) {
            JsonElement parsed = JsonParser.parseReader(reader);
            if (!parsed.isJsonObject()) return Optional.empty();
            return Optional.of(parsed.getAsJsonObject());
        } catch (Exception e) {
            BedrockLog.warn("[BedrockConverter] Failed to parse JSON " + file.getPath() + ": " + e.getMessage());
            return Optional.empty();
        }
    }

    private Optional<ResolvedModel> resolveModelImpl(String modelRef) {
        // Walk the parent chain, collecting every visited ref (for cycle detection + handheld scan).
        Set<String> chain = new LinkedHashSet<>();
        JsonObject merged = new JsonObject();
        String currentRef = modelRef;
        String rootParent = null;
        boolean handheld = false;
        int depth = 0;

        while (currentRef != null) {
            if (depth++ >= MAX_PARENT_DEPTH) {
                BedrockLog.warn("[BedrockConverter] Parent chain exceeded MAX_PARENT_DEPTH (" + MAX_PARENT_DEPTH
                        + ") starting from " + modelRef + "; stopping");
                break;
            }
            if (!chain.add(currentRef)) {
                BedrockLog.warn("[BedrockConverter] Parent chain cycle detected starting from "
                        + modelRef + " (loop on " + currentRef + "); stopping");
                break;
            }
            if (HANDHELD_PARENTS.contains(currentRef)) handheld = true;

            Optional<JsonObject> nodeOpt = getRawModel(currentRef);
            if (nodeOpt.isEmpty()) {
                if (currentRef.equals(modelRef)) {
                    BedrockLog.debug("[BedrockConverter] Missing model " + modelRef + "; skipping");
                    return Optional.empty();
                }
                // Treat the missing reference as the root parent — typical for vanilla parents
                // we don't ship (item/generated, item/handheld, etc.).
                rootParent = currentRef;
                break;
            }
            JsonObject node = nodeOpt.get();
            mergeParentIntoChild(node, merged);

            String parent = node.has("parent") && node.get("parent").isJsonPrimitive()
                    ? node.get("parent").getAsString() : null;
            if (parent == null) {
                // No further parent — current ref is itself the root.
                rootParent = currentRef;
                break;
            }
            // Normalise (default namespace = minecraft)
            if (!parent.contains(":")) parent = "minecraft:" + parent;
            currentRef = parent;
        }

        // Rewrite atlas-sprite texture refs (e.g. ItemsAdder's "ia:627") back to their
        // real texture resource BEFORE any consumer reads the textures block. Done once
        // here so the stitcher, flat-icon emitter, icon renderer, and geometry converter
        // all see resolvable refs.
        resolveTextureAliases(merged);
        rewriteAtlasSpriteTextures(merged);

        boolean flatBuiltin = rootParent != null && FLAT_BUILTIN_ROOTS.contains(rootParent);
        return Optional.of(new ResolvedModel(modelRef, rootParent, merged, flatBuiltin, handheld));
    }

    /**
     * Rewrites any atlas-sprite texture refs in the merged model back to the real
     * texture resource they alias (e.g. {@code "ia:627" -> "inkless:vanillasets/cake_sword"}).
     * No-op for packs that declare no atlas sprite remaps. See {@link AtlasSpriteIndex}.
     */
    private static void resolveTextureAliases(JsonObject merged) {
        if (!merged.has("textures") || !merged.get("textures").isJsonObject()) return;
        JsonObject original = merged.getAsJsonObject("textures");
        JsonObject resolved = new JsonObject();
        for (Map.Entry<String, JsonElement> entry : original.entrySet()) {
            JsonElement value = sprite(entry.getValue());
            Set<String> visited = new java.util.HashSet<>();
            while (value != null && value.isJsonPrimitive() && value.getAsString().startsWith("#")) {
                String alias = value.getAsString();
                if (!visited.add(alias)) {
                    value = null;
                    break;
                }
                value = sprite(original.get(alias.substring(1)));
                if (value == null) value = sprite(original.get(alias));
            }
            if (value != null && value.isJsonPrimitive()) resolved.add(entry.getKey(), value);
        }
        merged.add("textures", resolved);
    }

    /** The texture an entry names. Clients since 26.1 also read {@code {"sprite": "...", "force_translucent": true}}. */
    private static JsonElement sprite(JsonElement entry) {
        return entry != null && entry.isJsonObject() ? entry.getAsJsonObject().get("sprite") : entry;
    }

    private void rewriteAtlasSpriteTextures(JsonObject merged) {
        if (merged == null || !merged.has("textures") || !merged.get("textures").isJsonObject()) return;
        AtlasSpriteIndex sprites = atlasSprites();
        if (sprites.isEmpty()) return;
        JsonObject textures = merged.getAsJsonObject("textures");
        // Collect first, then apply: avoids mutating the JsonObject mid-iteration.
        Map<String, String> updates = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : textures.entrySet()) {
            if (!entry.getValue().isJsonPrimitive()) continue;
            String value = entry.getValue().getAsString();
            String resolved = sprites.resolve(value);
            if (resolved != null && !resolved.equals(value)) {
                updates.put(entry.getKey(), resolved);
            }
        }
        for (Map.Entry<String, String> update : updates.entrySet()) {
            textures.addProperty(update.getKey(), update.getValue());
        }
    }

    /**
     * Merges {@code parent}'s keys INTO {@code child}: child takes precedence. {@code textures}
     * and {@code display} merge per-slot key (shallow); {@code elements} and other keys only fill
     * if the child doesn't already have them (i.e. child wins entirely).
     */
    private void mergeParentIntoChild(JsonObject parent, JsonObject child) {
        for (Map.Entry<String, JsonElement> entry : parent.entrySet()) {
            String key = entry.getKey();
            if (key.equals("parent")) continue;
            if (!child.has(key)) {
                child.add(key, deepCopy(entry.getValue()));
                continue;
            }
            // Child already has the key — for textures/display we shallow-merge slot keys
            // the child hasn't defined; for everything else (elements, gui_light, ...) child wins.
            if ((key.equals("textures") || key.equals("display"))
                    && child.get(key).isJsonObject()
                    && entry.getValue().isJsonObject()) {
                JsonObject childObj = child.getAsJsonObject(key);
                JsonObject parentObj = entry.getValue().getAsJsonObject();
                for (Map.Entry<String, JsonElement> p : parentObj.entrySet()) {
                    if (!childObj.has(p.getKey())) {
                        childObj.add(p.getKey(), deepCopy(p.getValue()));
                    }
                }
            }
        }
    }

    private static JsonElement deepCopy(JsonElement e) {
        if (e.isJsonObject()) {
            JsonObject copy = new JsonObject();
            for (Map.Entry<String, JsonElement> entry : e.getAsJsonObject().entrySet()) {
                copy.add(entry.getKey(), deepCopy(entry.getValue()));
            }
            return copy;
        } else if (e.isJsonArray()) {
            JsonArray copy = new JsonArray();
            for (JsonElement el : e.getAsJsonArray()) copy.add(deepCopy(el));
            return copy;
        }
        return e; // primitives & nulls are immutable
    }
}
