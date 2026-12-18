package com.magmaguy.resourcepackmanager.bedrock.compact;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ItemAssetSinkTest {
    @TempDir
    Path directory;

    @Test
    void geometriesThatDifferOnlyInTheirIdentifierShareTheFirstOne() throws Exception {
        try (ItemAssetSink sink = new ItemAssetSink(directory)) {
            assertEquals("geometry.r.a", sink.geometry(geometry("geometry.r.a", 16, 4.0)));
            assertEquals("geometry.r.a", sink.geometry(geometry("geometry.r.b", 16, 4.0)));
            ItemAssetSink.Result result = sink.finish();
            assertEquals(2, result.geometries());
            assertEquals(1, result.distinctGeometries());
            JsonObject merged = read(single(result.files(), ".geo.json"));
            assertEquals(1, merged.getAsJsonArray("minecraft:geometry").size());
            assertEquals("1.21.0", merged.get("format_version").getAsString());
            assertEquals(geometry("geometry.r.a", 16, 4.0).getAsJsonArray("minecraft:geometry").get(0),
                    merged.getAsJsonArray("minecraft:geometry").get(0));
        }
    }

    @Test
    void geometriesThatDifferOnlyInTextureSizeStaySeparate() throws Exception {
        try (ItemAssetSink sink = new ItemAssetSink(directory)) {
            assertEquals("geometry.r.a", sink.geometry(geometry("geometry.r.a", 16, 4.0)));
            assertEquals("geometry.r.b", sink.geometry(geometry("geometry.r.b", 32, 4.0)));
            ItemAssetSink.Result result = sink.finish();
            assertEquals(2, result.distinctGeometries());
            assertEquals(2, read(single(result.files(), ".geo.json")).getAsJsonArray("minecraft:geometry").size());
        }
    }

    @Test
    void numbersAreComparedAsWrittenSoOneAndOnePointZeroStaySeparate() throws Exception {
        try (ItemAssetSink sink = new ItemAssetSink(directory)) {
            JsonObject whole = JsonParser.parseString("{\"loop\":true,\"bones\":{\"bone\":{\"scale\":[1,1,2]}}}")
                    .getAsJsonObject();
            JsonObject decimal = JsonParser.parseString("{\"loop\":true,\"bones\":{\"bone\":{\"scale\":[1.0,1.0,2.0]}}}")
                    .getAsJsonObject();
            assertEquals("animation.a", sink.animation("1.8.0", "animation.a", whole));
            assertEquals("animation.b", sink.animation("1.8.0", "animation.b", decimal));
        }
    }

    @Test
    void equalAnimationsShareAndEachFormatVersionGetsItsOwnFile() throws Exception {
        JsonElement head = JsonParser.parseString("{\"loop\":true,\"bones\":{\"bone\":{\"position\":[0,20.0,0]}}}");
        JsonElement hand = JsonParser.parseString("{\"loop\":true,\"bones\":{\"bone\":{\"rotation\":[-90.0,0,0]}}}");
        try (ItemAssetSink sink = new ItemAssetSink(directory)) {
            assertEquals("animation.r.a.head", sink.animation("1.8.0", "animation.r.a.head", head));
            assertEquals("animation.r.a.hold", sink.animation("1.8.0", "animation.r.a.hold", hand));
            assertEquals("animation.r.a.head", sink.animation("1.8.0", "animation.r.b.head", head));
            assertEquals("animation.r.c.head", sink.animation("1.10.0", "animation.r.c.head", head));
            ItemAssetSink.Result result = sink.finish();
            assertEquals(4, result.animations());
            assertEquals(3, result.distinctAnimations());
            List<Path> files = result.files().stream().filter(file -> file.toString().endsWith(".animation.json")).toList();
            assertEquals(2, files.size());
            JsonObject first = read(files.get(0));
            assertEquals("1.8.0", first.get("format_version").getAsString());
            assertEquals(head, first.getAsJsonObject("animations").get("animation.r.a.head"));
            assertEquals(hand, first.getAsJsonObject("animations").get("animation.r.a.hold"));
            assertEquals(2, first.getAsJsonObject("animations").size());
        }
    }

    @Test
    void theSameDefinitionsMakeTheSameFileUnderAContentName() throws Exception {
        byte[][] bytes = new byte[2][];
        String[] names = new String[2];
        for (int run = 0; run < 2; run++) {
            Path root = Files.createDirectory(directory.resolve("run" + run));
            try (ItemAssetSink sink = new ItemAssetSink(root)) {
                sink.geometry(geometry("geometry.r.a", 16, 4.0));
                sink.geometry(geometry("geometry.r.b", 64, 2.5));
                Path file = single(sink.finish().files(), ".geo.json");
                bytes[run] = Files.readAllBytes(file);
                names[run] = file.getFileName().toString();
            }
        }
        assertArrayEquals(bytes[0], bytes[1]);
        assertEquals(names[0], names[1]);
        assertTrue(names[0].matches("rspm_items_[0-9a-f]{16}\\.geo\\.json"), names[0]);
    }

    @Test
    void closingWithoutFinishingLeavesNothingBehind() throws Exception {
        try (ItemAssetSink sink = new ItemAssetSink(directory)) {
            sink.geometry(geometry("geometry.r.a", 16, 4.0));
        }
        try (Stream<Path> files = Files.walk(directory)) {
            assertEquals(List.of(), files.filter(Files::isRegularFile).toList());
        }
    }

    @Test
    void refusesAFileThatIsNotOneGeometry() {
        try (ItemAssetSink sink = new ItemAssetSink(directory)) {
            JsonObject two = geometry("geometry.r.a", 16, 4.0);
            two.getAsJsonArray("minecraft:geometry").add(geometry("geometry.r.b", 16, 4.0)
                    .getAsJsonArray("minecraft:geometry").get(0));
            assertThrows(IllegalArgumentException.class, () -> sink.geometry(two));
            JsonObject anonymous = geometry("geometry.r.a", 16, 4.0);
            anonymous.getAsJsonArray("minecraft:geometry").get(0).getAsJsonObject()
                    .getAsJsonObject("description").remove("identifier");
            assertThrows(IllegalArgumentException.class, () -> sink.geometry(anonymous));
        }
    }

    static JsonObject geometry(String identifier, int textureSize, double cubeSize) {
        return JsonParser.parseString("""
                {"format_version":"1.21.0","minecraft:geometry":[{"description":{"identifier":"%s",
                 "visible_bounds_width":4.0,"visible_bounds_height":4.0,"visible_bounds_offset":[0,0.75,0],
                 "texture_width":%d,"texture_height":%d},
                 "bones":[{"name":"bone","binding":"q.item_slot_to_bone_name(context.item_slot)",
                  "cubes":[{"origin":[0,0,0],"size":[%s,%s,%s],"uv":{"north":{"uv":[0,0],"uv_size":[1,1]}}}]}]}]}
                """.formatted(identifier, textureSize, textureSize, cubeSize, cubeSize, cubeSize)).getAsJsonObject();
    }

    private static Path single(List<Path> files, String suffix) {
        List<Path> matching = files.stream().filter(file -> file.toString().endsWith(suffix)).toList();
        assertEquals(1, matching.size(), files.toString());
        return matching.get(0);
    }

    private static JsonObject read(Path file) throws Exception {
        return JsonParser.parseString(Files.readString(file)).getAsJsonObject();
    }
}
