package com.magmaguy.resourcepackmanager.mixer.optimize;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds byte-identical textures that several models each carry a copy of, and plans how to publish one: which
 * copies to leave out, and the models and atlases rewritten to name the copy that stays. Model packs often ship a
 * shared skin once per model; every copy is downloaded and stitched into the client's atlas separately.
 *
 * <p>It is deliberately narrow. A copy is only dropped when every mention of it in the pack is one this class can
 * rewrite: a model's {@code textures} entry, or a plain {@code single} source of an atlas. A copy that any other
 * file names, that no model names, that is animated, that sits in the {@code minecraft} namespace or in a folder
 * the client reads by convention, stays exactly where it is.</p>
 *
 * <p>Atlases get the same care, since a model's textures must be in the atlas it draws from. A copy must be listed
 * by name in some atlas, so that listing can be pointed at the texture that stays. A folder scan that would have
 * picked up the copy must also pick up the texture that stays. And an atlas source of a kind not handled here stops
 * the whole step.</p>
 *
 * <p>A name the copy and the texture that stays both answer to must mean that texture in every atlas. A source can
 * serve one texture under another's name: a {@code single} source with a {@code sprite}, or a folder scan whose
 * prefix is not its folder. Such a source ties two names together: the one it gives out, which sharing could point
 * at other pixels, and the texture it reads, whose removal would take the given name away. When a group holds either
 * end of such a tie, the whole group stays as it is. Folder scans read overlays too, so textures only an overlay
 * holds count.</p>
 */
public final class DuplicateTextures {
    /**
     * Whether the published Java pack shares duplicate textures. Off: the plan below puts one texture's name in the
     * place of another's in models and atlases, and equal bytes do not make two names interchangeable. A name also
     * decides which atlases a sprite is in (an item model whose layers end up in two atlases does not bake), a file
     * can be in the pack under a name the client rejects, and special item renderers, registries and the server
     * can name a texture without any file in the pack saying so. An independent review kept finding such cases.
     * The step is to come back narrower: only for textures a known producer owns, such as FreeMinecraftModels'
     * entity skins, and by pointing the copy's {@code single} source at the kept file under the copy's own sprite
     * name, so that no model and no sprite name changes.
     */
    public static final boolean ENABLED = false;

    private static final Pattern TEXTURE = Pattern.compile("assets/([^/]+)/textures/(.+)\\.png");
    private static final Pattern MODEL = Pattern.compile("(?:[^/]+/)?assets/[^/]+/models/.+\\.json");
    private static final Pattern ATLAS = Pattern.compile("(?:[^/]+/)?assets/[^/]+/atlases/[^/]+\\.json");
    private static final Pattern TOKEN = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    /** Folders whose textures the client finds by name through registries or code, not through models. */
    private static final List<String> BY_CONVENTION = List.of("entity/equipment/", "trims/", "particle/", "painting/",
            "gui/", "mob_effect/", "map/", "font/", "colormap/", "environment/", "misc/");
    /**
     * Folders every client stitches into an atlas by itself, whatever the pack's own atlases say: the folder scans
     * of the game's built-in atlases. A copy in one of them needs no listing, so a texture outside it cannot stand
     * in for it on clients that do not load an overlay's atlas.
     */
    private static final List<String> CLIENT_SCANNED_FOLDERS = List.of("block/", "item/", "entity/conduit/",
            "entity/banner/", "entity/bed/", "entity/chest/", "entity/decorated_pot/", "entity/shield/",
            "entity/shulker/", "entity/signs/");
    private static final Set<String> TEXT_FILES = Set.of("json", "mcmeta", "properties", "fsh", "vsh", "glsl", "txt",
            "lang", "yml", "yaml", "toml", "cfg", "jem", "jpm");
    private static final Set<String> JSON_FILES = Set.of("json", "mcmeta", "jem", "jpm");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private DuplicateTextures() {
    }

    /** Largest single file read whole while planning. */
    static final long MAX_FILE_BYTES = 8L * 1024 * 1024;
    /** Most text held at once, as the models and atlases that name a copy. */
    static final long MAX_RETAINED_BYTES = 32L * 1024 * 1024;

    /** Reads one pack file by its entry name. */
    public interface Reader {
        byte[] read(String entryName) throws IOException;

        /** The file as a stream; textures are only ever digested this way. */
        default InputStream open(String entryName) throws IOException {
            return new ByteArrayInputStream(read(entryName));
        }

        /** The file's size in bytes, or -1 when it is not known without reading it. */
        default long size(String entryName) throws IOException {
            return -1;
        }
    }

    /**
     * @param removed   entries to leave out of the archive
     * @param rewritten new content for entries that named a removed texture, by entry name
     */
    public record Plan(Set<String> removed, Map<String, byte[]> rewritten) {
        static final Plan NOTHING = new Plan(Set.of(), Map.of());
    }

    public static Plan plan(Collection<String> entryNames, Reader reader) throws IOException {
        return plan(entryNames, reader, MAX_FILE_BYTES, MAX_RETAINED_BYTES);
    }

    static Plan plan(Collection<String> entryNames, Reader reader, long maxFileBytes, long maxRetainedBytes)
            throws IOException {
        Set<String> names = new TreeSet<>(entryNames);

        // An overlay holding a texture or its metadata changes it for some clients. Sharing it with another texture
        // would carry that change over to the other one's models, so neither end of such a pair is touched.
        Set<String> overlaid = new HashSet<>();
        for (String name : names) {
            int assets = name.indexOf("/assets/");
            if (assets <= 0) continue;
            String inOverlay = name.substring(assets + 1);
            if (inOverlay.endsWith(".png.mcmeta")) inOverlay = inOverlay.substring(0, inOverlay.length() - 7);
            Matcher texture = TEXTURE.matcher(inOverlay);
            if (texture.matches()) overlaid.add(texture.group(1) + ":" + texture.group(2));
        }

        // 1. Candidate textures, grouped by content. Names are sorted, so the first of a group is the one kept.
        Map<String, List<String>> idsByContent = new LinkedHashMap<>();
        Map<String, String> entryById = new HashMap<>();
        List<String> textureIds = new ArrayList<>();
        for (String name : names) {
            Matcher texture = TEXTURE.matcher(name);
            if (texture.matches()) textureIds.add(texture.group(1) + ":" + texture.group(2));
            if (!texture.matches() || texture.group(1).equals("minecraft")) continue;
            String path = texture.group(2);
            if (names.contains(name + ".mcmeta") || BY_CONVENTION.stream().anyMatch(path::startsWith)) continue;
            String id = texture.group(1) + ":" + path;
            entryById.put(id, name);
            idsByContent.computeIfAbsent(sha256(reader, name), ignored -> new ArrayList<>()).add(id);
        }
        Map<String, String> keptByCopy = new HashMap<>();
        for (List<String> group : idsByContent.values()) {
            if (group.stream().anyMatch(overlaid::contains)) continue;
            for (int i = 1; i < group.size(); i++) keptByCopy.put(group.get(i), group.get(0));
        }
        if (keptByCopy.isEmpty()) return Plan.NOTHING;
        Set<String> kept = new HashSet<>();

        // 2. What the atlases do. An unknown kind of source ends the step; folder scans and listings are noted.
        Set<String> listedByName = new HashSet<>();
        List<String> scannedFolders = new ArrayList<>(CLIENT_SCANNED_FOLDERS);
        // Sprite names some source gives to a texture other than the one of that name, and the textures such a
        // source reads. A folder scan reads every texture in its folder, the ones only an overlay holds included.
        Set<String> servedAsAnother = new HashSet<>();
        Set<String> servedUnderAnotherName = new HashSet<>();
        Set<String> everyTextureId = new TreeSet<>(textureIds);
        everyTextureId.addAll(overlaid);
        for (String name : names) {
            if (!ATLAS.matcher(name).matches()) continue;
            byte[] content = readBounded(reader, name, maxFileBytes);
            if (content == null) return Plan.NOTHING;
            JsonObject atlas = object(new String(content, StandardCharsets.UTF_8));
            if (atlas == null) return Plan.NOTHING;
            for (JsonObject source : sources(atlas)) {
                String type = string(source.get("type"));
                if (type == null) return Plan.NOTHING;
                if (type.startsWith("minecraft:")) type = type.substring(10);
                if (type.equals("single")) {
                    if (isPlainSingle(source)) listedByName.add(source.get("resource").getAsString());
                    else if (string(source.get("sprite")) != null) {
                        servedAsAnother.add(withNamespace(string(source.get("sprite"))));
                        if (string(source.get("resource")) != null)
                            servedUnderAnotherName.add(withNamespace(string(source.get("resource"))));
                    }
                } else if (type.equals("directory") && string(source.get("source")) != null) {
                    String folder = string(source.get("source")) + "/";
                    scannedFolders.add(folder);
                    String prefix = string(source.get("prefix"));
                    if (prefix == null) prefix = "";
                    if (!prefix.equals(folder)) {
                        for (String id : everyTextureId) {
                            int colon = id.indexOf(':');
                            if (!id.startsWith(folder, colon + 1)) continue;
                            String sprite = id.substring(0, colon + 1) + prefix + id.substring(colon + 1 + folder.length());
                            if (sprite.equals(id)) continue;
                            servedAsAnother.add(sprite);
                            servedUnderAnotherName.add(id);
                        }
                    }
                } else {
                    return Plan.NOTHING;
                }
            }
        }
        for (Map.Entry<String, String> copy : keptByCopy.entrySet()) {
            String copyPath = copy.getKey().substring(copy.getKey().indexOf(':') + 1);
            String keptPath = copy.getValue().substring(copy.getValue().indexOf(':') + 1);
            boolean scanWouldLoseIt = scannedFolders.stream()
                    .anyMatch(folder -> copyPath.startsWith(folder) && !keptPath.startsWith(folder));
            if (!listedByName.contains(copy.getKey()) || scanWouldLoseIt) kept.add(copy.getKey());
        }
        Set<String> aliasedGroups = new HashSet<>();
        for (Map.Entry<String, String> copy : keptByCopy.entrySet()) {
            if (servedAsAnother.contains(copy.getKey()) || servedAsAnother.contains(copy.getValue())
                    || servedUnderAnotherName.contains(copy.getKey()) || servedUnderAnotherName.contains(copy.getValue()))
                aliasedGroups.add(copy.getValue());
        }
        keptByCopy.values().removeIf(aliasedGroups::contains);
        if (keptByCopy.isEmpty()) return Plan.NOTHING;

        // 3. Every mention of a copy, anywhere in the pack. One this class cannot rewrite keeps the copy.
        Set<String> namedByAModel = new HashSet<>();
        Map<String, JsonObject> parsed = new TreeMap<>();
        long retained = 0;
        for (String name : names) {
            String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            if (!TEXT_FILES.contains(extension)) continue;
            byte[] content = readBounded(reader, name, maxFileBytes);
            if (content == null) return Plan.NOTHING;
            String text = new String(content, StandardCharsets.UTF_8);
            Set<String> mentioned = mentions(text, keptByCopy.keySet());
            if (JSON_FILES.contains(extension)) {
                // The client reads JSON strings decoded, so "a\/b" and "a/b" name a/b just as plainly.
                JsonElement document = element(text);
                if (document != null) {
                    for (String string : strings(document)) mentioned.addAll(mentions(string, keptByCopy.keySet()));
                } else if (text.indexOf('\\') >= 0) {
                    return Plan.NOTHING;
                }
            }
            if (mentioned.isEmpty()) continue;
            boolean model = MODEL.matcher(name).matches();
            JsonObject json = model || ATLAS.matcher(name).matches() ? object(text) : null;
            if (json == null) {
                kept.addAll(mentioned);
                continue;
            }
            retained += content.length;
            if (retained > maxRetainedBytes) return Plan.NOTHING;
            Set<String> rewritable = model ? modelTextures(json) : plainAtlasSources(json);
            for (String id : mentioned) {
                if (!rewritable.contains(id) || occurrences(json, id) != countIn(json, id, model)) kept.add(id);
                else if (model) namedByAModel.add(id);
            }
            parsed.put(name, json);
        }
        keptByCopy.keySet().removeIf(id -> kept.contains(id) || !namedByAModel.contains(id));
        if (keptByCopy.isEmpty()) return Plan.NOTHING;

        // 4. The plan: copies out, and each file that named one rewritten to the texture that stays.
        Set<String> removed = new TreeSet<>();
        for (String id : keptByCopy.keySet()) removed.add(entryById.get(id));
        Map<String, byte[]> rewritten = new TreeMap<>();
        for (Map.Entry<String, JsonObject> file : parsed.entrySet()) {
            JsonObject json = file.getValue();
            boolean changed = MODEL.matcher(file.getKey()).matches()
                    ? rewriteModel(json, keptByCopy) : rewriteAtlas(json, keptByCopy);
            if (changed) rewritten.put(file.getKey(), GSON.toJson(json).getBytes(StandardCharsets.UTF_8));
        }
        return new Plan(removed, rewritten);
    }

    /** The copies whose id appears in the text, with or without the {@code textures/} folder and {@code .png}. */
    private static Set<String> mentions(String text, Set<String> copies) {
        Set<String> found = new HashSet<>();
        Matcher token = TOKEN.matcher(text);
        while (token.find()) {
            String id = token.group();
            if (id.endsWith(".png")) id = id.substring(0, id.length() - 4);
            if (copies.contains(id)) found.add(id);
            int colon = id.indexOf(':');
            if (id.startsWith("textures/", colon + 1)) {
                String bare = id.substring(0, colon + 1) + id.substring(colon + 10);
                if (copies.contains(bare)) found.add(bare);
            }
        }
        return found;
    }

    private static JsonObject object(String text) {
        JsonElement element = element(text);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static JsonElement element(String text) {
        try {
            return JsonParser.parseString(text);
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    /** Every string of the document, member names included, as the client decodes them. */
    private static List<String> strings(JsonElement element) {
        List<String> found = new ArrayList<>();
        List<JsonElement> open = new ArrayList<>();
        open.add(element);
        while (!open.isEmpty()) {
            JsonElement next = open.remove(open.size() - 1);
            if (next.isJsonPrimitive()) {
                if (next.getAsJsonPrimitive().isString()) found.add(next.getAsString());
            } else if (next.isJsonArray()) {
                for (JsonElement child : next.getAsJsonArray()) open.add(child);
            } else if (next.isJsonObject()) {
                for (Map.Entry<String, JsonElement> member : next.getAsJsonObject().entrySet()) {
                    found.add(member.getKey());
                    open.add(member.getValue());
                }
            }
        }
        return found;
    }

    /** The whole file, or null when it is larger than this step reads into memory. */
    private static byte[] readBounded(Reader reader, String name, long maxFileBytes) throws IOException {
        long size = reader.size(name);
        if (size > maxFileBytes) return null;
        byte[] content = reader.read(name);
        return content == null || content.length > maxFileBytes ? null : content;
    }

    private static Set<String> modelTextures(JsonObject model) {
        Set<String> ids = new HashSet<>();
        JsonElement textures = model.get("textures");
        if (textures != null && textures.isJsonObject()) {
            for (JsonElement value : textures.getAsJsonObject().asMap().values()) {
                if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) ids.add(value.getAsString());
            }
        }
        return ids;
    }

    /** Resources of {@code single} sources that are served under their own name. */
    private static Set<String> plainAtlasSources(JsonObject atlas) {
        Set<String> ids = new HashSet<>();
        for (JsonObject source : sources(atlas)) {
            if (isPlainSingle(source)) ids.add(source.get("resource").getAsString());
        }
        return ids;
    }

    private static List<JsonObject> sources(JsonObject atlas) {
        List<JsonObject> sources = new ArrayList<>();
        JsonElement array = atlas.get("sources");
        if (array != null && array.isJsonArray()) {
            for (JsonElement element : array.getAsJsonArray()) {
                if (element.isJsonObject()) sources.add(element.getAsJsonObject());
            }
        }
        return sources;
    }

    private static boolean isPlainSingle(JsonObject source) {
        String type = string(source.get("type"));
        String resource = string(source.get("resource"));
        if (resource == null || !("single".equals(type) || "minecraft:single".equals(type))) return false;
        String sprite = string(source.get("sprite"));
        return sprite == null || sprite.equals(resource);
    }

    /** A resource location as the client reads it: without a namespace it is {@code minecraft}'s. */
    private static String withNamespace(String id) {
        return id.indexOf(':') < 0 ? "minecraft:" + id : id;
    }

    private static String string(JsonElement element) {
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
                ? element.getAsString() : null;
    }

    /** How often the id appears as, or inside, any string of the document. */
    private static int occurrences(JsonElement element, String id) {
        if (element.isJsonPrimitive()) {
            return element.getAsJsonPrimitive().isString() && element.getAsString().contains(id) ? 1 : 0;
        }
        int count = 0;
        if (element.isJsonArray()) {
            for (JsonElement child : element.getAsJsonArray()) count += occurrences(child, id);
        } else if (element.isJsonObject()) {
            for (Map.Entry<String, JsonElement> member : element.getAsJsonObject().entrySet()) {
                if (member.getKey().contains(id)) count++;
                count += occurrences(member.getValue(), id);
            }
        }
        return count;
    }

    /** How often the id appears in the places that get rewritten. Any other appearance keeps the copy. */
    private static int countIn(JsonObject json, String id, boolean model) {
        int count = 0;
        if (model) {
            JsonElement textures = json.get("textures");
            if (textures != null && textures.isJsonObject()) {
                for (JsonElement value : textures.getAsJsonObject().asMap().values()) {
                    if (id.equals(string(value))) count++;
                }
            }
        } else {
            for (JsonObject source : sources(json)) {
                if (!isPlainSingle(source) || !id.equals(string(source.get("resource")))) continue;
                count += source.has("sprite") ? 2 : 1;
            }
        }
        return count;
    }

    private static boolean rewriteModel(JsonObject model, Map<String, String> keptByCopy) {
        boolean changed = false;
        JsonElement textures = model.get("textures");
        if (textures == null || !textures.isJsonObject()) return false;
        for (Map.Entry<String, JsonElement> texture : textures.getAsJsonObject().entrySet()) {
            String keep = keptByCopy.get(string(texture.getValue()));
            if (keep == null) continue;
            texture.setValue(GSON.toJsonTree(keep));
            changed = true;
        }
        return changed;
    }

    /**
     * Points the listings of removed copies at the texture that stays, and lists that texture once. Every other
     * source stays as it is and where it is: the client takes the last source that names a sprite, so the order
     * and the repeats of sources this step has nothing to do with are part of what the atlas means.
     */
    private static boolean rewriteAtlas(JsonObject atlas, Map<String, String> keptByCopy) {
        JsonElement array = atlas.get("sources");
        if (array == null || !array.isJsonArray()) return false;
        boolean changed = false;
        Set<String> shared = new HashSet<>(keptByCopy.values());
        Set<String> listed = new HashSet<>();
        JsonArray result = new JsonArray();
        for (JsonElement element : array.getAsJsonArray()) {
            if (element.isJsonObject() && isPlainSingle(element.getAsJsonObject())) {
                JsonObject source = element.getAsJsonObject();
                String keep = keptByCopy.get(source.get("resource").getAsString());
                if (keep != null) {
                    source.addProperty("resource", keep);
                    if (source.has("sprite")) source.addProperty("sprite", keep);
                    changed = true;
                }
                // The kept texture of a shared group is listed once, where it or its first copy stood.
                String resource = source.get("resource").getAsString();
                if (shared.contains(resource) && !listed.add(resource)) {
                    changed = true;
                    continue;
                }
            }
            result.add(element);
        }
        if (changed) atlas.add("sources", result);
        return changed;
    }

    private static String sha256(Reader reader, String name) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        try (InputStream in = reader.open(name)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
