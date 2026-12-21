package com.magmaguy.resourcepackmanager.geyserbridge;

import org.geysermc.api.util.BedrockPlatform;
import org.geysermc.geyser.api.event.bedrock.SessionLoadResourcePacksEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineResourcePacksEvent;
import org.geysermc.geyser.api.pack.PackCodec;
import org.geysermc.geyser.api.pack.PathPackCodec;
import org.geysermc.geyser.api.pack.ResourcePack;
import org.geysermc.geyser.api.pack.option.PriorityOption;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HexFormat;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Minecraft for Windows resolves the definitions in GeyserIntegratedPack 1.1.6 but
 * rejects every bundled sound path. An audio-only pack at the bottom of the stack
 * makes the same paths resolvable without replacing Geyser or overriding server packs.
 * Build it from the installed pack at pack discovery, never on a player's network thread.
 */
final class GeyserSoundFallback {
    private static final UUID INTEGRATED = UUID.fromString("2254393d-8430-45b0-838a-bd397828c765");
    private static final String SHA256 = "ac53824c228ca9c330769611170a881b982ccf6d033b8c84d71d671d85b51f17";
    private static final String MANIFEST = """
            {"format_version":2,"header":{
              "name":"Geyser 1.1.6 sounds","description":"Bedrock for Windows sound compatibility",
              "uuid":"894d2ec9-bec7-46b1-9af7-cf717d04783b","version":[1,0,0],"min_engine_version":[1,26,70]},
              "modules":[{"type":"resources","uuid":"3896fc7d-b6f7-453d-9f31-eb07f44bfacf","version":[1,0,0]}]}
            """;

    private final RspmGeyserBridgeExtension extension;
    private volatile Prepared prepared;

    private record Prepared(ResourcePack source, ResourcePack audio) {}

    GeyserSoundFallback(RspmGeyserBridgeExtension extension) {
        this.extension = extension;
    }

    void prepare(GeyserDefineResourcePacksEvent event) {
        prepared = null;
        try {
            for (ResourcePack pack : event.resourcePacks()) {
                if (!INTEGRATED.equals(pack.uuid()) || !(pack.codec() instanceof PathPackCodec codec)
                        || !SHA256.equals(HexFormat.of().formatHex(codec.sha256()))) continue;
                Path cache = Files.createDirectories(extension.dataFolder().resolve("cache"));
                Path audio = cache.resolve("geyser-sounds-1.1.6.zip");
                writeAudioPack(codec.path(), audio);
                prepared = new Prepared(pack, ResourcePack.create(PackCodec.path(audio)));
                return;
            }
        } catch (IOException | RuntimeException | LinkageError failure) {
            extension.logger().warning("Could not prepare Geyser's Windows sound fallback: " + failure);
        }
    }

    void register(SessionLoadResourcePacksEvent event) {
        Prepared packs = prepared;
        if (packs == null || event.connection().protocolVersion() != RspmGeyserBridgeCore.BEDROCK_26_70) return;
        try {
            BedrockPlatform platform = event.connection().platform();
            if ((platform == BedrockPlatform.WIN32 || platform == BedrockPlatform.UWP)
                    && event.resourcePacks().stream().anyMatch(pack -> pack == packs.source())) {
                event.register(packs.audio(), PriorityOption.LOWEST);
            }
        } catch (RuntimeException | LinkageError failure) {
            extension.logger().warning("Could not register Geyser's Windows sound fallback: " + failure);
        }
    }

    static void writeAudioPack(Path source, Path destination) throws IOException {
        Path temporary = Files.createTempFile(destination.getParent(), "geyser-sounds-", ".tmp");
        try {
            try (var input = new ZipFile(source.toFile());
                 var output = new ZipOutputStream(Files.newOutputStream(temporary))) {
                output.putNextEntry(entryFor("manifest.json"));
                output.write(MANIFEST.getBytes(StandardCharsets.UTF_8));
                for (var entry : input.stream().toList()) {
                    String name = entry.getName();
                    if (!(name.startsWith("sounds/geyser/") && name.endsWith(".ogg"))
                            && !name.equals("LICENSE") && !name.equals("mojang.md")) continue;
                    output.putNextEntry(entryFor(name));
                    try (var bytes = input.getInputStream(entry)) {
                        bytes.transferTo(output);
                    }
                }
            }
            Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static ZipEntry entryFor(String name) {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(0);
        return entry;
    }
}
