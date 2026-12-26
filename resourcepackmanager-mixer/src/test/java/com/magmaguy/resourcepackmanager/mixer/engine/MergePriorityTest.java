package com.magmaguy.resourcepackmanager.mixer.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a client gets from the merged pack has to be what it would get from the packs loaded one above the
 * other: the higher priority wins a clash, and nothing else is lost.
 */
class MergePriorityTest {
    private static final String FONT = "assets/minecraft/font/default.json";
    private static final String TEXTURE = "assets/minecraft/textures/block/stone.png";

    @TempDir
    Path root;
    private String extension = ".zip";
    private final List<String> collisions = new ArrayList<>();

    /** The converter deletes its folders in the background, and JUnit then fails to delete the same ones. */
    @org.junit.jupiter.api.AfterEach
    void letTheStagingCleanerFinish() throws InterruptedException {
        org.junit.jupiter.api.Assertions.assertTrue(
                com.magmaguy.resourcepackmanager.mixer.engine.internal.AsyncDirectoryCleaner.awaitIdle(10_000));
    }

    @Test
    void theHigherPriorityPackDrawsACharacterBothPacksUse() throws Exception {
        // The client asks the providers of a font file from first to last and takes the first that has the glyph.
        Path merged = mix(
                Map.of(FONT, "{\"providers\":[{\"type\":\"bitmap\",\"file\":\"high:a.png\",\"chars\":[\"\\ue000\"]}]}"),
                Map.of(FONT, "{\"providers\":[{\"type\":\"bitmap\",\"file\":\"low:a.png\",\"chars\":[\"\\ue000\"]},"
                        + "{\"type\":\"bitmap\",\"file\":\"low:b.png\",\"chars\":[\"\\ue001\"]}]}"));
        List<String> files = new ArrayList<>();
        for (JsonElement provider : json(merged, FONT).getAsJsonArray("providers"))
            files.add(provider.getAsJsonObject().get("file").getAsString());
        assertEquals(List.of("high:a.png", "low:a.png", "low:b.png"), files);
    }

    @Test
    void aTextureIsNotAnimatedByTheMetadataOfThePackItReplaced() throws Exception {
        Path merged = mix(
                Map.of(TEXTURE, "high"),
                Map.of(TEXTURE, "low", TEXTURE + ".mcmeta", "{\"animation\":{\"frames\":[0,1,2,3]}}"));
        assertEquals("high", Files.readString(merged.resolve(TEXTURE)));
        assertFalse(Files.exists(merged.resolve(TEXTURE + ".mcmeta")));
    }

    @Test
    void metadataStaysWithTheTextureItCameWith() throws Exception {
        Path merged = mix(
                Map.of("assets/high/textures/other.png", "high", TEXTURE + ".mcmeta", "{\"texture\":{\"blur\":true}}"),
                Map.of(TEXTURE, "low", TEXTURE + ".mcmeta", "{\"animation\":{}}",
                        "assets/low/textures/own.png", "low", "assets/low/textures/own.png.mcmeta", "{\"animation\":{}}"));
        assertEquals("low", Files.readString(merged.resolve(TEXTURE)));
        assertTrue(json(merged, TEXTURE + ".mcmeta").has("texture"), "a higher pack may give a lower texture its metadata");
        assertTrue(Files.exists(merged.resolve("assets/low/textures/own.png.mcmeta")));
    }

    @Test
    void aSoundThatReplacesTheVanillaOneStillDoesWhenAnotherPackAddsToIt() throws Exception {
        String sounds = "assets/minecraft/sounds.json";
        Path merged = mix(
                Map.of(sounds, "{\"block.anvil.land\":{\"sounds\":[\"high:a\"]},\"entity.cow.hurt\":{\"sounds\":[\"high:b\"],\"replace\":true}}"),
                Map.of(sounds, "{\"block.anvil.land\":{\"sounds\":[\"low:a\"],\"replace\":true},\"entity.cow.hurt\":{\"sounds\":[\"low:b\"]}}"));
        JsonObject anvil = json(merged, sounds).getAsJsonObject("block.anvil.land");
        assertEquals(2, anvil.getAsJsonArray("sounds").size());
        assertTrue(anvil.has("replace") && anvil.get("replace").getAsBoolean(), "the vanilla sounds would come back");
        assertEquals("[\"high:b\"]", json(merged, sounds).getAsJsonObject("entity.cow.hurt").getAsJsonArray("sounds").toString());
    }

    @Test
    void everyStateOfACustomItemSurvivesInLegacyOverrides() throws Exception {
        // Before 1.21.4 the last override that matches wins, so the general ones have to come first.
        String bow = "assets/minecraft/models/item/bow.json";
        Path merged = mix(
                Map.of(bow, "{\"parent\":\"item/generated\",\"overrides\":["
                        + "{\"predicate\":{\"pulling\":1},\"model\":\"item/bow_pulling_0\"},"
                        + "{\"predicate\":{\"custom_model_data\":9},\"model\":\"high:nine\"}]}"),
                Map.of(bow, "{\"parent\":\"item/generated\",\"overrides\":["
                        + "{\"predicate\":{\"custom_model_data\":7},\"model\":\"low:seven\"},"
                        + "{\"predicate\":{\"custom_model_data\":7,\"pulling\":1},\"model\":\"low:seven_pulled\"},"
                        + "{\"predicate\":{\"custom_model_data\":9},\"model\":\"low:nine\"}]}"));
        List<String> models = new ArrayList<>();
        for (JsonElement override : json(merged, bow).getAsJsonArray("overrides"))
            models.add(override.getAsJsonObject().get("model").getAsString());
        assertEquals(List.of("item/bow_pulling_0", "low:seven", "low:seven_pulled", "high:nine"), models);
    }

    @Test
    void bothPacksKeepTheirItemsHoweverTheySpellTheProperty() throws Exception {
        String paper = "assets/minecraft/items/paper.json";
        Path range = mix(
                Map.of(paper, "{\"model\":{\"type\":\"minecraft:range_dispatch\",\"property\":\"minecraft:custom_model_data\","
                        + "\"entries\":[{\"threshold\":1,\"model\":{\"type\":\"minecraft:model\",\"model\":\"high:one\"}}]}}"),
                Map.of(paper, "{\"model\":{\"type\":\"range_dispatch\",\"property\":\"custom_model_data\",\"index\":0,\"scale\":1.0,"
                        + "\"entries\":[{\"threshold\":2,\"model\":{\"type\":\"model\",\"model\":\"low:two\"}}]}}"));
        assertEquals(List.of("high:one", "low:two"), leaves(json(range, paper).getAsJsonObject("model").getAsJsonArray("entries")));

        Path select = mix(
                Map.of(paper, "{\"model\":{\"type\":\"minecraft:select\",\"property\":\"minecraft:custom_model_data\","
                        + "\"cases\":[{\"when\":\"high\",\"model\":{\"type\":\"minecraft:model\",\"model\":\"high:one\"}}]}}"),
                Map.of(paper, "{\"model\":{\"type\":\"select\",\"property\":\"custom_model_data\",\"index\":0,"
                        + "\"cases\":[{\"when\":\"low\",\"model\":{\"type\":\"model\",\"model\":\"low:two\"}}]}}"));
        assertEquals(List.of("low:two", "high:one"), leaves(json(select, paper).getAsJsonObject("model").getAsJsonArray("cases")));
    }

    /** One pack goes by the number of its items, the other by a text. The other combinations are in {@link ItemLooksTest}. */
    @Test
    void packsThatTellTheirItemsApartInOtherWaysBothKeepThem() throws Exception {
        String paper = "assets/minecraft/items/paper.json";
        Map<String, String> high = Map.of(paper, "{\"model\":{\"type\":\"range_dispatch\",\"property\":\"custom_model_data\","
                + "\"entries\":[{\"threshold\":7,\"model\":{\"type\":\"model\",\"model\":\"high:seven\"}}],"
                + "\"fallback\":{\"type\":\"model\",\"model\":\"high:paper\"}}}");
        Path merged = mix(high, Map.of(paper, "{\"oversized_in_gui\":true,\"model\":{\"type\":\"select\",\"property\":\"custom_model_data\","
                + "\"cases\":[{\"when\":\"ruby\",\"model\":{\"type\":\"model\",\"model\":\"low:ruby\"}}],"
                + "\"fallback\":{\"type\":\"model\",\"model\":\"low:paper\"}}}"));
        JsonObject numbers = json(merged, paper).getAsJsonObject("model"), texts = numbers.getAsJsonObject("fallback");
        assertEquals(List.of("high:seven"), leaves(numbers.getAsJsonArray("entries")));
        assertEquals(List.of("low:ruby"), leaves(texts.getAsJsonArray("cases")));
        assertEquals("high:paper", texts.getAsJsonObject("fallback").get("model").getAsString());
        assertTrue(json(merged, paper).get("oversized_in_gui").getAsBoolean());
        assertEquals(1, collisions.stream().filter(line -> line.startsWith("Merged: ") && line.endsWith("paper.json")).count(), collisions::toString);

        collisions.clear();
        mix(high, Map.of(paper, "{\"model\":{\"type\":\"model\",\"model\":\"low:paper\"}}"));
        assertTrue(collisions.stream().noneMatch(line -> line.startsWith("Merged: ") && line.endsWith("paper.json")), "nothing of the lower pack is used");
    }

    @Test
    void entriesForAnotherNumberOfTheItemAreNotMixedIn() throws Exception {
        String stick = "assets/minecraft/items/stick.json";
        Path merged = mix(
                Map.of(stick, "{\"model\":{\"type\":\"range_dispatch\",\"property\":\"custom_model_data\",\"index\":0,"
                        + "\"entries\":[{\"threshold\":1,\"model\":{\"type\":\"model\",\"model\":\"high:one\"}}]}}"),
                Map.of(stick, "{\"model\":{\"type\":\"range_dispatch\",\"property\":\"custom_model_data\",\"index\":1,"
                        + "\"entries\":[{\"threshold\":5,\"model\":{\"type\":\"model\",\"model\":\"low:five\"}}]}}"));
        assertEquals(List.of("high:one"), leaves(json(merged, stick).getAsJsonObject("model").getAsJsonArray("entries")));
    }

    @Test
    void casesWithoutAPlainValueAreKept() throws Exception {
        String sword = "assets/minecraft/items/iron_sword.json";
        String select = "{\"model\":{\"type\":\"select\",\"property\":\"component\",\"component\":\"minecraft:custom_name\",\"cases\":[%s]}}";
        Path merged = mix(
                Map.of(sword, select.formatted("{\"when\":{\"text\":\"High\"},\"model\":{\"type\":\"model\",\"model\":\"high:one\"}}")),
                Map.of(sword, select.formatted("{\"when\":[{\"text\":\"Low\"},\"Plain\"],\"model\":{\"type\":\"model\",\"model\":\"low:one\"}}")));
        assertEquals(List.of("low:one", "low:one", "high:one"),
                leaves(json(merged, sword).getAsJsonObject("model").getAsJsonArray("cases")));
    }

    @Test
    void aFileWithTheWrongKindOfValueCostsOnlyThatFile() throws Exception {
        String paper = "assets/minecraft/items/paper.json";
        String sounds = "assets/minecraft/sounds.json";
        String dispatch = "{\"model\":{\"type\":\"range_dispatch\",\"property\":\"custom_model_data\",\"entries\":%s}}";
        Map<String, String> good = Map.of(paper, dispatch.formatted("[{\"threshold\":1,\"model\":{\"type\":\"model\",\"model\":\"good:one\"}}]"),
                sounds, "{\"a\":{\"sounds\":[\"good:a\"]}}", "assets/good/textures/a.png", "good");
        for (Map<String, String> bad : List.of(
                Map.of(paper, dispatch.formatted("[{\"threshold\":\"one\",\"model\":{}}]")), Map.of(paper, dispatch.formatted("true")),
                Map.of(paper, "{\"model\":[]}"), Map.of(sounds, "{\"a\":{\"sounds\":null}}"), Map.of(sounds, "[]"),
                Map.of("pack.mcmeta", "{\"pack\":{\"pack_format\":\"new\",\"supported_formats\":[]}}"), Map.of("pack.mcmeta", "{\"pack\":true,\"overlays\":[]}"),
                Map.of("pack.mcmeta", "{\"pack\":{\"pack_format\":46},\"overlays\":{\"entries\":true}}"),
                Map.of("assets/minecraft/atlases/blocks.json", "{\"sources\":true}"), Map.of("assets/minecraft/atlases/blocks.json", "{"))) {
            assertEquals("good", Files.readString(mix(good, bad).resolve("assets/good/textures/a.png")), bad.toString());
            Path merged = mix(bad, good);
            assertEquals("good", Files.readString(merged.resolve("assets/good/textures/a.png")), bad.toString());
            assertTrue(json(merged, "pack.mcmeta").has("pack"));
        }
    }

    /** Whatever walks through such a file runs out of stack, and newer clients refuse it. */
    @Test
    void aFileNestedTooDeepCostsOnlyThatFile() throws Exception {
        String paper = "assets/minecraft/items/paper.json";
        String texture = "assets/good/textures/a.png";
        String number = "{\"model\":{\"type\":\"range_dispatch\",\"property\":\"custom_model_data\",\"entries\":[{\"threshold\":1,"
                + "\"model\":{\"type\":\"model\",\"model\":\"%s:one\"}}]}}";
        String nested = "{\"type\":\"condition\",\"property\":\"using_item\",\"on_false\":{\"type\":\"model\",\"model\":\"bad:n\"},\"on_true\":";
        String state = "{\"model\":" + nested.repeat(50_000) + "{\"type\":\"model\",\"model\":\"bad:end\"}" + "}".repeat(50_001);
        String lists = "{\"a\":" + "[".repeat(50_000) + "]".repeat(50_000) + "}";
        for (String file : List.of(paper, "assets/minecraft/models/item/paper.json", "assets/bad/models/block/a.json", "assets/minecraft/sounds.json",
                "assets/minecraft/lang/en_us.json", "assets/minecraft/font/default.json", "assets/minecraft/atlases/blocks.json",
                "assets/minecraft/blockstates/stone.json", "assets/minecraft/equipment/gold.json", "assets/bad/textures/a.png.mcmeta", "pack.mcmeta")) {
            Map<String, String> good = Map.of(paper, number.formatted("good"), texture, "good", "assets/minecraft/sounds.json", "{\"b\":{\"sounds\":[\"good:a\"]}}");
            Map<String, String> bad = Map.of(file, file.equals(paper) ? state : lists, "assets/bad/textures/a.png", "bad");
            for (boolean first : new boolean[]{true, false}) {
                List<String> warnings = new ArrayList<>();
                Path merged = first ? mix(warnings, bad, good) : mix(warnings, good, bad);
                assertEquals("good", Files.readString(merged.resolve(texture)), file);
                assertEquals("bad", Files.readString(merged.resolve("assets/bad/textures/a.png")), file);
                assertTrue(Files.readString(merged.resolve(paper)).contains("good:one"), file);
                assertTrue(json(merged, "pack.mcmeta").has("pack"), file);
                assertTrue(warnings.stream().anyMatch(line -> line.contains(first ? "pack0" : "pack1") && line.contains(file)), warnings::toString);
            }
        }
    }

    /** Each file is as deep as a client accepts, and the two together are not. */
    @Test
    void filesThatWouldBeTooDeepTogetherAreNotJoined() throws Exception {
        String paper = "assets/minecraft/items/paper.json";
        String nested = "{\"type\":\"condition\",\"property\":\"has_component\",\"component\":\"%s\",\"on_true\":{\"type\":\"model\",\"model\":\"%s\"},\"on_false\":";
        List<Map<String, String>> packs = new ArrayList<>();
        for (String name : List.of("high", "low")) {
            StringBuilder file = new StringBuilder("{\"model\":");
            for (int i = 0; i < 253; i++) file.append(nested.formatted(name + i, name + ":" + i));
            packs.add(Map.of(paper, file.append("{\"type\":\"model\",\"model\":\"").append(name).append(":plain\"}").append("}".repeat(254)).toString()));
        }
        List<String> warnings = new ArrayList<>();
        Path merged = mix(warnings, packs.get(0), packs.get(1));
        assertEquals(JsonParser.parseString(packs.get(0).get(paper)), json(merged, paper));
        assertTrue(warnings.stream().anyMatch(line -> line.contains("pack1") && line.contains(paper) && line.contains("priorityOrder")), warnings::toString);
    }

    /** One line for each pack that loses something, whatever number of overlay folders has the file. */
    @Test
    void whatFindsNoRoomIsSaidOnceWithTheNameOfThePack() throws Exception {
        StringBuilder states = new StringBuilder(), names = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            states.append(i == 0 ? "" : ",").append("{\"when\":\"").append(i).append("\",\"model\":{\"type\":\"range_dispatch\",\"property\":\"custom_model_data\","
                    + "\"entries\":[{\"threshold\":1,\"model\":{\"type\":\"model\",\"model\":\"high:a\"}}],\"fallback\":{\"type\":\"model\",\"model\":\"high:").append(i).append("\"}}}");
            names.append(i == 0 ? "" : ",").append("{\"when\":\"n").append(i).append("\",\"model\":{\"type\":\"model\",\"model\":\"low:").append(i).append("\"}}");
        }
        String high = "{\"model\":{\"type\":\"select\",\"property\":\"block_state\",\"block_state_property\":\"level\",\"cases\":[" + states + "]}}";
        String low = "{\"model\":{\"type\":\"select\",\"property\":\"custom_model_data\",\"cases\":[" + names + "]}}";
        String metadata = "{\"pack\":{\"description\":\"\",\"min_format\":46,\"max_format\":200,\"pack_format\":46,\"supported_formats\":[46,64]},\"overlays\":{\"entries\":["
                + "{\"directory\":\"%s\",\"min_format\":46,\"max_format\":80,\"formats\":[46,80]},{\"directory\":\"%<s_new\",\"min_format\":81,\"max_format\":200,\"formats\":[81,200]}]}}";
        String light = "assets/minecraft/items/light.json", torch = "assets/minecraft/items/torch.json";
        List<String> warnings = new ArrayList<>();
        mix(warnings, Map.of("pack.mcmeta", metadata.formatted("one"), light, high, torch, high, "one/" + light, high, "one_new/" + light, high),
                Map.of("pack.mcmeta", metadata.formatted("two"), light, low, torch, low, "two/" + light, low, "two_new/" + light, low), Map.of(light, low));
        List<String> said = warnings.stream().filter(line -> line.contains("too large")).toList();
        assertEquals(2, said.size(), warnings::toString);
        assertTrue(said.get(0).startsWith("Resource pack pack1 is merged without its " + light + ", " + torch + ":"), said::toString);
        assertTrue(said.get(1).startsWith("Resource pack pack2 is merged without its " + light + ":"), said::toString);
        assertTrue(said.get(0).contains("put pack1 higher in priorityOrder in config.yml"), said::toString);
    }

    @Test
    void aFileNameThisSystemCannotStoreCostsOnlyThatFile() throws Exception {
        List<String> warnings = new ArrayList<>();
        // "a" as a file and as a folder fits nowhere, "what?.txt" and "Icon\r" not on Windows.
        Map<String, String> files = new LinkedHashMap<>();
        files.put("a", "file");
        files.put("a/b.txt", "in a folder of the same name");
        files.put("c/d.txt", "in a folder");
        files.put("c", "file of the same name");
        files.put("what?.txt", "question");
        files.put("Icon\r", "macOS");
        files.put("assets/x/textures/a.png", "kept");
        Path merged = mix(warnings, files, Map.of("assets/y/textures/b.png", "other"));
        assertEquals("kept", Files.readString(merged.resolve("assets/x/textures/a.png")));
        assertEquals("other", Files.readString(merged.resolve("assets/y/textures/b.png")));
        assertTrue(warnings.stream().anyMatch(line -> line.contains("pack0.zip") && line.contains("a/b.txt")), warnings::toString);
    }

    private static List<String> leaves(JsonArray choices) {
        List<String> models = new ArrayList<>();
        for (JsonElement choice : choices)
            models.add(choice.getAsJsonObject().getAsJsonObject("model").get("model").getAsString());
        return models;
    }

    @Test
    void theHigherPriorityPacksOwnBowIsDrawnWithItsOwnModels() throws Exception {
        // Before 1.21.4 the last override that matches wins.
        String bow = "assets/minecraft/models/item/bow.json";
        String vanilla = "{\"predicate\":{\"pulling\":1},\"model\":\"item/bow_pulling_0\"},{\"predicate\":{\"pulling\":1,\"pull\":0.9},\"model\":\"item/bow_pulling_2\"}";
        Path merged = mix(
                Map.of(bow, "{\"overrides\":[{\"predicate\":{\"pulling\":1},\"model\":\"high:drawn\"}]}"),
                Map.of(bow, "{\"overrides\":[" + vanilla + ",{\"predicate\":{\"custom_model_data\":7},\"model\":\"low:bow\"}]}"));
        List<String> order = new ArrayList<>();
        for (JsonElement override : json(merged, bow).getAsJsonArray("overrides")) order.add(override.getAsJsonObject().get("model").getAsString());
        assertEquals(List.of("item/bow_pulling_0", "item/bow_pulling_2", "high:drawn", "low:bow"), order);
    }

    @Test
    void aPackWhoseNameEndsInCapitalsIsMerged() throws Exception {
        extension = ".ZIP";
        Path merged = mix(Map.of("assets/high/textures/a.png", "high"), Map.of("assets/low/textures/a.png", "low"));
        assertTrue(Files.exists(merged.resolve("assets/high/textures/a.png")));
        assertTrue(Files.exists(merged.resolve("assets/low/textures/a.png")));
        assertFalse(Files.exists(merged.resolve("pack0.ZIP")));
    }

    @Test
    void theFolderTheServerIsInDoesNotDecideHowFilesAreJoined() throws Exception {
        root = Files.createDirectories(root.resolve("lang").resolve("items").resolve("server"));
        String model = "assets/shared/models/block/a.json";
        String text = "assets/shared/lang/en_us.json";
        Path merged = mix(Map.of(text, "{\"high\":\"high\"}", model, "{\"textures\":{\"0\":\"high:a\"}}"),
                Map.of(text, "{\"low\":\"low\"}", model, "{\"textures\":{\"1\":\"low:a\"},\"elements\":[{\"from\":[0,0,0],\"to\":[1,1,1]}]}"));
        assertFalse(json(merged, model).has("elements"), "the higher priority model is used as it is");
        assertFalse(json(merged, model).getAsJsonObject("textures").has("1"));
        assertEquals(java.util.Set.of("high", "low"), json(merged, text).keySet());
    }

    /** Mixes packs given from the highest priority to the lowest and returns the merged folder. */
    @SafeVarargs
    private Path mix(Map<String, String>... packs) throws Exception {
        return mix(new ArrayList<>(), packs);
    }

    @SafeVarargs
    private Path mix(List<String> warnings, Map<String, String>... packs) throws Exception {
        Path run = Files.createTempDirectory(root, "run");
        List<java.io.File> inputs = new ArrayList<>();
        for (Map<String, String> pack : packs) {
            Path zip = run.resolve("pack" + inputs.size() + extension);
            Map<String, String> files = new LinkedHashMap<>(pack);
            files.putIfAbsent("pack.mcmeta", "{\"pack\":{\"description\":\"\",\"min_format\":15,\"max_format\":200,"
                    + "\"pack_format\":15,\"supported_formats\":[15,64]}}");
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
                for (var file : files.entrySet()) {
                    out.putNextEntry(new ZipEntry(file.getKey()));
                    out.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                    out.closeEntry();
                }
            }
            inputs.add(zip.toFile());
        }
        MixOutput output = new MixEngine(new MixerLogger() {
            @Override public void info(String message) { }
            @Override public void warn(String message) { warnings.add(message); }
            @Override public void collision(String message) { }
        }, () -> false)
                .run(new MixInput(inputs, run.resolve("output").toFile(), run.toFile(), "merged", false));
        collisions.addAll(output.collisionLog());
        return output.mergedDir().toPath();
    }

    private static JsonObject json(Path merged, String file) throws Exception {
        return JsonParser.parseString(Files.readString(merged.resolve(file))).getAsJsonObject();
    }
}
