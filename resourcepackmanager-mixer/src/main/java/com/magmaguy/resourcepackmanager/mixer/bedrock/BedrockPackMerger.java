package com.magmaguy.resourcepackmanager.mixer.bedrock;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.PackFileIndex;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.ParallelZipWriter;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.ZipUtil;

import java.io.BufferedOutputStream;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.FileVisitResult;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Merges N Bedrock resource pack zips (one per backend in a network) into a single
 * Bedrock pack zip that the proxy can hand to Geyser. Each backend has already run
 * {@code BedrockConversion} locally and produced its own
 * {@code ResourcePackManager_Bedrock.zip}; this merger does a file-level union across
 * all of them, JSON-merges {@code textures/item_texture.json} and
 * {@code sounds/sound_definitions.json}, and regenerates a fresh
 * {@code manifest.json} pinned to a stable proxy-side UUID so Bedrock clients cache the
 * merged pack across re-merges.
 *
 * <p>Conflict policy on plain-file path collisions is <b>last writer wins</b>, mirroring
 * the existing Java-side mixer's higher-priority-pack-wins behaviour. Backends are
 * processed in the order supplied to {@link #merge(List, File, UUID)}, so callers
 * control priority by ordering the input list.
 *
 * <p>The manifest is always regenerated &mdash; never copied from an input &mdash; so the
 * merged pack always carries the proxy's stable UUID instead of any individual backend's
 * per-instance UUID. This matches the documented "Edge case: one input" requirement.
 *
 * <p>Pure JDK + Gson. No Bukkit / Velocity / Geyser API.
 */
public final class BedrockPackMerger {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final String MANIFEST_NAME = "manifest.json";
    private static final String ITEM_TEXTURE_REL = "textures/item_texture.json";
    /** Written into each server's pack by its conversion. */
    private static final String ARTIFACT_SET_REL = "rspm_artifact_set.json";
    private static final String SOUND_DEFINITIONS_REL = "sounds/sound_definitions.json";
    private static final String DEFAULT_SOUND_FORMAT_VERSION = "1.20.20";
    private static final String BEDROCK_PACK_NAME = "ResourcePackManager_Bedrock";
    private static final int GEYSER_PATH_WARNING_LENGTH = 80;
    private static final String ENTITY_TEXTURE_PREFIX = "textures/entity/";
    private static final String ITEM_TEXTURE_PREFIX = "textures/items/";
    private static final String ENTITY_MODEL_PREFIX = "models/entity/";
    /**
     * File name prefix of the files a backend's converter writes all its item geometry
     * ({@code models/entity/rspm_items_<digest>.geo.json}) or all its item animations
     * ({@code animations/rspm_items_<digest>.animation.json}) into when its pack is optimised.
     * Each name carries a digest of the content, so two backends never collide on a path, but they
     * can define the same identifier; {@link #mergeItemDefinitionFiles} makes one file of each
     * kind with every identifier defined once. Only a file with exactly that name, 16 lower-case hex
     * digits, and exactly the converter's document shape is taken apart; anything else under the
     * prefix is another pack's file and is copied like any other.
     */
    public static final String MERGED_ITEM_PREFIX = "rspm_items_";
    private static final String MERGED_GEOMETRY_SUFFIX = ".geo.json";
    private static final String MERGED_ANIMATION_DIR = "animations/";
    private static final String MERGED_ANIMATION_SUFFIX = ".animation.json";
    private static final java.util.regex.Pattern MERGED_ITEM_NAME = java.util.regex.Pattern.compile(
            java.util.regex.Pattern.quote(MERGED_ITEM_PREFIX) + "[0-9a-f]{16}");
    private static final Gson COMPACT_GSON = new GsonBuilder().disableHtmlEscaping().create();

    /**
     * Top-level directories in a Bedrock pack that carry actual convertible content.
     * If a pack has none of these directories, we treat it as empty (manifest-only)
     * and skip it from the merge. Used both as a per-input filter and as a global
     * "all inputs are empty -> emit nothing" trigger.
     */
    private static final String[] REAL_CONTENT_DIRS = {
            "attachables", "animations", "geometries", "models",
            "textures/items", "textures/entity", "render_controllers", "particles",
            "sounds", "ui"
    };

    /** What the servers of the merge that is running define differently. */
    private Conflicts conflicts;
    private final MixerLogger logger;

    public BedrockPackMerger(MixerLogger logger) {
        this.logger = logger;
    }

    /**
     * Merge N Bedrock pack zips into one.
     *
     * @param inputZips             the per-backend Bedrock pack zips, ordered by priority
     *                              (later entries win on plain-file collisions)
     * @param outputZip             where to write the merged zip
     * @param stableMergedPackUuid  the proxy-side stable UUID for the merged pack's
     *                              {@code header.uuid} (so Bedrock clients cache it
     *                              across re-merges). The module UUID is derived
     *                              deterministically from this.
     * @return the merged zip's File on success, {@code null} on failure
     */
    public File merge(List<File> inputZips, File outputZip, UUID stableMergedPackUuid) {
        if (outputZip == null) {
            logger.warn("[BedrockPackMerger] outputZip is null; aborting merge.");
            return null;
        }
        if (stableMergedPackUuid == null) {
            logger.warn("[BedrockPackMerger] stableMergedPackUuid is null; aborting merge.");
            return null;
        }

        List<File> inputs = inputZips == null ? Collections.emptyList() : inputZips;
        conflicts = new Conflicts(inputs);

        // 1. Allocate scratch directories. We unzip each input under a per-index folder
        //    next to the output zip so cleanup is straightforward and we never clobber
        //    the merged staging dir.
        File parent = outputZip.getParentFile();
        if (parent == null) parent = new File(".");
        if (!parent.exists() && !parent.mkdirs()) {
            logger.warn("[BedrockPackMerger] Failed to create output directory: " + parent.getAbsolutePath());
            return null;
        }

        File scratchRoot = new File(parent, "_bedrock_merge_scratch_" + Long.toHexString(System.nanoTime()));
        File stagingDir = new File(scratchRoot, "merged");

        try {
            if (scratchRoot.exists()) recursivelyDelete(scratchRoot);
            if (!stagingDir.mkdirs()) {
                logger.warn("[BedrockPackMerger] Failed to create staging dir: " + stagingDir.getAbsolutePath());
                return null;
            }

            // Zero-inputs path: no content at all — emit nothing. Per user policy, we
            // don't fall back to a manifest-only placeholder.
            if (inputs.isEmpty()) {
                logger.info("[BedrockPackMerger] No input Bedrock packs supplied; producing no merged pack.");
                return null;
            }

            // 2. Unzip each input under scratch/in_<i>/.
            List<File> unzippedDirs = new ArrayList<>(inputs.size());
            for (int i = 0; i < inputs.size(); i++) {
                File zip = inputs.get(i);
                if (zip == null || !zip.isFile()) {
                    throw new IOException("[BedrockPackMerger] Input #" + i
                            + " is missing or not a file: "
                            + (zip == null ? "null" : zip.getAbsolutePath()));
                }
                File dest = new File(scratchRoot, "in_" + i);
                if (!dest.mkdirs()) {
                    throw new IOException("[BedrockPackMerger] Failed to create unzip dir for input #"
                            + i + ": " + dest.getAbsolutePath());
                }
                ZipUtil.unzip(zip, dest);
                unzippedDirs.add(dest);
            }

            // 2b. Empty-input detection: if every input is a manifest-only / no-real-
            // content pack, emit nothing. Per user policy we don't fall back to a
            // placeholder; the Bedrock binder will just not register an RSPM pack for
            // new sessions.
            boolean anyHasContent = false;
            for (File packDir : unzippedDirs) {
                if (packDir == null) continue;
                if (hasRealContent(packDir)) {
                    anyHasContent = true;
                    break;
                }
            }
            if (!anyHasContent) {
                logger.info("[BedrockPackMerger] Every input pack is empty (manifest-only); producing no merged pack.");
                return null;
            }

            // 3. Walk every file in each unzipped pack except manifest.json (always
            //    regenerated below), textures/item_texture.json and
            //    sounds/sound_definitions.json (both JSON-merged below).
            //    File-level union, last writer wins on collision. Track collision owner
            //    indices so the warn message names the conflicting backends.
            Map<String, Integer> lastWriterByRelPath = new LinkedHashMap<>();
            int[] minEngineVersion = null;
            // The converter's own merged item files are combined in 4c, not copied.
            ItemDefinitions itemDefinitions = collectItemDefinitionFiles(unzippedDirs);

            for (int i = 0; i < unzippedDirs.size(); i++) {
                File packDir = unzippedDirs.get(i);
                if (packDir == null) continue;

                // Capture min_engine_version from this pack's manifest before we drop it.
                int[] mev = readMinEngineVersion(new File(packDir, MANIFEST_NAME));
                if (mev != null) {
                    if (minEngineVersion == null || compareVersionTriplets(mev, minEngineVersion) > 0) {
                        minEngineVersion = mev;
                    }
                }

                int backendIndex = i;
                Path packRoot = packDir.toPath();
                Files.walkFileTree(packRoot, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        String rel = packRoot.relativize(file).toString().replace('\\', '/');
                        if (rel.equals(MANIFEST_NAME)) return FileVisitResult.CONTINUE;
                        if (rel.equals(ITEM_TEXTURE_REL)) return FileVisitResult.CONTINUE;
                        if (rel.equals(SOUND_DEFINITIONS_REL)) return FileVisitResult.CONTINUE;
                        if (itemDefinitions.files().contains(file.toAbsolutePath().normalize()))
                            return FileVisitResult.CONTINUE;

                        File target = new File(stagingDir, rel);
                        if (target.exists() && rel.startsWith("texts/") && rel.endsWith(".lang")) {
                            mergeTexts(file, target.toPath());
                            lastWriterByRelPath.put(rel, backendIndex);
                            return FileVisitResult.CONTINUE;
                        }
                        if (target.exists()) {
                            if (Files.mismatch(file, target.toPath()) == -1L) return FileVisitResult.CONTINUE;
                            // Every server's pack says which conversion it came from.
                            if (!rel.equals(ARTIFACT_SET_REL)) conflicts.add(rel, lastWriterByRelPath.get(rel), backendIndex);
                        }
                        Files.createDirectories(target.getParentFile().toPath());
                        Files.copy(file, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        lastWriterByRelPath.put(rel, backendIndex);
                        return FileVisitResult.CONTINUE;
                    }
                });
            }

            // 4. JSON-merge every textures/item_texture.json: union the texture_data map.
            mergeItemTextures(unzippedDirs, stagingDir);
            // 4b. Same for sounds/sound_definitions.json, so every backend's custom sounds stay
            //     defined. Merged before path compaction, which rewrites the sound paths in it.
            mergeSoundDefinitions(unzippedDirs, stagingDir);
            // 4c. And the backends' merged item geometry and animation files.
            mergeItemDefinitionFiles(itemDefinitions, stagingDir);
            conflicts.report();

            // 5. Compact any long backend-supplied paths before the manifest digest.
            compactLongPackPaths(stagingDir);

            // Multiple models and backends frequently emit byte-identical atlases under
            // different paths. Consolidate only exact matches, rewriting every structural
            // JSON reference before deleting an alias. Ambiguous references are retained.
            BedrockPackOptimizer.deduplicateExactTextures(stagingDir.toPath(), logger);

            // 6. Generate a fresh manifest.json pinned to stableMergedPackUuid.
            // Version is derived from staged content so no-op proxy remixes keep
            // Bedrock's (uuid, version) cache key stable across restarts.
            int[] mev = minEngineVersion != null ? minEngineVersion : new int[]{1, 21, 0};
            String cacheBustToken = contentDigest(stagingDir, mev);
            writeMergedManifest(stagingDir, stableMergedPackUuid, mev, cacheBustToken);

            // 7. Zip staging dir into outputZip.
            return zipStagingDir(stagingDir, outputZip);
        } catch (Exception e) {
            logger.warn("[BedrockPackMerger] Merge failed: " + e.getMessage());
            return null;
        } finally {
            // Best-effort cleanup of the scratch root.
            try {
                recursivelyDelete(scratchRoot);
            } catch (Exception ignored) {
            }
        }
    }

    /** What two servers define differently. Servers of one network often share their content, and that is no conflict. */
    private final class Conflicts {
        private static final int NAMED = 3;
        private final List<File> inputs;
        private int count;

        private Conflicts(List<File> inputs) {
            this.inputs = inputs;
        }

        private void add(String what, Integer earlier, int later) {
            if (++count <= NAMED) logger.warn("[BedrockPackMerger] " + server(earlier) + " and " + server(later)
                    + " have different versions of " + what + ". The one of " + server(later) + " is used.");
        }

        private void report() {
            if (count > NAMED) logger.warn("[BedrockPackMerger] " + count
                    + " files and entries differ between servers in all. The ones above are the first.");
        }

        /** The proxy keeps each server's pack in a folder with the server's name. */
        private String server(Integer index) {
            File folder = index == null || inputs.get(index) == null ? null : inputs.get(index).getAbsoluteFile().getParentFile();
            return folder == null ? "another server" : "server '" + folder.getName() + "'";
        }
    }

    /** One file per language holds the texts of a whole pack: the later backend's, then what only the earlier ones have. */
    private static void mergeTexts(Path later, Path merged) throws IOException {
        List<String> lines = new ArrayList<>(Files.readAllLines(later, StandardCharsets.UTF_8));
        Set<String> keys = new java.util.HashSet<>();
        for (String line : lines) keys.add(textKey(line));
        for (String line : Files.readAllLines(merged, StandardCharsets.UTF_8)) {
            String key = textKey(line);
            if (key != null && keys.add(key)) lines.add(line);
        }
        Files.write(merged, lines, StandardCharsets.UTF_8);
    }

    private static String textKey(String line) {
        int equals = line.indexOf('=');
        return equals <= 0 || line.startsWith("#") ? null : line.substring(0, equals).trim();
    }

    private void compactLongPackPaths(File stagingDir) throws IOException {
        Path root = stagingDir.toPath();
        List<Path> files;
        try (Stream<Path> stream = Files.walk(root)) {
            files = stream
                    .filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(path -> root.relativize(path).toString().replace('\\', '/')))
                    .toList();
        }

        Map<String, String> pathRewrites = buildLongPathRewrites(root, files);
        if (pathRewrites.isEmpty()) {
            return;
        }

        for (Map.Entry<String, String> rewrite : pathRewrites.entrySet()) {
            Path source = root.resolve(rewrite.getKey()).normalize();
            Path destination = root.resolve(rewrite.getValue()).normalize();
            if (!source.startsWith(root) || !destination.startsWith(root)) {
                throw new IOException("Unsafe path compaction rewrite: "
                        + rewrite.getKey() + " -> " + rewrite.getValue());
            }
            Files.createDirectories(destination.getParent());
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        }

        Map<String, String> referenceRewrites = buildReferenceRewrites(pathRewrites);
        rewriteJsonReferences(stagingDir, referenceRewrites);
        logger.info("[BedrockPackMerger] Shortened " + pathRewrites.size()
                + " merged Bedrock pack path(s) to avoid Geyser's "
                + GEYSER_PATH_WARNING_LENGTH + "-character pack path warning.");
    }

    private Map<String, String> buildLongPathRewrites(Path root, List<Path> files) {
        Map<String, String> rewrites = new LinkedHashMap<>();
        Set<String> usedOutputPaths = new java.util.HashSet<>();
        for (Path file : files) {
            usedOutputPaths.add(root.relativize(file).toString().replace('\\', '/'));
        }

        for (Path file : files) {
            String relative = root.relativize(file).toString().replace('\\', '/');
            if (relative.length() < GEYSER_PATH_WARNING_LENGTH) {
                continue;
            }
            String destinationPrefix = compactDestinationPrefix(relative);
            if (destinationPrefix == null) {
                continue;
            }

            String suffix = compactFileSuffix(relative);
            String destination;
            int attempt = 0;
            do {
                String hashInput = attempt == 0 ? relative : relative + "|" + attempt;
                destination = destinationPrefix + shortHash(hashInput) + suffix;
                attempt++;
            } while (usedOutputPaths.contains(destination));

            rewrites.put(relative, destination);
            usedOutputPaths.add(destination);
        }
        return rewrites;
    }

    private Map<String, String> buildReferenceRewrites(Map<String, String> pathRewrites) {
        Map<String, String> rewrites = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : pathRewrites.entrySet()) {
            rewrites.put(entry.getKey(), entry.getValue());
            rewrites.put(stripExtension(entry.getKey()), stripExtension(entry.getValue()));
            rewrites.put(stripCompactSuffix(entry.getKey()), stripCompactSuffix(entry.getValue()));
        }
        return rewrites;
    }

    private void rewriteJsonReferences(File stagingDir, Map<String, String> referenceRewrites)
            throws IOException {
        if (referenceRewrites.isEmpty()) {
            return;
        }
        Path root = stagingDir.toPath();
        List<Path> jsonFiles;
        try (Stream<Path> stream = Files.walk(root)) {
            jsonFiles = stream
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".json"))
                    .sorted(Comparator.comparing(path -> root.relativize(path).toString().replace('\\', '/')))
                    .toList();
        }

        for (Path jsonFile : jsonFiles) {
            String original = Files.readString(jsonFile, StandardCharsets.UTF_8);
            String rewritten;
            try {
                JsonElement rootElement = JsonParser.parseString(original);
                rewritten = GSON.toJson(rewriteJsonStrings(rootElement, referenceRewrites));
            } catch (com.google.gson.JsonParseException parseException) {
                rewritten = rewriteText(original, referenceRewrites);
                logger.warn("[BedrockPackMerger] Rewrote malformed JSON references with text fallback for "
                        + root.relativize(jsonFile) + ": " + parseException.getMessage());
            }
            Path pending = Files.createTempFile(jsonFile.getParent(), ".rspm-json-", ".tmp");
            try {
                Files.writeString(pending, rewritten, StandardCharsets.UTF_8);
                ZipUtil.publishAtomically(pending, jsonFile);
            } finally {
                Files.deleteIfExists(pending);
            }
        }
    }

    private JsonElement rewriteJsonStrings(JsonElement element, Map<String, String> referenceRewrites) {
        if (element == null || element.isJsonNull()) {
            return element;
        }
        if (element.isJsonPrimitive()) {
            JsonPrimitive primitive = element.getAsJsonPrimitive();
            if (!primitive.isString()) {
                return element;
            }
            String replacement = referenceRewrites.get(primitive.getAsString());
            return replacement == null ? element : new JsonPrimitive(replacement);
        }
        if (element.isJsonArray()) {
            JsonArray rewritten = new JsonArray();
            for (JsonElement child : element.getAsJsonArray()) {
                rewritten.add(rewriteJsonStrings(child, referenceRewrites));
            }
            return rewritten;
        }
        if (element.isJsonObject()) {
            JsonObject rewritten = new JsonObject();
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
                String key = referenceRewrites.getOrDefault(entry.getKey(), entry.getKey());
                rewritten.add(key, rewriteJsonStrings(entry.getValue(), referenceRewrites));
            }
            return rewritten;
        }
        return element;
    }

    private String rewriteText(String text, Map<String, String> referenceRewrites) {
        String rewritten = text;
        for (Map.Entry<String, String> entry : referenceRewrites.entrySet()) {
            rewritten = rewritten.replace(entry.getKey(), entry.getValue());
        }
        return rewritten;
    }

    private static String compactDestinationPrefix(String relative) {
        String lower = relative.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith(ENTITY_TEXTURE_PREFIX)) {
            return ENTITY_TEXTURE_PREFIX;
        }
        if (lower.startsWith(ITEM_TEXTURE_PREFIX)) {
            return ITEM_TEXTURE_PREFIX;
        }
        if (lower.startsWith(ENTITY_MODEL_PREFIX)) {
            return ENTITY_MODEL_PREFIX;
        }
        int slash = lower.indexOf('/');
        String top = slash >= 0 ? lower.substring(0, slash) : lower;
        return switch (top) {
            case "attachables" -> "attachables/";
            case "entity" -> "entity/";
            case "animations" -> "animations/";
            case "animation_controllers" -> "animation_controllers/";
            case "render_controllers" -> "render_controllers/";
            case "materials" -> "materials/";
            case "particles" -> "particles/";
            case "sounds" -> "sounds/";
            case "ui" -> "ui/";
            default -> null;
        };
    }

    private static String compactFileSuffix(String relative) {
        String lower = relative.toLowerCase(java.util.Locale.ROOT);
        for (String suffix : List.of(
                ".animation_controllers.json",
                ".render_controllers.json",
                ".animation.json",
                ".entity.json",
                ".particle.json",
                ".geo.json")) {
            if (lower.endsWith(suffix)) {
                return suffix;
            }
        }
        return extensionOf(relative);
    }

    private static String extensionOf(String path) {
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        return dot > slash ? path.substring(dot) : "";
    }

    private static String stripExtension(String path) {
        int slash = path.lastIndexOf('/');
        int dot = path.lastIndexOf('.');
        return dot > slash ? path.substring(0, dot) : path;
    }

    private static String stripCompactSuffix(String path) {
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        for (String suffix : List.of(
                ".animation_controllers.json",
                ".render_controllers.json",
                ".animation.json",
                ".entity.json",
                ".particle.json",
                ".geo.json")) {
            if (lower.endsWith(suffix)) {
                return path.substring(0, path.length() - suffix.length());
            }
        }
        return stripExtension(path);
    }

    /**
     * Canonical 8-char short-hash for Bedrock-safe file names: first nibble
     * mapped to a letter ({@code a..p}) so the result can never be all-digits
     * (which Bedrock's item-ID parser rejects as a legacy aux-value), remaining
     * 7 nibbles hex. {@code BedrockShortName} (bedrock module) delegates here —
     * the merger and the converter MUST shorten identical inputs to identical
     * names or merged packs would dangle references, so there is exactly one
     * implementation.
     */
    public static String shortHash(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            int firstNibble = (digest[0] >> 4) & 0xf;
            sb.append((char) ('a' + firstNibble));
            int secondNibble = digest[0] & 0xf;
            sb.append(Integer.toHexString(secondNibble));
            for (int i = 1; i < 4; i++) {
                sb.append(String.format("%02x", digest[i] & 0xff));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available; this should never happen on a standard JRE.", e);
        }
    }

    /**
     * JSON-merge each input's {@code textures/item_texture.json}: union the
     * {@code texture_data} map. Canonical {@code resource_pack_name} / {@code texture_name}
     * fields are kept from the merged-pack convention so the output matches what
     * Geyser expects on the proxy side.
     */
    private void mergeItemTextures(List<File> unzippedDirs, File stagingDir)
            throws IOException {
        JsonObject mergedTextureData = new JsonObject();
        Map<String, Integer> ownerByKey = new LinkedHashMap<>();

        for (int i = 0; i < unzippedDirs.size(); i++) {
            File packDir = unzippedDirs.get(i);
            if (packDir == null) continue;
            File f = new File(packDir, ITEM_TEXTURE_REL);
            if (!f.isFile()) continue;
            JsonObject root = parseJsonOrNull(f);
            if (root == null) {
                throw new IOException("Could not parse " + ITEM_TEXTURE_REL
                        + " from backend #" + i + " (" + f.getAbsolutePath() + ")");
            }
            if (!root.has("texture_data") || !root.get("texture_data").isJsonObject()) continue;
            JsonObject textureData = root.getAsJsonObject("texture_data");
            for (String key : textureData.keySet()) {
                if (mergedTextureData.has(key) && !mergedTextureData.get(key).equals(textureData.get(key)))
                    conflicts.add(key + " in " + ITEM_TEXTURE_REL, ownerByKey.get(key), i);
                mergedTextureData.add(key, textureData.get(key));
                ownerByKey.put(key, i);
            }
        }

        JsonObject root = new JsonObject();
        root.addProperty("resource_pack_name", BEDROCK_PACK_NAME);
        root.addProperty("texture_name", "atlas.items");
        root.add("texture_data", mergedTextureData);

        File output = new File(stagingDir, ITEM_TEXTURE_REL);
        Files.createDirectories(output.getParentFile().toPath());
        try (Writer w = new BufferedWriter(new FileWriter(output, StandardCharsets.UTF_8), 1 << 16)) {
            GSON.toJson(root, w);
        }
    }

    /**
     * JSON-merge each input's {@code sounds/sound_definitions.json}: union the
     * {@code sound_definitions} map, last writer wins per sound event like plain files.
     * Keeps the highest {@code format_version} seen. Writes nothing when no input has one.
     */
    private void mergeSoundDefinitions(List<File> unzippedDirs, File stagingDir) throws IOException {
        JsonObject merged = new JsonObject();
        Map<String, Integer> ownerByKey = new LinkedHashMap<>();
        String formatVersion = null;
        boolean anyInput = false;

        for (int i = 0; i < unzippedDirs.size(); i++) {
            File packDir = unzippedDirs.get(i);
            if (packDir == null) continue;
            File f = new File(packDir, SOUND_DEFINITIONS_REL);
            if (!f.isFile()) continue;
            JsonObject root = parseJsonOrNull(f);
            if (root == null) {
                throw new IOException("Could not parse " + SOUND_DEFINITIONS_REL
                        + " from backend #" + i + " (" + f.getAbsolutePath() + ")");
            }
            anyInput = true;
            JsonObject definitions;
            if (root.has("sound_definitions") && root.get("sound_definitions").isJsonObject()) {
                definitions = root.getAsJsonObject("sound_definitions");
                if (root.has("format_version") && root.get("format_version").isJsonPrimitive()) {
                    String version = root.get("format_version").getAsString();
                    if (formatVersion == null || compareDottedVersions(version, formatVersion) > 0) {
                        formatVersion = version;
                    }
                }
            } else {
                // Legacy layout: definitions directly at the root.
                definitions = new JsonObject();
                for (Map.Entry<String, JsonElement> entry : root.entrySet()) {
                    if (entry.getValue().isJsonObject()) definitions.add(entry.getKey(), entry.getValue());
                }
            }
            for (Map.Entry<String, JsonElement> entry : definitions.entrySet()) {
                String key = entry.getKey();
                if (merged.has(key) && !merged.get(key).equals(entry.getValue()))
                    conflicts.add(key + " in " + SOUND_DEFINITIONS_REL, ownerByKey.get(key), i);
                merged.add(key, entry.getValue());
                ownerByKey.put(key, i);
            }
        }
        if (!anyInput) return;

        JsonObject root = new JsonObject();
        root.addProperty("format_version", formatVersion == null ? DEFAULT_SOUND_FORMAT_VERSION : formatVersion);
        root.add("sound_definitions", merged);
        File output = new File(stagingDir, SOUND_DEFINITIONS_REL);
        Files.createDirectories(output.getParentFile().toPath());
        try (Writer w = new BufferedWriter(new FileWriter(output, StandardCharsets.UTF_8), 1 << 16)) {
            GSON.toJson(root, w);
        }
    }

    /** Compares dotted numeric versions such as 1.20.20; non-numeric parts count as 0. */
    private static int compareDottedVersions(String a, String b) {
        String[] left = a.split("\\.");
        String[] right = b.split("\\.");
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            int cmp = Integer.compare(versionPart(left, i), versionPart(right, i));
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    private static int versionPart(String[] parts, int index) {
        if (index >= parts.length) return 0;
        try {
            return Integer.parseInt(parts[index].trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Read {@code header.min_engine_version} from a backend's manifest, returning
     * {@code null} if absent or malformed. The merged pack uses the highest min_engine_version
     * seen across inputs so the merged pack still loads on every client capable of any input.
     */
    private int[] readMinEngineVersion(File manifestFile) {
        if (!manifestFile.isFile()) return null;
        JsonObject root = parseJsonOrNull(manifestFile);
        if (root == null) return null;
        if (!root.has("header") || !root.get("header").isJsonObject()) return null;
        JsonObject header = root.getAsJsonObject("header");
        if (!header.has("min_engine_version")) return null;
        JsonElement el = header.get("min_engine_version");
        if (!el.isJsonArray()) return null;
        JsonArray arr = el.getAsJsonArray();
        if (arr.size() < 3) return null;
        try {
            return new int[]{
                    arr.get(0).getAsInt(),
                    arr.get(1).getAsInt(),
                    arr.get(2).getAsInt()
            };
        } catch (Exception e) {
            return null;
        }
    }

    private int compareVersionTriplets(int[] a, int[] b) {
        for (int i = 0; i < 3; i++) {
            int cmp = Integer.compare(a[i], b[i]);
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    /**
     * Generate a fresh merged manifest pinned to {@code stableMergedPackUuid}. The
     * version triplet comes from staged content so Bedrock only sees a new pack
     * version when the merged bytes actually change.
     */
    private void writeMergedManifest(File outputDir, UUID stableMergedPackUuid,
                                     int[] minEngineVersion, String cacheBustToken)
            throws IOException {
        UUID moduleUuid = UUID.nameUUIDFromBytes(
                (stableMergedPackUuid.toString() + ":resources").getBytes(StandardCharsets.UTF_8));

        int[] versionTriplet = deriveVersionTriplet(cacheBustToken);

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("format_version", 2);

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("name", "ResourcePackManager Network-Merged Bedrock Pack");
        header.put("description", "Merged across N backends by the ResourcePackManager proxy plugin");
        header.put("uuid", stableMergedPackUuid.toString());
        header.put("version", Arrays.asList(versionTriplet[0], versionTriplet[1], versionTriplet[2]));
        header.put("min_engine_version",
                Arrays.asList(minEngineVersion[0], minEngineVersion[1], minEngineVersion[2]));
        manifest.put("header", header);

        Map<String, Object> module = new LinkedHashMap<>();
        module.put("type", "resources");
        module.put("name", "ResourcePackManager Network Resources");
        module.put("description", "Merged Bedrock resources from network backends");
        module.put("uuid", moduleUuid.toString());
        module.put("version", Arrays.asList(versionTriplet[0], versionTriplet[1], versionTriplet[2]));
        manifest.put("modules", Collections.singletonList(module));

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("authors", Collections.singletonList("ResourcePackManager"));
        Map<String, Object> generatedWith = new LinkedHashMap<>();
        generatedWith.put("ResourcePackManager", Collections.singletonList("proxy-merged"));
        metadata.put("generated_with", generatedWith);
        manifest.put("metadata", metadata);

        File manifestFile = new File(outputDir, MANIFEST_NAME);
        Files.createDirectories(outputDir.toPath());
        try (Writer w = new BufferedWriter(new FileWriter(manifestFile, StandardCharsets.UTF_8), 1 << 16)) {
            GSON.toJson(manifest, w);
        }
    }

    /**
     * Same derivation as {@code BedrockManifest.deriveVersionTriplet} so the merged pack
     * bumps its cache key when merged content changes in the same way each backend's
     * local pack does.
     */
    private static int[] deriveVersionTriplet(String cacheBustToken) {
        long seed;
        if (cacheBustToken == null || cacheBustToken.isEmpty()) {
            seed = System.currentTimeMillis();
        } else {
            try {
                seed = Long.parseLong(cacheBustToken);
            } catch (NumberFormatException nfe) {
                String hex = cacheBustToken.replaceAll("[^0-9A-Fa-f]", "");
                if (hex.length() >= 15) {
                    try {
                        seed = Long.parseUnsignedLong(hex.substring(0, 15), 16);
                    } catch (NumberFormatException ignored) {
                        seed = cacheBustToken.hashCode() & 0xffffffffL;
                    }
                } else {
                    seed = cacheBustToken.hashCode() & 0xffffffffL;
                }
            }
        }
        long abs = seed < 0 ? -seed : seed;
        int patch = (int) (abs % 1000);
        int minor = (int) ((abs / 1000) % 1000);
        int major = (int) ((abs / 1_000_000) % 1000);
        if (major == 0) major = 1;
        return new int[]{major, minor, patch};
    }

    private String contentDigest(File stagingDir, int[] minEngineVersion) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // Same material, same order as the previous serial loop — only the reads feeding the
            // digest are overlapped — so the merged pack version Bedrock caches against is
            // unchanged for unchanged content.
            PackFileIndex.updateDigest(
                    digest, PackFileIndex.sortedRegularFiles(stagingDir.toPath()), () -> false);
            digest.update("min_engine_version".getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            for (int component : minEngineVersion) {
                digest.update(Integer.toString(component).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException | NoSuchAlgorithmException e) {
            logger.warn("[BedrockPackMerger] Failed to derive content digest; falling back to timestamp cache bust: "
                    + e.getMessage());
            return String.valueOf(System.currentTimeMillis());
        }
    }

    /**
     * Whether a pack path is where the converter writes a merged item file:
     * {@code models/entity/rspm_items_<16 hex>.geo.json} or
     * {@code animations/rspm_items_<16 hex>.animation.json}. The file still has to have the
     * converter's shape before the merger takes it apart.
     */
    static boolean isMergedItemFile(String rel) {
        String name = rel.substring(rel.lastIndexOf('/') + 1);
        String stem;
        if (rel.equals(ENTITY_MODEL_PREFIX + name) && name.endsWith(MERGED_GEOMETRY_SUFFIX)) {
            stem = name.substring(0, name.length() - MERGED_GEOMETRY_SUFFIX.length());
        } else if (rel.equals(MERGED_ANIMATION_DIR + name) && name.endsWith(MERGED_ANIMATION_SUFFIX)) {
            stem = name.substring(0, name.length() - MERGED_ANIMATION_SUFFIX.length());
        } else {
            return false;
        }
        return MERGED_ITEM_NAME.matcher(stem).matches();
    }

    /** The definitions of every backend's merged item files, and those files, which the union skips. */
    private record ItemDefinitions(Map<String, Map<String, JsonElement>> geometries,
                                   Map<String, Map<String, JsonElement>> animations,
                                   java.util.Set<Path> files) {
    }

    /**
     * Reads every backend's {@code rspm_items_*} geometry and animation files, in backend order.
     * A file joins only when it has the generated name and exactly the shape the converter writes:
     * {@code format_version} and a {@code minecraft:geometry} array of geometries that each have a
     * {@code description.identifier}, or {@code format_version} and an {@code animations} object.
     * Any other file is left to the plain file union, so nothing of it is dropped.
     */
    private ItemDefinitions collectItemDefinitionFiles(List<File> unzippedDirs) {
        Map<String, Map<String, JsonElement>> geometries = new LinkedHashMap<>();
        Map<String, Map<String, JsonElement>> animations = new LinkedHashMap<>();
        java.util.Set<Path> accepted = new java.util.HashSet<>();
        for (File packDir : unzippedDirs) {
            if (packDir == null) continue;
            for (String directory : List.of(ENTITY_MODEL_PREFIX, MERGED_ANIMATION_DIR)) {
                File[] files = new File(packDir, directory).listFiles();
                if (files == null) continue;
                Arrays.sort(files, Comparator.comparing(File::getName));
                for (File file : files) {
                    if (!file.isFile() || !isMergedItemFile(directory + file.getName())) continue;
                    if (collectItemDefinitions(file.toPath(), geometries, animations))
                        accepted.add(file.toPath().toAbsolutePath().normalize());
                }
            }
        }
        return new ItemDefinitions(geometries, animations, accepted);
    }

    /**
     * Writes one geometry file per format version, and likewise one animation file. The converter
     * names each definition after a digest of its format version and body, so an identifier two
     * backends both define has the same body on both. Should the bodies still differ (a definition
     * that kept its own per-model identifier), the later backend's wins, the rule for a plain file
     * both backends ship, and a warning names the identifier.
     */
    private void mergeItemDefinitionFiles(ItemDefinitions definitions, File stagingDir) throws IOException {
        for (Map.Entry<String, Map<String, JsonElement>> format : definitions.geometries().entrySet()) {
            com.google.gson.JsonArray array = new com.google.gson.JsonArray();
            for (JsonElement geometry : format.getValue().values()) array.add(geometry);
            JsonObject root = new JsonObject();
            root.addProperty("format_version", format.getKey());
            root.add("minecraft:geometry", array);
            writeMergedItemFile(stagingDir, ENTITY_MODEL_PREFIX, MERGED_GEOMETRY_SUFFIX, root);
        }
        for (Map.Entry<String, Map<String, JsonElement>> format : definitions.animations().entrySet()) {
            JsonObject members = new JsonObject();
            for (Map.Entry<String, JsonElement> animation : format.getValue().entrySet())
                members.add(animation.getKey(), animation.getValue());
            JsonObject root = new JsonObject();
            root.addProperty("format_version", format.getKey());
            root.add("animations", members);
            writeMergedItemFile(stagingDir, MERGED_ANIMATION_DIR, MERGED_ANIMATION_SUFFIX, root);
        }
    }

    private boolean collectItemDefinitions(Path file,
                                           Map<String, Map<String, JsonElement>> geometries,
                                           Map<String, Map<String, JsonElement>> animations) {
        JsonObject root;
        try {
            JsonElement parsed = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) return false;
            root = parsed.getAsJsonObject();
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
        if (root.size() != 2 || !isString(root.get("format_version"))) return false;
        String formatVersion = root.get("format_version").getAsString();
        Map<String, JsonElement> byIdentifier = new LinkedHashMap<>();
        Map<String, Map<String, JsonElement>> target;
        if (root.has("minecraft:geometry") && root.get("minecraft:geometry").isJsonArray()) {
            for (JsonElement geometry : root.getAsJsonArray("minecraft:geometry")) {
                if (!geometry.isJsonObject()) return false;
                JsonElement description = geometry.getAsJsonObject().get("description");
                if (description == null || !description.isJsonObject()
                        || !isString(description.getAsJsonObject().get("identifier"))) return false;
                byIdentifier.put(description.getAsJsonObject().get("identifier").getAsString(), geometry);
            }
            target = geometries;
        } else if (root.has("animations") && root.get("animations").isJsonObject()) {
            for (Map.Entry<String, JsonElement> animation : root.getAsJsonObject("animations").entrySet()) {
                if (!animation.getValue().isJsonObject()) return false;
                byIdentifier.put(animation.getKey(), animation.getValue());
            }
            target = animations;
        } else {
            return false;
        }
        Map<String, JsonElement> known = target.computeIfAbsent(formatVersion, ignored -> new LinkedHashMap<>());
        for (Map.Entry<String, JsonElement> definition : byIdentifier.entrySet()) {
            JsonElement previous = known.put(definition.getKey(), definition.getValue());
            if (previous != null && !previous.equals(definition.getValue())) {
                logger.warn("[BedrockPackMerger] Two backends define item " + definition.getKey()
                        + " differently; the later backend's definition is kept.");
            }
        }
        return true;
    }

    private static boolean isString(JsonElement element) {
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString();
    }

    private static void writeMergedItemFile(File stagingDir, String directory, String suffix, JsonObject root)
            throws IOException {
        byte[] bytes = COMPACT_GSON.toJson(root).getBytes(StandardCharsets.UTF_8);
        String digest;
        try {
            digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).substring(0, 16);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
        File target = new File(stagingDir, directory + MERGED_ITEM_PREFIX + digest + suffix);
        Files.createDirectories(target.getParentFile().toPath());
        Files.write(target.toPath(), bytes);
    }

    /**
     * Heuristic for "is this unzipped Bedrock pack actually carrying content, or
     * is it just a manifest-only shell?" Returns true iff any of the well-known
     * Bedrock content directories exists and is non-empty under the pack root.
     * Used to decide whether to skip the merge entirely (when every input is a
     * shell). Conservative — false negatives (calling a real pack empty) would
     * silently drop content, so we err toward marking packs as having content
     * whenever in doubt.
     */
    private static boolean hasRealContent(File packDir) {
        if (packDir == null || !packDir.isDirectory()) return false;
        for (String rel : REAL_CONTENT_DIRS) {
            File dir = new File(packDir, rel);
            if (dir.isDirectory()) {
                File[] children = dir.listFiles();
                if (children != null && children.length > 0) return true;
            }
        }
        return false;
    }

    /**
     * Atomic temp-then-rename zip write, matching {@code BedrockZip.zip}'s convention.
     * Reader (Geyser, proxy HTTP) must never see a half-written zip — writes go to
     * {@code <output>.tmp}, atomic-move to {@code <output>} on success.
     */
    private File zipStagingDir(File stagingDir, File outputZip) {
        File parent = outputZip.getParentFile();
        if (parent == null) parent = new File(".");
        if (!parent.exists()) parent.mkdirs();

        File tmpFile = new File(parent, outputZip.getName() + ".tmp");
        Path sourcePath = stagingDir.toPath();

        try {
            // Single-stat traversal; same sorted order, so the archive bytes are unchanged.
            List<ParallelZipWriter.Entry> entries = PackFileIndex.sortedRegularFiles(sourcePath)
                    .stream()
                    .map(file -> new ParallelZipWriter.Entry(file.relativePath(), file.path()))
                    .toList();
            // Byte-identical to the previous serial ZipOutputStream write.
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmpFile), 1 << 16)) {
                ParallelZipWriter.write(entries, out, () -> false);
            }
        } catch (IOException e) {
            logger.warn("[BedrockPackMerger] Failed to zip merged Bedrock pack: " + e.getMessage());
            try {
                Files.deleteIfExists(tmpFile.toPath());
            } catch (IOException ignored) {
            }
            return null;
        }

        try {
            Files.move(tmpFile.toPath(), outputZip.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicMoveFailed) {
            try {
                Files.move(tmpFile.toPath(), outputZip.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e2) {
                logger.warn("[BedrockPackMerger] Failed to publish merged Bedrock pack: " + e2.getMessage());
                try {
                    Files.deleteIfExists(tmpFile.toPath());
                } catch (IOException ignored) {
                }
                return null;
            }
        }

        return outputZip;
    }

    private JsonObject parseJsonOrNull(File f) {
        try (FileReader r = new FileReader(f, StandardCharsets.UTF_8)) {
            JsonElement el = JsonParser.parseReader(r);
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void recursivelyDelete(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) recursivelyDelete(child);
            }
        }
        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
        }
    }
}
