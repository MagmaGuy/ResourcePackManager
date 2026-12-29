package com.magmaguy.resourcepackmanager.mixer.bedrock;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Two backends behind a proxy each ship their item geometry and animations in one
 * {@code rspm_items_<digest>} file of each kind. The names differ, so a plain file union would keep
 * both and define shared identifiers twice; the merger makes one file of each kind instead.
 */
class BedrockPackMergerItemFilesTest {
    private static final MixerLogger SILENT = new MixerLogger() {
        @Override public void info(String message) { }
        @Override public void warn(String message) { }
        @Override public void collision(String message) { }
    };

    @TempDir
    Path directory;

    @Test
    void eachIdentifierIsDefinedOnceAndTheLaterBackendWins() throws Exception {
        File first = pack("first", Map.of(
                "models/entity/rspm_items_aaaaaaaaaaaaaaaa.geo.json", geometries("geometry.r.shared", 16, "geometry.r.first", 16),
                "animations/rspm_items_aaaaaaaaaaaaaaaa.animation.json", animations("animation.r.shared", 1.0, "animation.r.first", 2.0)));
        File second = pack("second", Map.of(
                "models/entity/rspm_items_bbbbbbbbbbbbbbbb.geo.json", geometries("geometry.r.shared", 32, "geometry.r.second", 16),
                "animations/rspm_items_bbbbbbbbbbbbbbbb.animation.json", animations("animation.r.shared", 3.0, "animation.r.second", 4.0)));

        File merged = new BedrockPackMerger(SILENT).merge(List.of(first, second),
                directory.resolve("merged.zip").toFile(), UUID.nameUUIDFromBytes(new byte[]{1}));
        assertNotNull(merged);

        Map<String, String> files = read(merged);
        List<String> geometryFiles = files.keySet().stream().filter(name -> name.startsWith("models/entity/")).toList();
        List<String> animationFiles = files.keySet().stream().filter(name -> name.startsWith("animations/")).toList();
        assertEquals(1, geometryFiles.size(), files.keySet().toString());
        assertEquals(1, animationFiles.size(), files.keySet().toString());

        Map<String, Integer> textureWidths = new LinkedHashMap<>();
        for (JsonElement geometry : JsonParser.parseString(files.get(geometryFiles.get(0))).getAsJsonObject()
                .getAsJsonArray("minecraft:geometry")) {
            JsonObject description = geometry.getAsJsonObject().getAsJsonObject("description");
            textureWidths.put(description.get("identifier").getAsString(), description.get("texture_width").getAsInt());
        }
        assertEquals(Map.of("geometry.r.shared", 32, "geometry.r.first", 16, "geometry.r.second", 16), textureWidths);

        JsonObject animations = JsonParser.parseString(files.get(animationFiles.get(0))).getAsJsonObject()
                .getAsJsonObject("animations");
        assertEquals(3, animations.size());
        assertEquals(3.0, animations.getAsJsonObject("animation.r.shared").get("animation_length").getAsDouble());
        assertEquals("1.8.0", JsonParser.parseString(files.get(animationFiles.get(0))).getAsJsonObject()
                .get("format_version").getAsString());
    }

    @Test
    void theTextsOfEveryBackendAreKept() throws Exception {
        File first = pack("first", Map.of("texts/en_US.lang", "## first\naction.hint.exit.first=Sneak\nshared=first\n"));
        File second = pack("second", Map.of("texts/en_US.lang", "action.hint.exit.second=Sneak\nshared=second"));
        Map<String, String> files = read(new BedrockPackMerger(SILENT).merge(List.of(first, second),
                directory.resolve("merged.zip").toFile(), UUID.nameUUIDFromBytes(new byte[]{4})));
        List<String> lines = files.get("texts/en_US.lang").lines().toList();
        assertEquals(List.of("action.hint.exit.second=Sneak", "shared=second", "action.hint.exit.first=Sneak"), lines);
    }

    @Test
    void recognisesOnlyTheConvertersOwnMergedFiles() {
        assertEquals(true, BedrockPackMerger.isMergedItemFile("models/entity/rspm_items_0123456789abcdef.geo.json"));
        assertEquals(true, BedrockPackMerger.isMergedItemFile("animations/rspm_items_0123456789abcdef.animation.json"));
        assertEquals(false, BedrockPackMerger.isMergedItemFile("models/entity/fmm/rspm_items_x.geo.json"));
        assertEquals(false, BedrockPackMerger.isMergedItemFile("animations/ghoul.animation.json"));
        assertEquals(false, BedrockPackMerger.isMergedItemFile("attachables/rspm_items_x.json"));
        assertEquals(false, BedrockPackMerger.isMergedItemFile("animations/rspm_items_custom.animation.json"));
        assertEquals(false, BedrockPackMerger.isMergedItemFile("models/entity/rspm_items_0123456789ABCDEF.geo.json"));
        assertEquals(false, BedrockPackMerger.isMergedItemFile("models/entity/rspm_items_0123456789abcdef0.geo.json"));
    }

    @Test
    void anotherPluginsFileUnderTheSamePrefixIsCopiedAsItIs() throws Exception {
        String custom = "{\"format_version\":\"1.8.0\",\"animations\":{\"animation.other.a\":{\"loop\":true}},"
                + "\"animation_controllers\":{\"controller.animation.other\":{}}}";
        File other = pack("other", Map.of("animations/rspm_items_custom.animation.json", custom));
        File optimised = pack("optimised", Map.of(
                "animations/rspm_items_bbbbbbbbbbbbbbbb.animation.json", animations("animation.s.shared", 3.0, "animation.s.second", 4.0)));

        Map<String, String> files = read(new BedrockPackMerger(SILENT).merge(List.of(other, optimised),
                directory.resolve("merged.zip").toFile(), UUID.nameUUIDFromBytes(new byte[]{2})));

        assertEquals(custom, files.get("animations/rspm_items_custom.animation.json"));
        assertEquals(2, files.keySet().stream().filter(name -> name.startsWith("animations/")).count(), files.keySet().toString());
    }

    @Test
    void aGeneratedNameWithAnotherShapeIsCopiedAsItIs() throws Exception {
        // The generated name, but a root member the converter never writes.
        String extra = "{\"format_version\":\"1.21.0\",\"minecraft:geometry\":[" + geometry("geometry.s.extra", 16)
                + "],\"debug\":{\"note\":\"kept\"}}";
        // The generated name, but a geometry without an identifier.
        String anonymous = "{\"format_version\":\"1.21.0\",\"minecraft:geometry\":[{\"bones\":[]}]}";
        File first = pack("first", Map.of("models/entity/rspm_items_cccccccccccccccc.geo.json", extra));
        File second = pack("second", Map.of("models/entity/rspm_items_dddddddddddddddd.geo.json", anonymous,
                "models/entity/rspm_items_eeeeeeeeeeeeeeee.geo.json", geometries("geometry.s.one", 16, "geometry.s.two", 16)));

        Map<String, String> files = read(new BedrockPackMerger(SILENT).merge(List.of(first, second),
                directory.resolve("merged.zip").toFile(), UUID.nameUUIDFromBytes(new byte[]{3})));

        assertEquals(extra, files.get("models/entity/rspm_items_cccccccccccccccc.geo.json"));
        assertEquals(anonymous, files.get("models/entity/rspm_items_dddddddddddddddd.geo.json"));
        assertEquals(3, files.keySet().stream().filter(name -> name.startsWith("models/entity/")).count(), files.keySet().toString());
    }

    private static String geometries(String firstId, int firstWidth, String secondId, int secondWidth) {
        JsonArray array = new JsonArray();
        array.add(geometry(firstId, firstWidth));
        array.add(geometry(secondId, secondWidth));
        JsonObject root = new JsonObject();
        root.addProperty("format_version", "1.21.0");
        root.add("minecraft:geometry", array);
        return root.toString();
    }

    private static JsonObject geometry(String identifier, int width) {
        return JsonParser.parseString("{\"description\":{\"identifier\":\"" + identifier + "\",\"texture_width\":" + width
                + ",\"texture_height\":16},\"bones\":[{\"name\":\"bone\"}]}").getAsJsonObject();
    }

    private static String animations(String firstId, double firstLength, String secondId, double secondLength) {
        return "{\"format_version\":\"1.8.0\",\"animations\":{\"" + firstId + "\":{\"loop\":true,\"animation_length\":"
                + firstLength + "},\"" + secondId + "\":{\"loop\":true,\"animation_length\":" + secondLength + "}}}";
    }

    private File pack(String name, Map<String, String> files) throws IOException {
        File zip = directory.resolve(name + ".zip").toFile();
        Map<String, String> all = new LinkedHashMap<>(files);
        all.put("manifest.json", "{\"format_version\":2,\"header\":{\"min_engine_version\":[1,21,0]}}");
        all.put("attachables/" + name + ".json", "{\"format_version\":\"1.21.0\"}");
        try (OutputStream out = Files.newOutputStream(zip.toPath()); ZipOutputStream zipOut = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> entry : all.entrySet()) {
                zipOut.putNextEntry(new ZipEntry(entry.getKey()));
                zipOut.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zipOut.closeEntry();
            }
        }
        return zip;
    }

    private static Map<String, String> read(File zip) throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        try (ZipFile archive = new ZipFile(zip)) {
            List<? extends ZipEntry> entries = new ArrayList<>(archive.stream().toList());
            for (ZipEntry entry : entries) {
                if (entry.isDirectory()) continue;
                files.put(entry.getName(), new String(archive.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return files;
    }
}
