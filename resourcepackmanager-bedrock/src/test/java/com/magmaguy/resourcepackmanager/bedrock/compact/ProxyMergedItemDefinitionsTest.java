package com.magmaguy.resourcepackmanager.bedrock.compact;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.magmaguy.resourcepackmanager.bedrock.compact.CompactBedrockPackEquivalenceTest.Converted;
import com.magmaguy.resourcepackmanager.mixer.bedrock.BedrockPackMerger;
import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two backends behind a proxy, each converting its own Java pack, merged by the proxy's
 * {@link BedrockPackMerger}. Backend A has a wand and a staff that is the same model under another
 * name, so with the setting on the two share every definition; backend B has a wand of its own with
 * another third-person pose and a longer rod. Every attachable in the merged pack has to resolve to
 * what the backend that supplied it resolved it to, whichever backends have the setting on.
 */
class ProxyMergedItemDefinitionsTest {
    private static final MixerLogger SILENT = new MixerLogger() {
        @Override public void info(String message) { }
        @Override public void warn(String message) { }
        @Override public void collision(String message) { }
    };

    @TempDir
    Path directory;

    @Test
    void twoOptimisedBackendsKeepEachAttachablesOwnBodies() throws Exception {
        assertEachAttachableKeepsItsBackendsBodies(true, true);
    }

    @Test
    void anOptimisedBackendBeforeAPlainOneKeepsEachAttachablesOwnBodies() throws Exception {
        assertEachAttachableKeepsItsBackendsBodies(true, false);
    }

    @Test
    void aPlainBackendBeforeAnOptimisedOneKeepsEachAttachablesOwnBodies() throws Exception {
        assertEachAttachableKeepsItsBackendsBodies(false, true);
    }

    private void assertEachAttachableKeepsItsBackendsBodies(boolean firstOptimised, boolean secondOptimised)
            throws Exception {
        Converted first = CompactBedrockPackEquivalenceTest.convert(directory,
                javaPack("first", "[0,-90,55]", 14, true), firstOptimised, "first");
        Converted second = CompactBedrockPackEquivalenceTest.convert(directory,
                javaPack("second", "[30,-90,10]", 15, false), secondOptimised, "second");

        File mergedZip = new BedrockPackMerger(SILENT).merge(List.of(first.zip().toFile(), second.zip().toFile()),
                directory.resolve("merged.zip").toFile(), UUID.nameUUIDFromBytes(new byte[]{7}));
        assertNotNull(mergedZip);
        Converted merged = CompactBedrockPackEquivalenceTest.unzip(mergedZip.toPath(),
                Files.createDirectories(directory.resolve("unzipped-merged")), null);

        Map<String, JsonObject> fromFirst = first.attachables();
        Map<String, JsonObject> fromSecond = second.attachables();
        Map<String, JsonObject> inMerged = merged.attachables();
        Set<String> expected = new HashSet<>(fromFirst.keySet());
        expected.addAll(fromSecond.keySet());
        assertEquals(expected, inMerged.keySet());
        assertTrue(fromFirst.keySet().containsAll(fromSecond.keySet()) && fromFirst.size() > fromSecond.size(),
                "the staff is only on the first backend: " + fromFirst.keySet() + " / " + fromSecond.keySet());

        Map<String, Set<String>> definitions = definitionsByIdentifier(merged);
        for (String identifier : inMerged.keySet()) {
            Converted origin = fromSecond.containsKey(identifier) ? second : first;
            JsonObject description = inMerged.get(identifier);
            for (String referenced : referencedIdentifiers(description)) {
                Set<String> bodies = definitions.get(referenced);
                if (bodies == null) continue; // the game's own, such as armor geometry
                assertEquals(1, bodies.size(), referenced + " has several bodies in the merged pack");
            }
            assertEquals(origin.resolve(origin.attachables().get(identifier)), merged.resolve(description),
                    identifier + " resolves to what its backend gave it");
        }

        // The fixture really makes the two wands differ and the staff share with the first wand.
        for (String wand : fromSecond.keySet())
            assertNotEquals(first.resolve(fromFirst.get(wand)), second.resolve(fromSecond.get(wand)), wand);
    }

    /** Every geometry and animation identifier a file of the pack defines, with each body it gives it. */
    private static Map<String, Set<String>> definitionsByIdentifier(Converted pack) throws IOException {
        Map<String, Set<String>> bodies = new HashMap<>();
        for (String name : pack.files()) {
            if (!name.endsWith(".json") || !(name.startsWith("models/") || name.startsWith("animations/"))) continue;
            JsonObject root = JsonParser.parseString(Files.readString(pack.root().resolve(name))).getAsJsonObject();
            String format = root.get("format_version").getAsString();
            if (root.has("minecraft:geometry")) {
                for (JsonElement geometry : root.getAsJsonArray("minecraft:geometry")) {
                    JsonObject body = geometry.getAsJsonObject().deepCopy();
                    String identifier = body.getAsJsonObject("description").remove("identifier").getAsString();
                    bodies.computeIfAbsent(identifier, ignored -> new HashSet<>()).add(format + "|" + body);
                }
            }
            if (root.has("animations")) {
                for (Map.Entry<String, JsonElement> animation : root.getAsJsonObject("animations").entrySet())
                    bodies.computeIfAbsent(animation.getKey(), ignored -> new HashSet<>())
                            .add(format + "|" + animation.getValue());
            }
        }
        return bodies;
    }

    private static Set<String> referencedIdentifiers(JsonObject description) {
        Set<String> identifiers = new HashSet<>();
        for (String kind : List.of("geometry", "animations")) {
            JsonObject references = description.getAsJsonObject(kind);
            if (references == null) continue;
            for (Map.Entry<String, JsonElement> entry : references.entrySet())
                identifiers.add(entry.getValue().getAsString());
        }
        return identifiers;
    }

    /**
     * A FreeMinecraftModels wand with the given third-person rotation and rod height and, when
     * {@code withStaff}, a staff that is the same model under another name.
     */
    private Path javaPack(String name, String thirdPersonRotation, int rodHeight, boolean withStaff) throws IOException {
        Path pack = directory.resolve("java-" + name);
        write(pack.resolve("pack.mcmeta"), "{\"pack\":{\"pack_format\":84,\"description\":\"proxy\"}}");
        Path fmm = pack.resolve("assets/freeminecraftmodels");
        Files.createDirectories(fmm.resolve("textures/entity/wand"));
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(16, 16,
                java.awt.image.BufferedImage.TYPE_INT_ARGB);
        for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++) image.setRGB(x, y, 0xFF000000 | (x * 16 + y) * 0x010203);
        javax.imageio.ImageIO.write(image, "png", fmm.resolve("textures/entity/wand/skin.png").toFile());
        String model = """
                {"textures":{"0":"freeminecraftmodels:entity/wand/skin"},
                 "elements":[{"from":[7,0,7],"to":[9,%d,9],"faces":{"north":{"uv":[0,0,8,8],"texture":"#0"},
                  "south":{"uv":[0,0,8,8],"texture":"#0"},"east":{"uv":[0,0,8,8],"texture":"#0"},
                  "west":{"uv":[0,0,8,8],"texture":"#0"},"up":{"uv":[0,0,8,8],"texture":"#0"},
                  "down":{"uv":[0,0,8,8],"texture":"#0"}}}],
                 "display":{"firstperson_righthand":{"rotation":[0,-90,25],"translation":[1.13,3.2,1.13],"scale":[0.68,0.68,0.68]},
                            "thirdperson_righthand":{"rotation":%s,"translation":[0,4,0.5],"scale":[0.85,0.85,0.85]}}}
                """.formatted(rodHeight, thirdPersonRotation);
        List<String> models = withStaff ? List.of("wand", "zstaff") : List.of("wand");
        for (String item : models) {
            write(fmm.resolve("models/display/" + item + ".json"), model);
            write(fmm.resolve("items/display/" + item + ".json"),
                    "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"freeminecraftmodels:display/" + item + "\"}}");
        }
        return pack;
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }
}
