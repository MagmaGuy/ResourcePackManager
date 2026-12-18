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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ItemAssetSinkTest {
    @TempDir
    Path directory;

    private static final String CONTENT_GEOMETRY = "geometry\\.s\\.[a-p][0-9a-f]{11}";
    private static final String CONTENT_ANIMATION = "animation\\.s\\.[a-p][0-9a-f]{11}";

    @Test
    void geometriesThatDifferOnlyInTheirIdentifierShareOneContentIdentifier() throws Exception {
        try (ItemAssetSink sink = new ItemAssetSink(directory)) {
            String shared = sink.geometry(geometry("geometry.r.a", 16, 4.0));
            assertTrue(shared.matches(CONTENT_GEOMETRY), shared);
            assertEquals(shared, sink.geometry(geometry("geometry.r.b", 16, 4.0)));
            ItemAssetSink.Result result = sink.finish();
            assertEquals(2, result.geometries());
            assertEquals(1, result.distinctGeometries());
            JsonObject merged = read(single(result.files(), ".geo.json"));
            assertEquals(1, merged.getAsJsonArray("minecraft:geometry").size());
            assertEquals("1.21.0", merged.get("format_version").getAsString());
            assertEquals(geometry(shared, 16, 4.0).getAsJsonArray("minecraft:geometry").get(0),
                    merged.getAsJsonArray("minecraft:geometry").get(0));
        }
    }

    @Test
    void theSameBodyGetsTheSameIdentifierInEveryPackWhicheverModelBroughtItFirst() throws Exception {
        String[] identifiers = new String[2];
        String[] animations = new String[2];
        JsonElement hold = JsonParser.parseString("{\"loop\":true,\"bones\":{\"bone\":{\"rotation\":[-90.0,0,0]}}}");
        for (int run = 0; run < 2; run++) {
            try (ItemAssetSink sink = new ItemAssetSink(Files.createDirectory(directory.resolve("run" + run)))) {
                identifiers[run] = sink.geometry(geometry(run == 0 ? "geometry.r.a" : "geometry.r.z", 16, 4.0));
                animations[run] = sink.animation("1.8.0", run == 0 ? "animation.r.a.hold" : "animation.r.z.hold", hold);
            }
        }
        assertEquals(identifiers[0], identifiers[1]);
        assertEquals(animations[0], animations[1]);
        assertTrue(animations[0].matches(CONTENT_ANIMATION), animations[0]);
    }

    @Test
    void theSameBodyUnderTwoFormatVersionsGetsTwoIdentifiers() throws Exception {
        JsonElement hold = JsonParser.parseString("{\"loop\":true,\"bones\":{\"bone\":{\"rotation\":[-90.0,0,0]}}}");
        try (ItemAssetSink sink = new ItemAssetSink(directory)) {
            String older = sink.animation("1.8.0", "animation.r.a.hold", hold);
            String newer = sink.animation("1.10.0", "animation.r.b.hold", hold);
            assertNotEquals(older, newer);
            JsonObject geometry = geometry("geometry.r.a", 16, 4.0);
            JsonObject newerGeometry = geometry("geometry.r.b", 16, 4.0);
            newerGeometry.addProperty("format_version", "1.16.0");
            assertNotEquals(sink.geometry(geometry), sink.geometry(newerGeometry));
            ItemAssetSink.Result result = sink.finish();
            assertEquals(4, result.files().size(), "one file per kind and format version");
            for (Path file : result.files()) {
                JsonObject root = read(file);
                if (root.has("animations")) {
                    String format = root.get("format_version").getAsString();
                    assertEquals(java.util.Set.of(format.equals("1.8.0") ? older : newer),
                            root.getAsJsonObject("animations").keySet());
                }
            }
        }
    }

    @Test
    void aShortIdentifierNeverJoinsTwoBodies() throws Exception {
        // One character of digest: sixteen identifiers, so seventeen distinct bodies must clash.
        try (ItemAssetSink sink = new ItemAssetSink(directory, 1)) {
            java.util.Map<String, String> bodyByIdentifier = new java.util.HashMap<>();
            java.util.Set<String> own = new java.util.HashSet<>();
            for (int i = 0; i < 40; i++) {
                JsonElement body = JsonParser.parseString("{\"loop\":true,\"animation_length\":" + i + "}");
                String ownIdentifier = "animation.r.m" + i + ".hold";
                String identifier = sink.animation("1.8.0", ownIdentifier, body);
                if (identifier.equals(ownIdentifier)) own.add(identifier);
                else assertTrue(identifier.matches("animation\\.s\\.[a-p]"), identifier);
                String previous = bodyByIdentifier.putIfAbsent(identifier, body.toString());
                assertTrue(previous == null, identifier + " given to two bodies");
                // The same body again is answered with the identifier it got the first time.
                assertEquals(identifier, sink.animation("1.8.0", "animation.r.other" + i + ".hold", body));
            }
            ItemAssetSink.Result result = sink.finish();
            assertTrue(own.size() >= 40 - 16, "at most sixteen bodies get a content identifier: " + own.size());
            assertEquals(own.size(), result.identifierClashes());
            assertEquals(40, result.distinctAnimations());
            JsonObject animations = read(single(result.files(), ".animation.json")).getAsJsonObject("animations");
            assertEquals(bodyByIdentifier.keySet(), animations.keySet());
            for (String identifier : animations.keySet())
                assertEquals(bodyByIdentifier.get(identifier), animations.get(identifier).toString());
        }
    }

    @Test
    void geometriesThatDifferOnlyInTextureSizeStaySeparate() throws Exception {
        try (ItemAssetSink sink = new ItemAssetSink(directory)) {
            String small = sink.geometry(geometry("geometry.r.a", 16, 4.0));
            String large = sink.geometry(geometry("geometry.r.b", 32, 4.0));
            assertNotEquals(small, large);
            assertTrue(large.matches(CONTENT_GEOMETRY), large);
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
            assertNotEquals(sink.animation("1.8.0", "animation.a", whole), sink.animation("1.8.0", "animation.b", decimal));
        }
    }

    @Test
    void equalAnimationsShareAndEachFormatVersionGetsItsOwnFile() throws Exception {
        JsonElement head = JsonParser.parseString("{\"loop\":true,\"bones\":{\"bone\":{\"position\":[0,20.0,0]}}}");
        JsonElement hand = JsonParser.parseString("{\"loop\":true,\"bones\":{\"bone\":{\"rotation\":[-90.0,0,0]}}}");
        try (ItemAssetSink sink = new ItemAssetSink(directory)) {
            String headId = sink.animation("1.8.0", "animation.r.a.head", head);
            String handId = sink.animation("1.8.0", "animation.r.a.hold", hand);
            assertEquals(headId, sink.animation("1.8.0", "animation.r.b.head", head));
            String newerHeadId = sink.animation("1.10.0", "animation.r.c.head", head);
            assertNotEquals(headId, newerHeadId);
            ItemAssetSink.Result result = sink.finish();
            assertEquals(4, result.animations());
            assertEquals(3, result.distinctAnimations());
            List<Path> files = result.files().stream().filter(file -> file.toString().endsWith(".animation.json")).toList();
            assertEquals(2, files.size());
            JsonObject first = read(files.get(0));
            assertEquals("1.8.0", first.get("format_version").getAsString());
            assertEquals(head, first.getAsJsonObject("animations").get(headId));
            assertEquals(hand, first.getAsJsonObject("animations").get(handId));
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
