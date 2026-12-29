package com.magmaguy.resourcepackmanager.mixer.engine;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An overlay lies above the base files of the whole merged pack, and the last overlay of the list lies on top.
 * The merge has to arrange that so that no pack's overlay hides files of a higher priority pack.
 */
class OverlayLayersTest {
    private static final String STONE = "assets/minecraft/textures/block/stone.png";
    private static final String LANG = "assets/minecraft/lang/en_us.json";

    @TempDir
    Path root;

    /** The converter deletes its folders in the background, and JUnit then fails to delete the same ones. */
    @org.junit.jupiter.api.AfterEach
    void letTheStagingCleanerFinish() throws InterruptedException {
        org.junit.jupiter.api.Assertions.assertTrue(
                com.magmaguy.resourcepackmanager.mixer.engine.internal.AsyncDirectoryCleaner.awaitIdle(10_000));
    }

    @Test
    void theHigherPriorityPacksOverlayLiesOnTop() throws Exception {
        Path merged = mix(
                pack("15,200", List.of("high_a", "high_b"), Map.of("high_a/" + STONE, "a", "high_b/" + STONE, "b")),
                pack("15,200", List.of("low"), Map.of("low/" + STONE, "low")));
        assertEquals(List.of("low", "high_a", "high_b"), overlays(merged));
    }

    @Test
    void anOverlayDoesNotHideATextureOfAHigherPriorityPack() throws Exception {
        Path merged = mix(
                pack("15,200", List.of(), Map.of(STONE, "high")),
                pack("15,200", List.of("low"), Map.of("low/" + STONE, "low", "low/" + STONE + ".mcmeta", "{\"animation\":{}}",
                        "low/assets/low/textures/own.png", "own")));
        assertEquals("high", Files.readString(merged.resolve(STONE)));
        assertFalse(Files.exists(merged.resolve("low/" + STONE)));
        assertFalse(Files.exists(merged.resolve("low/" + STONE + ".mcmeta")));
        assertEquals("own", Files.readString(merged.resolve("low/assets/low/textures/own.png")));
    }

    @Test
    void anOverlayStillReplacesItsOwnPacksAndLowerPacksFiles() throws Exception {
        Path merged = mix(
                pack("15,200", List.of("high"), Map.of(STONE, "base", "high/" + STONE, "over")),
                pack("15,200", List.of(), Map.of(STONE, "low")));
        assertEquals("base", Files.readString(merged.resolve(STONE)));
        assertEquals("over", Files.readString(merged.resolve("high/" + STONE)));
    }

    @Test
    void aListInAnOverlayKeepsTheEntriesOfTheOtherPacks() throws Exception {
        Path merged = mix(
                pack("15,200", List.of("high"), Map.of("high/" + LANG, "{\"both\":\"high\",\"high\":\"high\"}")),
                pack("15,200", List.of("low"), Map.of(LANG, "{\"both\":\"low\",\"low\":\"base\"}", "low/" + LANG, "{\"both\":\"low\",\"low\":\"over\"}")),
                pack("15,200", List.of(), Map.of(LANG, "{\"both\":\"third\",\"third\":\"third\"}")));
        // The client takes the file from the last overlay that has it.
        assertEquals("rspm_lists_1", overlays(merged).get(2));
        assertEquals("{both=high, high=high, low=over, third=third}", flat(merged, "rspm_lists_1/" + LANG));
        assertEquals("{both=low, low=base, third=third}", flat(merged, LANG));
    }

    @Test
    void eachGroupOfClientsGetsTheListsOfItsOverlays() throws Exception {
        Path merged = mix(
                pack("46,200", List.of("high"), Map.of("high/" + LANG, "{\"high\":\"over\"}")),
                pack("15,75", List.of("low"), Map.of(LANG, "{\"low\":\"base\"}", "low/" + LANG, "{\"low\":\"over\"}")));
        List<String> groups = new ArrayList<>();
        for (JsonObject entry : entries(merged)) if (entry.get("directory").getAsString().startsWith("rspm_"))
            groups.add(entry.get("min_format") + "-" + entry.get("max_format") + " " + entry.get("formats") + " "
                    + flat(merged, entry.get("directory").getAsString() + "/" + LANG));
        assertEquals(List.of(
                "46-75 {\"min_inclusive\":46,\"max_inclusive\":64} {high=over, low=over}",
                "76-200 {\"min_inclusive\":76,\"max_inclusive\":200} {high=over, low=base}"), groups);
    }

    @Test
    void oneFolderNameForDifferentClientsIsSplit() throws Exception {
        String own = "assets/low/textures/own.png";
        Path merged = mix(
                pack("15,60", List.of("overlay"), Map.of("overlay/" + STONE, "high")),
                pack("61,200", List.of("overlay"), Map.of("overlay/" + own, "low")));
        List<String> names = overlays(merged);
        assertEquals(2, names.size());
        assertEquals("overlay", names.get(1));
        assertTrue(Files.exists(merged.resolve(names.get(0)).resolve(own)));
        assertFalse(Files.exists(merged.resolve("overlay").resolve(own)));
        JsonObject split = entries(merged).get(0);
        assertEquals(61, split.get("min_format").getAsInt());
    }

    @Test
    void oneFolderNameInSeveralPacksDoesNotLiftTheLowestAboveTheMiddle() throws Exception {
        Path merged = mix(
                pack("15,200", List.of("shared"), Map.of("shared/assets/high/textures/own.png", "high")),
                pack("15,200", List.of("middle"), Map.of("middle/" + STONE, "middle")),
                pack("15,200", List.of("shared"), Map.of("shared/" + STONE, "low")));
        String shown = null;
        for (String overlay : overlays(merged))
            if (Files.exists(merged.resolve(overlay).resolve(STONE))) shown = Files.readString(merged.resolve(overlay).resolve(STONE));
        assertEquals("middle", shown);
        assertEquals("shared", overlays(merged).get(2));
    }

    @Test
    void anOverlayThatNamesThePackItselfTakesNothingAway() throws Exception {
        Path merged = mix(
                pack("15,200", List.of(), Map.of(STONE, "high")),
                pack("15,200", List.of("."), Map.of(STONE, "low", "assets/low/textures/own.png", "own")));
        assertEquals("high", Files.readString(merged.resolve(STONE)));
        assertTrue(Files.exists(merged.resolve("assets/low/textures/own.png")));
    }

    @Test
    void anOverlayWithoutAnUpperLimitStillGetsJoinedLists() throws Exception {
        Path merged = mix(
                pack("46," + Integer.MAX_VALUE, List.of("high"), Map.of("high/" + LANG, "{\"high\":\"high\"}")),
                pack("15,200", List.of(), Map.of(LANG, "{\"low\":\"low\"}")));
        assertEquals(List.of("high", "rspm_lists_1"), overlays(merged));
        assertEquals("{high=high, low=low}", flat(merged, "rspm_lists_1/" + LANG));
    }

    @Test
    void aFolderAPackListsForTwoGroupsOfClientsStaysOneFolder() throws Exception {
        String twice = "{\"pack\":{\"description\":\"\",\"min_format\":15,\"max_format\":200,\"pack_format\":15,\"supported_formats\":[15,64]},"
                + "\"overlays\":{\"entries\":[{\"directory\":\"twice\",\"formats\":[15,30],\"min_format\":15,\"max_format\":30},"
                + "{\"directory\":\"twice\",\"formats\":[40,64],\"min_format\":40,\"max_format\":200}]}}";
        Path merged = mix(
                pack("15,200", List.of("high"), Map.of("high/" + STONE, "high")),
                new Pack(twice, Map.of("twice/assets/low/textures/own.png", "own")));
        assertEquals(List.of("twice", "twice", "high"), overlays(merged));
        assertTrue(Files.exists(merged.resolve("twice/assets/low/textures/own.png")));
    }

    /** Checked in Minecraft 26.4: one such entry and the client refuses the whole pack. */
    @Test
    void anOverlayTheClientCannotReadDoesNotCostEveryoneTheMergedPack() throws Exception {
        String good = "\"min_format\":15,\"max_format\":200,\"formats\":[15,64]";
        for (String entry : List.of(
                "{\"directory\":\"sub/dir\"," + good + "}",
                "{" + good + "}",
                "null",
                "{\"directory\":\"odd\",\"min_format\":\"15\",\"max_format\":200,\"formats\":[15,64]}",
                "{\"directory\":\"odd\",\"min_format\":-3,\"max_format\":200,\"formats\":[-3,64]}",
                "{\"directory\":\"odd\",\"min_format\":90,\"max_format\":20,\"formats\":[15,64]}",
                "{\"directory\":\"odd\",\"min_format\":15,\"max_format\":200,\"formats\":[64,15]}",
                "{\"directory\":\"odd\",\"min_format\":15,\"max_format\":200,\"formats\":[]}",
                "{\"directory\":\"odd\",\"formats\":{\"min_inclusive\":65}}",
                "{\"directory\":\"odd\",\"min_format\":65}")) {
            Path merged = mix(
                    pack("15,200", List.of("fine"), Map.of("fine/" + STONE, "over")),
                    new Pack("{\"pack\":{\"description\":\"\",\"min_format\":15,\"max_format\":200,\"pack_format\":15,\"supported_formats\":[15,64]},"
                            + "\"overlays\":{\"entries\":[{\"directory\":\"own\"," + good + "}," + entry + "]}}",
                            Map.of("assets/odd/textures/own.png", "own")));
            assertEquals(List.of("fine"), overlays(merged), entry);
            assertTrue(Files.exists(merged.resolve("assets/odd/textures/own.png")), entry);
        }
    }

    /**
     * Checked in Minecraft 26.4: it judges the format numbers of all entries together, and refuses the pack when
     * they do not add up. Packs from before 1.21.9 often have an open range such as 46 to 99.
     */
    @Test
    void rangesTheClientDoesNotAcceptAreWrittenTheWayItReadsThem() throws Exception {
        Map<String, String> cases = new java.util.LinkedHashMap<>();
        cases.put("\"formats\":{\"min_inclusive\":46,\"max_inclusive\":99}", "46 99 46-64");
        cases.put("\"formats\":84", "84 84 84-84");
        cases.put("\"min_format\":46,\"formats\":[46,64]", "46 64 46-64");
        cases.put("\"min_format\":42,\"max_format\":87,\"formats\":[43,64]", "42 87 42-64");
        cases.put("\"min_format\":42,\"max_format\":87,\"formats\":[42,70]", "42 87 42-64");
        cases.put("\"min_format\":70,\"max_format\":80", "70 80 70-80");
        cases.put("\"min_format\":101.1,\"max_format\":110,\"formats\":[101,110]", "101 110 101-110");
        // These are fine as they are.
        cases.put("\"min_format\":46,\"max_format\":99,\"formats\":[46,64]", "46 99 46-64");
        cases.put("\"formats\":[46,64]", "- - 46-64");
        for (var shape : cases.entrySet()) {
            Path merged = mix(
                    pack("15,200", List.of("fine"), Map.of("fine/" + STONE, "over")),
                    new Pack("{\"pack\":{\"description\":\"\",\"min_format\":15,\"max_format\":200,\"pack_format\":15,\"supported_formats\":[15,64]},"
                            + "\"overlays\":{\"entries\":[{\"directory\":\"odd\"," + shape.getKey() + "}]}}",
                            Map.of("odd/assets/odd/textures/own.png", "own")));
            JsonObject entry = entries(merged).get(0);
            assertEquals("odd", entry.get("directory").getAsString());
            JsonElement formats = entry.get("formats");
            String range = formats.isJsonArray() ? formats.getAsJsonArray().get(0) + "-" + formats.getAsJsonArray().get(1)
                    : formats.getAsJsonObject().get("min_inclusive") + "-" + formats.getAsJsonObject().get("max_inclusive");
            assertEquals(shape.getValue(), (entry.has("min_format") ? entry.get("min_format") : "-") + " "
                    + (entry.has("max_format") ? entry.get("max_format") : "-") + " " + range, shape.getKey());
        }
    }

    /** Only data packs switch features on, and a name the client does not know makes it refuse the pack. */
    @Test
    void theFeaturesAPackAsksForAreNotPassedOn() throws Exception {
        Path merged = mix(
                pack("15,200", List.of(), Map.of(STONE, "high")),
                new Pack("{\"pack\":{\"description\":\"\",\"min_format\":15,\"max_format\":200,\"pack_format\":15,\"supported_formats\":[15,64]},"
                        + "\"features\":{\"enabled\":[\"minecraft:update_1_20\"]}}", Map.of(LANG, "{}")));
        assertFalse(JsonParser.parseString(Files.readString(merged.resolve("pack.mcmeta"))).getAsJsonObject().has("features"));
    }

    private record Pack(String metadata, Map<String, String> files) { }

    private static Pack pack(String formats, List<String> overlays, Map<String, String> files) {
        int min = Integer.parseInt(formats.split(",")[0]);
        int max = Integer.parseInt(formats.split(",")[1]);
        String legacy = "\"min_format\":" + min + ",\"max_format\":" + max + ",\"formats\":[" + min + "," + Math.max(min, Math.min(64, max)) + "]";
        List<String> entries = overlays.stream().map(name -> "{\"directory\":\"" + name + "\"," + legacy + "}").toList();
        return new Pack("{\"pack\":{\"description\":\"\",\"min_format\":15,\"max_format\":200,\"pack_format\":15,\"supported_formats\":[15,64]}"
                + (entries.isEmpty() ? "" : ",\"overlays\":{\"entries\":[" + String.join(",", entries) + "]}") + "}", files);
    }

    private Path mix(Pack... packs) throws Exception {
        List<java.io.File> inputs = new ArrayList<>();
        for (Pack pack : packs) {
            Path zip = root.resolve("pack" + inputs.size() + ".zip");
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
                write(out, "pack.mcmeta", pack.metadata());
                for (var file : pack.files().entrySet()) write(out, file.getKey(), file.getValue());
            }
            inputs.add(zip.toFile());
        }
        return new MixEngine(MixerLogger.SILENT, () -> false)
                .run(new MixInput(inputs, root.resolve("output").toFile(), root.toFile(), "merged", false))
                .mergedDir().toPath();
    }

    private static void write(ZipOutputStream out, String name, String content) throws Exception {
        out.putNextEntry(new ZipEntry(name));
        out.write(content.getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
    }

    private static List<JsonObject> entries(Path merged) throws Exception {
        return JsonParser.parseString(Files.readString(merged.resolve("pack.mcmeta"))).getAsJsonObject()
                .getAsJsonObject("overlays").getAsJsonArray("entries").asList().stream().map(JsonElement::getAsJsonObject).toList();
    }

    private static List<String> overlays(Path merged) throws Exception {
        return entries(merged).stream().map(entry -> entry.get("directory").getAsString()).toList();
    }

    private static String flat(Path merged, String file) throws Exception {
        Map<String, String> values = new java.util.TreeMap<>();
        for (var entry : JsonParser.parseString(Files.readString(merged.resolve(file))).getAsJsonObject().entrySet())
            values.put(entry.getKey(), entry.getValue().getAsString());
        return values.toString();
    }
}
