package com.magmaguy.resourcepackmanager.bedrock.converter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BedrockEntityBundleImporterTest {
    @TempDir Path root;

    @Test
    void dismountHintsFollowFmmIdentifiersEvenWhenTheirFilesAreShortened() throws IOException {
        Path javaPack = root.resolve("input");
        Path output = root.resolve("output");
        entity(javaPack, "other", "horse");
        BedrockEntityBundleImporter.importBundles(javaPack.toFile(), output.toFile(), () -> false);
        assertFalse(Files.exists(output.resolve("texts")));

        String longId = "sled_" + "x".repeat(75);
        entity(javaPack, "freeminecraftmodels", longId);
        entity(javaPack, "freeminecraftmodels", "christmas_mount_premium");
        BedrockEntityBundleImporter.importBundles(javaPack.toFile(), output.toFile(), () -> false);
        assertFalse(Files.exists(output.resolve("entity/" + longId + ".entity.json")));
        assertEquals("[\"en_US\"]\n", Files.readString(output.resolve("texts/languages.json")));
        Path language = output.resolve("texts/en_US.lang");
        assertEquals("action.hint.exit.freeminecraftmodels:christmas_mount_premium=Sneak to dismount\n"
                + "action.hint.exit.freeminecraftmodels:" + longId + "=Sneak to dismount\n", Files.readString(language));

        Files.writeString(language, "existing=text");
        assertThrows(IOException.class, () -> BedrockEntityBundleImporter.importBundles(
                javaPack.toFile(), output.toFile(), () -> false));
        assertEquals("existing=text", Files.readString(language));
    }

    private static void entity(Path pack, String namespace, String id) throws IOException {
        Path folder = Files.createDirectories(pack.resolve("assets/" + namespace + "/rspm_bedrock_pack/entity"));
        Files.writeString(folder.resolve(id + ".entity.json"),
                "{\"minecraft:client_entity\":{\"description\":{\"identifier\":\"" + namespace + ":" + id + "\"}}}");
    }
}
