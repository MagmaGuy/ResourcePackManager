package com.magmaguy.resourcepackmanager.geyserbridge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class GeyserSoundFallbackTest {
    @Test
    void copiesOriginalAudioAndNoticesWithoutReplacingDefinitionsOrOtherAssets(@TempDir Path root) throws IOException {
        Path source = root.resolve("source.mcpack");
        Path output = root.resolve("audio.zip");
        String bell = "sounds/geyser/block/bell/resonate.ogg";
        try (var zip = new ZipOutputStream(Files.newOutputStream(source))) {
            for (String name : List.of("manifest.json", "LICENSE", "mojang.md", bell, "sounds/sound_definitions.json",
                    "sounds/custom/example.ogg", "blocks.json")) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(new byte[]{1, 2, 3});
            }
        }
        GeyserSoundFallback.writeAudioPack(source, output);
        try (var zip = new ZipFile(output.toFile())) {
            assertEquals(List.of("manifest.json", "LICENSE", "mojang.md", bell),
                    zip.stream().map(ZipEntry::getName).toList());
            assertArrayEquals(new byte[]{1, 2, 3}, zip.getInputStream(zip.getEntry(bell)).readAllBytes());
        }
        byte[] first = Files.readAllBytes(output);
        GeyserSoundFallback.writeAudioPack(source, output);
        assertArrayEquals(first, Files.readAllBytes(output));
        assertThrows(IOException.class, () -> GeyserSoundFallback.writeAudioPack(root.resolve("missing"), output));
        assertArrayEquals(first, Files.readAllBytes(output));
    }
}
