package com.magmaguy.resourcepackmanager.bedrock.compact;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.magmaguy.resourcepackmanager.bedrock.BedrockConversion;
import com.magmaguy.resourcepackmanager.bedrock.BedrockConverterContext;
import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.AsyncDirectoryCleaner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Converts one Java pack with {@code optimizeResourcePack} off and on and checks that a Bedrock
 * player gets the same thing from both: for every attachable, the geometry, animations, materials,
 * scripts, render controllers, particle effects and texture pixels it resolves to; every file an
 * entity bundle brought in; and every mapping apart from the shared icon of model parts.
 *
 * <p>Set {@code -Drspm.equivalence.pack=<folder>} to run the same comparison over a real merged
 * Java pack ({@link #realPackWhenNamed}).</p>
 */
class CompactBedrockPackEquivalenceTest {
    private static final Gson COMPACT = new GsonBuilder().disableHtmlEscaping().create();
    private static final int SKIN = 0xFFC86432;

    @TempDir
    Path directory;

    @Test
    void aBedrockPlayerSeesTheSamePackWithTheSettingOn() throws Exception {
        Path java = fixture();
        Converted off = convert(java, false, "off");
        Converted on = convert(java, true, "on");
        assertEquivalent(off, on);

        // The rules actually ran on the fixture.
        assertTrue(on.files().stream().anyMatch(name -> name.matches("models/entity/rspm_items_[0-9a-f]{16}\\.geo\\.json")));
        assertTrue(on.files().stream().anyMatch(name -> name.matches("animations/rspm_items_[0-9a-f]{16}\\.animation\\.json")));
        assertTrue(on.files().size() < off.files().size(), on.files().size() + " < " + off.files().size());
        assertTrue(Files.size(on.zip()) < Files.size(off.zip()));
    }

    @Test
    void geometryAndAnimationsTheBonesShareAreStoredOnce() throws Exception {
        Converted on = convert(fixture(), true, "on");
        JsonObject geometries = JsonParser.parseString(Files.readString(on.root().resolve(on.files().stream()
                .filter(name -> name.startsWith("models/entity/rspm_items_")).findFirst().orElseThrow())))
                .getAsJsonObject();
        // head and left_arm are the same cube on the same texture; sword_arm is longer; plus the
        // wand and the sword.
        assertEquals(4, geometries.getAsJsonArray("minecraft:geometry").size());
        assertEquals(4, on.attachables().values().stream()
                .map(description -> description.getAsJsonObject("geometry").get("default").getAsString())
                .distinct().count(), "geometries the attachables use");
        Converted off = convert(fixture(), false, "off");
        assertEquals(5, off.attachables().values().stream()
                .map(description -> description.getAsJsonObject("geometry").get("default").getAsString())
                .distinct().count(), "one geometry per model without the setting");
        JsonObject animations = JsonParser.parseString(Files.readString(on.root().resolve(on.files().stream()
                .filter(name -> name.startsWith("animations/rspm_items_")).findFirst().orElseThrow())))
                .getAsJsonObject().getAsJsonObject("animations");
        assertTrue(animations.size() < 5 * 3 + 1, "fewer than one per model and pose: " + animations.keySet());
    }

    @Test
    void modelPartsShareOneIconAndEveryOtherModelKeepsItsOwn() throws Exception {
        Path java = fixture();
        Converted off = convert(java, false, "off");
        Converted on = convert(java, true, "on");
        int bones = 0;
        for (Map.Entry<String, JsonObject> entry : off.mappings().entrySet()) {
            JsonObject before = entry.getValue();
            JsonObject after = on.mappings().get(entry.getKey());
            boolean bone = isModelPart(before);
            if (bone) {
                bones++;
                assertEquals(SharedModelPartIcon.KEY, icon(after));
                assertTrue(on.files().contains("textures/items/" + SharedModelPartIcon.KEY + ".png"));
                assertFalse(on.files().contains("textures/items/" + icon(before) + ".png"));
            } else {
                assertEquals(icon(before), icon(after), entry.getKey());
                assertEquals(off.iconPixels(icon(before)), on.iconPixels(icon(after)), entry.getKey());
            }
        }
        assertEquals(3, bones);
    }

    @Test
    void theSameInputGivesTheSameZipBytes() throws Exception {
        Path java = fixture();
        Converted first = convert(java, true, "first");
        Converted second = convert(java, true, "second");
        assertArrayEquals(Files.readAllBytes(first.zip()), Files.readAllBytes(second.zip()));
    }

    @Test
    void theSettingOnWritesTheLeanZipLayoutAndOffKeepsTheOldOne() throws Exception {
        Path java = fixture();
        assertEquals(0x08, firstLocalHeaderFlag(convert(java, false, "off").zip()) & 0x08, "data descriptor");
        assertEquals(0, firstLocalHeaderFlag(convert(java, true, "on").zip()) & 0x08, "sizes in the header");
    }

    @Test
    void realPackWhenNamed() throws Exception {
        String pack = System.getProperty("rspm.equivalence.pack");
        org.junit.jupiter.api.Assumptions.assumeTrue(pack != null && !pack.isBlank(),
                "set -Drspm.equivalence.pack to compare a real merged Java pack");
        Path java = Path.of(pack);
        Converted off = convert(java, false, "real-off");
        Converted on = convert(java, true, "real-on");
        assertEquivalent(off, on);
        System.out.println("[equivalence] " + off.attachables().size() + " attachables, "
                + off.files().size() + " -> " + on.files().size() + " files, zip "
                + Files.size(off.zip()) + " -> " + Files.size(on.zip()) + " bytes");
    }

    // ------------------------------------------------------------------ comparison

    private static void assertEquivalent(Converted off, Converted on) throws IOException {
        Map<String, JsonObject> offAttachables = off.attachables();
        Map<String, JsonObject> onAttachables = on.attachables();
        assertEquals(offAttachables.keySet(), onAttachables.keySet(), "attachable identifiers");
        for (String identifier : offAttachables.keySet()) {
            assertEquals(off.resolve(offAttachables.get(identifier)), on.resolve(onAttachables.get(identifier)),
                    identifier);
        }

        // Every file an entity bundle brought in is there, says the same, and its textures have the
        // same pixels.
        for (String name : off.files()) {
            if (!isBundleFile(name)) continue;
            Path before = off.root().resolve(name);
            Path after = on.root().resolve(name);
            if (!Files.isRegularFile(after) && name.endsWith(".png")) {
                // An exact duplicate the texture pass removed: nothing may still name it.
                String stem = name.substring(0, name.length() - ".png".length());
                for (String other : on.files())
                    assertFalse(new String(Files.readAllBytes(on.root().resolve(other)), StandardCharsets.ISO_8859_1)
                            .contains(stem), stem + " is still named in " + other);
                continue;
            }
            assertTrue(Files.isRegularFile(after), name);
            if (name.endsWith(".png")) {
                assertEquals(Pixels.of(before), Pixels.of(after), name);
            } else if (name.endsWith(".json") && JsonMinifier.isStrictJson(before)) {
                assertEquals(off.resolveJson(Files.readString(before)), on.resolveJson(Files.readString(after)), name);
            } else {
                assertArrayEquals(Files.readAllBytes(before), Files.readAllBytes(after), name);
            }
        }

        // Bundle JSON is minified token for token: a duplicate key survives.
        for (String name : off.files()) {
            if (!name.startsWith("render_controllers/") || !name.endsWith(".json")) continue;
            assertArrayEquals(JsonMinifier.minify(Files.readAllBytes(off.root().resolve(name))),
                    Files.readAllBytes(on.root().resolve(name)), name);
        }

        // Mappings: equal apart from the icon of model parts, which the icon test checks.
        assertEquals(off.mappings().keySet(), on.mappings().keySet());
        for (String identifier : off.mappings().keySet()) {
            JsonObject before = off.mappings().get(identifier).deepCopy();
            JsonObject after = on.mappings().get(identifier).deepCopy();
            if (isModelPart(before)) {
                before.getAsJsonObject("bedrock_options").remove("icon");
                after.getAsJsonObject("bedrock_options").remove("icon");
            }
            assertEquals(before, after, identifier);
        }
    }

    /** The definitions BaseItemResolver.isFreeMinecraftModelsBone picks, as their mapping names them. */
    private static boolean isModelPart(JsonObject mapping) {
        if (!mapping.has("model")) return false;
        String model = mapping.get("model").getAsString();
        if (!model.startsWith("freeminecraftmodels:")) return false;
        String path = model.substring("freeminecraftmodels:".length());
        return path.contains("/") && !path.startsWith("display/") && !path.startsWith("particle/");
    }

    private static String icon(JsonObject mapping) {
        return mapping.getAsJsonObject("bedrock_options").get("icon").getAsString();
    }

    private static boolean isBundleFile(String name) {
        if (name.startsWith("attachables/") || name.startsWith("textures/items/")) return false;
        if (name.equals("manifest.json") || name.equals("rspm_artifact_set.json") || name.equals("pack_icon.png")
                || name.equals("textures/item_texture.json")) return false;
        String file = name.substring(name.lastIndexOf('/') + 1);
        // The converter's own per-model files are named after an 8-character hash.
        if ((name.startsWith("models/entity/") || name.startsWith("animations/"))
                && file.matches("[a-p][0-9a-f]{7}\\..*")) return false;
        return !name.startsWith("textures/entity/") || !file.equals("atlas.png");
    }

    record Converted(Path zip, Path root, List<String> files, Path mappingsFile,
                             Map<String, Map<String, String>> cache) {
        Converted(Path zip, Path root, List<String> files, Path mappingsFile) {
            this(zip, root, files, mappingsFile, new HashMap<>());
        }

        Map<String, JsonObject> attachables() throws IOException {
            Map<String, JsonObject> byIdentifier = new TreeMap<>();
            for (String name : files) {
                if (!name.startsWith("attachables/")) continue;
                JsonObject description = JsonParser.parseString(Files.readString(root.resolve(name))).getAsJsonObject()
                        .getAsJsonObject("minecraft:attachable").getAsJsonObject("description");
                byIdentifier.put(description.get("identifier").getAsString(), description);
            }
            return byIdentifier;
        }

        Map<String, JsonObject> mappings() throws IOException {
            Map<String, JsonObject> byIdentifier = new TreeMap<>();
            JsonObject items = JsonParser.parseString(Files.readString(mappingsFile)).getAsJsonObject()
                    .getAsJsonObject("items");
            for (Map.Entry<String, JsonElement> base : items.entrySet())
                for (JsonElement definition : base.getValue().getAsJsonArray()) {
                    JsonObject object = definition.getAsJsonObject().deepCopy();
                    object.addProperty("rspm_test_base", base.getKey());
                    byIdentifier.put(object.get("bedrock_identifier").getAsString(), object);
                }
            return byIdentifier;
        }

        List<Integer> iconPixels(String key) throws IOException {
            JsonObject itemTexture = JsonParser.parseString(Files.readString(root.resolve("textures/item_texture.json")))
                    .getAsJsonObject().getAsJsonObject("texture_data");
            String path = itemTexture.getAsJsonObject(key).get("textures").getAsString();
            return Pixels.of(root.resolve(path + ".png"));
        }

        /** An attachable description with every reference replaced by what it resolves to. */
        String resolve(JsonObject description) throws IOException {
            JsonObject resolved = description.deepCopy();
            resolved.remove("identifier");
            // An identifier the pack does not define is the game's own (armor geometry, for one)
            // and has to be named the same on both sides.
            JsonObject geometry = resolved.getAsJsonObject("geometry");
            Map<String, String> geometries = geometries();
            for (String key : new ArrayList<>(geometry.keySet())) {
                String identifier = geometry.get(key).getAsString();
                geometry.addProperty(key, geometries.getOrDefault(identifier, "not in pack: " + identifier));
            }
            JsonObject animations = resolved.getAsJsonObject("animations");
            if (animations != null) {
                Map<String, String> bodies = animationBodies();
                for (String key : new ArrayList<>(animations.keySet())) {
                    String identifier = animations.get(key).getAsString();
                    animations.addProperty(key, bodies.getOrDefault(identifier, "not in pack: " + identifier));
                }
            }
            return resolveJson(COMPACT.toJson(resolved));
        }

        /** JSON text with each string that names a texture of this pack replaced by its pixels. */
        String resolveJson(String json) throws IOException {
            return COMPACT.toJson(resolveTextures(JsonParser.parseString(json)));
        }

        private JsonElement resolveTextures(JsonElement element) throws IOException {
            if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
                String value = element.getAsString();
                if (value.startsWith("textures/")) {
                    Path png = root.resolve(value + (value.endsWith(".png") ? "" : ".png"));
                    if (Files.isRegularFile(png)) {
                        Map<String, String> pixels = cache.computeIfAbsent("pixels", ignored -> new HashMap<>());
                        String key = png.toString();
                        if (!pixels.containsKey(key)) {
                            List<Integer> argb = Pixels.of(png);
                            pixels.put(key, "pixels:" + argb.hashCode() + ":" + argb.size());
                        }
                        return new JsonPrimitive(pixels.get(key));
                    }
                }
                return element;
            }
            if (element.isJsonArray()) {
                JsonArray copy = new JsonArray();
                for (JsonElement child : element.getAsJsonArray()) copy.add(resolveTextures(child));
                return copy;
            }
            if (element.isJsonObject()) {
                JsonObject copy = new JsonObject();
                for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet())
                    copy.add(entry.getKey(), resolveTextures(entry.getValue()));
                return copy;
            }
            return element;
        }

        private Map<String, String> geometries() throws IOException {
            if (cache.containsKey("geometries")) return cache.get("geometries");
            Map<String, String> byIdentifier = new HashMap<>();
            cache.put("geometries", byIdentifier);
            for (String name : files) {
                if (!name.startsWith("models/") || !name.endsWith(".json")) continue;
                JsonElement root = parse(name);
                if (root == null || !root.isJsonObject() || !root.getAsJsonObject().has("minecraft:geometry")) continue;
                for (JsonElement geometry : root.getAsJsonObject().getAsJsonArray("minecraft:geometry")) {
                    JsonObject body = geometry.getAsJsonObject().deepCopy();
                    String identifier = body.getAsJsonObject("description").remove("identifier").getAsString();
                    String formatVersion = root.getAsJsonObject().get("format_version").getAsString();
                    byIdentifier.put(identifier, formatVersion + "|" + COMPACT.toJson(body));
                }
            }
            return byIdentifier;
        }

        private Map<String, String> animationBodies() throws IOException {
            if (cache.containsKey("animations")) return cache.get("animations");
            Map<String, String> byIdentifier = new HashMap<>();
            cache.put("animations", byIdentifier);
            for (String name : files) {
                if (!name.startsWith("animations/") || !name.endsWith(".json")) continue;
                JsonElement root = parse(name);
                if (root == null || !root.isJsonObject() || !root.getAsJsonObject().has("animations")) continue;
                String formatVersion = root.getAsJsonObject().get("format_version").getAsString();
                for (Map.Entry<String, JsonElement> animation : root.getAsJsonObject().getAsJsonObject("animations").entrySet())
                    byIdentifier.put(animation.getKey(), formatVersion + "|" + COMPACT.toJson(animation.getValue()));
            }
            return byIdentifier;
        }

        private JsonElement parse(String name) throws IOException {
            try {
                return JsonParser.parseString(Files.readString(root.resolve(name)));
            } catch (RuntimeException notJson) {
                return null;
            }
        }
    }

    /** ARGB pixels of a PNG, with width and height in front. */
    private static final class Pixels {
        static List<Integer> of(Path png) throws IOException {
            BufferedImage image = ImageIO.read(png.toFile());
            List<Integer> argb = new ArrayList<>(image.getWidth() * image.getHeight() + 2);
            argb.add(image.getWidth());
            argb.add(image.getHeight());
            for (int y = 0; y < image.getHeight(); y++)
                for (int x = 0; x < image.getWidth(); x++)
                    argb.add(image.getRGB(x, y));
            return argb;
        }
    }

    // ------------------------------------------------------------------ conversion

    private Converted convert(Path java, boolean optimize, String name) throws IOException {
        return convert(directory, java, optimize, name);
    }

    /** Converts {@code java} into {@code directory/out-<name>} and unzips the Bedrock pack. */
    static Converted convert(Path directory, Path java, boolean optimize, String name) throws IOException {
        File out = Files.createDirectories(directory.resolve("out-" + name)).toFile();
        MixerLogger silent = new MixerLogger() {
            @Override public void info(String message) { }
            @Override public void warn(String message) { }
            @Override public void collision(String message) { }
        };
        BedrockConverterContext context = new BedrockConverterContext() {
            @Override public MixerLogger logger() { return silent; }
            @Override public String pluginVersion() { return "equivalence"; }
            @Override public boolean isBedrockTargetPresent() { return true; }
            @Override public boolean isBedrockConversionEnabled() { return true; }
            @Override public boolean isPackOptimizationEnabled() { return optimize; }
            @Override public void deployMappingsIfNeeded(File mappingsFile) { }
            @Override public File previousMappingsFile() { return null; }
        };
        assertTrue(BedrockConversion.generate(java.toFile(), out, context));
        waitForCleanup(out.toPath());

        Path zip = out.toPath().resolve(BedrockConversion.BEDROCK_PACK_NAME + ".zip");
        return unzip(zip, Files.createDirectories(directory.resolve("unzipped-" + name)),
                out.toPath().resolve(BedrockConversion.GEYSER_MAPPINGS_NAME));
    }

    /** Reads a Bedrock pack zip as a client does; {@code mappingsFile} may be null. */
    static Converted unzip(Path zip, Path root, Path mappingsFile) throws IOException {
        List<String> files = new ArrayList<>();
        // A streaming reader, as a client that does not seek to the central directory reads it.
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                Path target = root.resolve(entry.getName()).normalize();
                assertTrue(target.startsWith(root));
                Files.createDirectories(target.getParent());
                Files.write(target, in.readAllBytes());
                files.add(entry.getName());
            }
        }
        return new Converted(zip, root, files, mappingsFile);
    }

    private static void waitForCleanup(Path out) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (true) {
            try (Stream<Path> children = Files.list(out)) {
                if (children.noneMatch(path -> path.getFileName().toString().startsWith(AsyncDirectoryCleaner.TRASH_PREFIX)))
                    return;
            }
            assertTrue(System.nanoTime() < deadline, "Bedrock staging cleanup did not finish");
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }
    }

    private static int firstLocalHeaderFlag(Path zip) throws IOException {
        byte[] head = new byte[8];
        try (InputStream in = Files.newInputStream(zip)) {
            assertEquals(8, in.readNBytes(head, 0, 8));
        }
        assertEquals(0x04034b50, (head[0] & 0xFF) | (head[1] & 0xFF) << 8 | (head[2] & 0xFF) << 16 | (head[3] & 0xFF) << 24);
        return (head[6] & 0xFF) | (head[7] & 0xFF) << 8;
    }

    // ------------------------------------------------------------------ fixture

    /**
     * FreeMinecraftModels: a ghoul whose three bones share one item definition (two of them the
     * same cube), a wand with particles and hand poses, and an entity bundle; EliteMobs: a 3D sword
     * and a flat coin.
     */
    private Path fixture() throws IOException {
        Path pack = directory.resolve("java-" + System.nanoTime());
        write(pack.resolve("pack.mcmeta"), "{\"pack\":{\"pack_format\":84,\"description\":\"equivalence\"}}");
        png(pack.resolve("pack.png"), 0xFF336699, false);
        Path fmm = pack.resolve("assets/freeminecraftmodels");
        png(fmm.resolve("textures/entity/ghoul/skin.png"), SKIN, false);
        String cube = "{\"from\":[4,4,4],\"to\":[12,12,12]," + faces() + "}";
        String longCube = "{\"from\":[4,0,4],\"to\":[12,16,12]," + faces() + "}";
        for (String bone : List.of("head", "left_arm", "sword_arm"))
            write(fmm.resolve("models/ghoul/" + bone + ".json"), """
                    {"textures":{"0":"freeminecraftmodels:entity/ghoul/skin","particle":"freeminecraftmodels:entity/ghoul/skin"},
                     "elements":[%s],
                     "display":{"head":{"translation":[0,-6.4,0],"scale":[4,4,4]}}}
                    """.formatted(bone.equals("sword_arm") ? longCube : cube));
        StringBuilder cases = new StringBuilder();
        for (String bone : List.of("head", "left_arm", "sword_arm"))
            cases.append(cases.isEmpty() ? "" : ",").append("{\"when\":\"").append(bone).append("\",\"model\":")
                    .append("{\"tints\":[{\"type\":\"minecraft:custom_model_data\",\"index\":0,\"default\":16777215}],"
                            + "\"type\":\"minecraft:model\",\"model\":\"freeminecraftmodels:ghoul/").append(bone).append("\"}}");
        write(fmm.resolve("items/bones/ghoul.json"), "{\"model\":{\"type\":\"minecraft:select\","
                + "\"property\":\"minecraft:custom_model_data\",\"cases\":[" + cases + "]}}");

        write(fmm.resolve("models/display/wand.json"), """
                {"textures":{"0":"freeminecraftmodels:entity/ghoul/skin"},
                 "elements":[{"from":[7,0,7],"to":[9,14,9],%s}],
                 "display":{"firstperson_righthand":{"rotation":[0,-90,25],"translation":[1.13,3.2,1.13],"scale":[0.68,0.68,0.68]},
                            "thirdperson_righthand":{"rotation":[0,-90,55],"translation":[0,4,0.5],"scale":[0.85,0.85,0.85]}}}
                """.formatted(faces()));
        write(fmm.resolve("items/display/wand.json"),
                "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"freeminecraftmodels:display/wand\"}}");
        write(fmm.resolve("rspm_item_particles/display/wand.json"), """
                {"effects":{"sparkle":"fmm:wand_sparkle"},"locators":{"tip":[8.0,14.0,8.0]},"length":2.0,
                 "particle_effects":{"0":{"effect":"sparkle","locator":"tip"}}}""");

        // Entity bundle. Two textures with the same pixels in different encodings: they only become
        // byte-identical once recompressed. The second is also named in a file that is not JSON,
        // so it has to stay. One controller file is not strict JSON, one has a duplicate key, and
        // one animation has exactly the body of the items' identity head pose.
        Path bundle = fmm.resolve("rspm_bedrock_pack");
        png(bundle.resolve("textures/entity/ghoul/skin.png"), SKIN, true);
        png(bundle.resolve("textures/entity/ghoul/skin_copy.png"), SKIN, false);
        // A third encoding, named only in JSON: it can join skin.png only if it is recompressed
        // before the duplicate pass runs.
        pngWithText(bundle.resolve("textures/entity/ghoul/skin_again.png"), SKIN);
        write(bundle.resolve("materials/notes.material"), "textures/entity/ghoul/skin_copy is referenced here\n");
        write(bundle.resolve("entity/ghoul.entity.json"), """
                {
                  "format_version": "1.10.0",
                  "minecraft:client_entity": {
                    "description": {
                      "identifier": "fmm:ghoul",
                      "materials": { "default": "entity_alphatest" },
                      "textures": { "default": "textures/entity/ghoul/skin", "copy": "textures/entity/ghoul/skin_copy",
                        "again": "textures/entity/ghoul/skin_again" },
                      "geometry": { "default": "geometry.fmm.ghoul" },
                      "animations": { "idle": "animation.fmm.ghoul.idle", "same_as_item": "animation.fmm.ghoul.head" },
                      "render_controllers": [ "controller.render.fmm.ghoul" ]
                    }
                  }
                }
                """);
        write(bundle.resolve("models/entity/freeminecraftmodels/ghoul.geo.json"), """
                {
                  "format_version": "1.12.0",
                  "minecraft:geometry": [ { "description": { "identifier": "geometry.fmm.ghoul",
                    "texture_width": 16, "texture_height": 16 }, "bones": [ { "name": "root", "pivot": [ 0, 0, 0 ] } ] } ]
                }
                """);
        write(bundle.resolve("animations/ghoul.animation.json"), """
                {
                  "format_version": "1.8.0",
                  "animations": {
                    "animation.fmm.ghoul.idle": { "loop": true, "bones": { "root": { "rotation": [ 0, 1.50, 0 ] } } },
                    "animation.fmm.ghoul.head": { "loop": true, "bones": { "bone": { "position": [ 0.0, 20.0, 0.0 ],
                      "scale": [ 0.655, 0.655, 0.655 ] } } }
                  }
                }
                """);
        write(bundle.resolve("render_controllers/ghoul.render_controllers.json"), """
                {
                  "format_version": "1.8.0",
                  "render_controllers": { "controller.render.fmm.ghoul": { "geometry": "Geometry.default",
                    "materials": [ { "*": "Material.default" } ], "textures": [ "Texture.default" ],
                    "textures": [ "Texture.copy" ] } }
                }
                """);
        write(bundle.resolve("animation_controllers/ghoul.animation_controllers.json"), """
                {
                  // Bedrock reads comments; a strict reader does not, so this file is copied as is.
                  "format_version": "1.10.0",
                  "animation_controllers": {}
                }
                """);

        Path em = pack.resolve("assets/elitemobs");
        png(em.resolve("textures/gear/sword.png"), 0xFF8899AA, false);
        write(em.resolve("models/gear/sword.json"), """
                {"textures":{"0":"elitemobs:gear/sword"},
                 "elements":[{"from":[7,0,7],"to":[9,16,9],%s}],
                 "display":{"firstperson_righthand":{"rotation":[0,-90,25],"translation":[1.13,3.2,1.13],"scale":[0.68,0.68,0.68]}}}
                """.formatted(faces().replace("\"texture\":\"#0\",\"tintindex\":0", "\"texture\":\"#0\"")));
        write(em.resolve("items/gear/sword.json"),
                "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"elitemobs:gear/sword\"}}");
        png(em.resolve("textures/item/coin.png"), 0xFFFFD700, false);
        write(em.resolve("models/item/coin.json"),
                "{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\"elitemobs:item/coin\"}}");
        write(em.resolve("items/coin.json"),
                "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"elitemobs:item/coin\"}}");
        return pack;
    }

    private static String faces() {
        StringBuilder faces = new StringBuilder("\"faces\":{");
        String[] names = {"north", "south", "east", "west", "up", "down"};
        for (int i = 0; i < names.length; i++)
            faces.append(i == 0 ? "" : ",").append('"').append(names[i])
                    .append("\":{\"uv\":[0,0,8,8],\"texture\":\"#0\",\"tintindex\":0}");
        return faces.append('}').toString();
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    /** A 16x16 texture; {@code uncompressed} writes an RGBA PNG with stored deflate blocks. */
    private static void png(Path file, int colour, boolean uncompressed) throws IOException {
        Files.createDirectories(file.getParent());
        int[] argb = new int[256];
        for (int i = 0; i < argb.length; i++) argb[i] = i % 5 == 0 ? colour & 0x00FFFFFF : (i % 7 == 0 ? colour ^ 0x00101010 : colour);
        if (!uncompressed) {
            BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
            image.setRGB(0, 0, 16, 16, argb, 0, 16);
            ImageIO.write(image, "png", file.toFile());
            return;
        }
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (int y = 0; y < 16; y++) {
            raw.write(0);
            for (int x = 0; x < 16; x++) {
                int c = argb[y * 16 + x];
                raw.write(c >>> 16 & 0xFF);
                raw.write(c >>> 8 & 0xFF);
                raw.write(c & 0xFF);
                raw.write(c >>> 24);
            }
        }
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflate = new DeflaterOutputStream(idat, new Deflater(Deflater.NO_COMPRESSION))) {
            raw.writeTo(deflate);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        chunk(out, "IHDR", new byte[]{0, 0, 0, 16, 0, 0, 0, 16, 8, 6, 0, 0, 0});
        chunk(out, "IDAT", idat.toByteArray());
        chunk(out, "IEND", new byte[0]);
        Files.write(file, out.toByteArray());
    }

    /** As {@link #png} through ImageIO, with a tEXt chunk after IHDR: other bytes, the same pixels. */
    private static void pngWithText(Path file, int colour) throws IOException {
        png(file, colour, false);
        byte[] plain = Files.readAllBytes(file);
        int afterHeader = 8 + 4 + 4 + 13 + 4;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(plain, 0, afterHeader);
        chunk(out, "tEXt", "Comment\0written by an image editor".getBytes(StandardCharsets.ISO_8859_1));
        out.write(plain, afterHeader, plain.length - afterHeader);
        Files.write(file, out.toByteArray());
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[] data) {
        out.writeBytes(new byte[]{(byte) (data.length >>> 24), (byte) (data.length >>> 16),
                (byte) (data.length >>> 8), (byte) data.length});
        byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        out.writeBytes(typeBytes);
        out.writeBytes(data);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        int value = (int) crc.getValue();
        out.writeBytes(new byte[]{(byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value});
    }

    @Test
    void theFixtureReallyHasTwoEncodingsOfOneTexture() throws Exception {
        Path java = fixture();
        Path bundle = java.resolve("assets/freeminecraftmodels/rspm_bedrock_pack/textures/entity/ghoul");
        assertNotEquals(Arrays.toString(Files.readAllBytes(bundle.resolve("skin.png"))),
                Arrays.toString(Files.readAllBytes(bundle.resolve("skin_copy.png"))));
        assertEquals(Pixels.of(bundle.resolve("skin.png")), Pixels.of(bundle.resolve("skin_copy.png")));
        assertNotEquals(Arrays.toString(Files.readAllBytes(bundle.resolve("skin_copy.png"))),
                Arrays.toString(Files.readAllBytes(bundle.resolve("skin_again.png"))));
        assertEquals(Pixels.of(bundle.resolve("skin.png")), Pixels.of(bundle.resolve("skin_again.png")));
    }

    @Test
    void texturesWithEqualPixelsAreRecompressedBeforeTheDuplicatePassSoTheyShareOneFile() throws Exception {
        Path java = fixture();
        Converted off = convert(java, false, "off");
        Converted on = convert(java, true, "on");
        assertTrue(off.files().contains("textures/entity/ghoul/skin_again.png"), "different bytes without the setting");
        assertFalse(on.files().contains("textures/entity/ghoul/skin_again.png"), "one file once recompressed");
        JsonObject textures = JsonParser.parseString(Files.readString(on.root().resolve("entity/ghoul.entity.json")))
                .getAsJsonObject().getAsJsonObject("minecraft:client_entity").getAsJsonObject("description")
                .getAsJsonObject("textures");
        assertEquals("textures/entity/ghoul/skin", textures.get("again").getAsString());
        // Named in a file that is not JSON, so it stays even though its pixels are the same.
        assertTrue(on.files().contains("textures/entity/ghoul/skin_copy.png"));
    }
}
