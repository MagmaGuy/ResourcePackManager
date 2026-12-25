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

    private static List<String> leaves(JsonArray choices) {
        List<String> models = new ArrayList<>();
        for (JsonElement choice : choices)
            models.add(choice.getAsJsonObject().getAsJsonObject("model").get("model").getAsString());
        return models;
    }

    /** Mixes packs given from the highest priority to the lowest and returns the merged folder. */
    @SafeVarargs
    private Path mix(Map<String, String>... packs) throws Exception {
        Path run = Files.createTempDirectory(root, "run");
        List<java.io.File> inputs = new ArrayList<>();
        for (Map<String, String> pack : packs) {
            Path zip = run.resolve("pack" + inputs.size() + ".zip");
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
        return new MixEngine(MixerLogger.SILENT, () -> false)
                .run(new MixInput(inputs, run.resolve("output").toFile(), run.toFile(), "merged", false))
                .mergedDir().toPath();
    }

    private static JsonObject json(Path merged, String file) throws Exception {
        return JsonParser.parseString(Files.readString(merged.resolve(file))).getAsJsonObject();
    }
}
