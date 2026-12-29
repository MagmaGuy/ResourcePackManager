package com.magmaguy.resourcepackmanager.mixer.bedrock;

import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the proxy's console says when servers bring the same files. */
class BedrockPackMergerConflictsTest {
    @TempDir
    Path root;
    private final List<String> warnings = new ArrayList<>();

    @Test
    void serversThatShareTheirContentAreNotReported() throws Exception {
        merge(server("lobby", 50, "lobby"), server("survival", 50, "survival"));
        assertEquals(List.of(), warnings);
    }

    @Test
    void realConflictsAreCountedAndTheFirstThreeNamed() throws Exception {
        File lobby = server("lobby", 50, "lobby", Map.of("textures/a.png", "1", "textures/b.png", "1", "textures/c.png", "1", "textures/d.png", "1"));
        File survival = server("survival", 50, "survival", Map.of("textures/a.png", "2", "textures/b.png", "2", "textures/c.png", "2", "textures/d.png", "2"));
        merge(lobby, survival);
        assertEquals(4, warnings.size(), warnings.toString());
        // Which file comes first is up to the file system.
        for (String line : warnings.subList(0, 3))
            assertTrue(line.matches(".*'lobby'.*'survival'.* textures/[abcd]\\.png\\..*"), line);
        assertTrue(warnings.get(3).contains("4"), warnings.toString());
    }

    private void merge(File... servers) {
        File merged = new BedrockPackMerger(new MixerLogger() {
            @Override public void info(String message) { }
            @Override public void warn(String message) { warnings.add(message); }
            @Override public void collision(String message) { }
        }).merge(List.of(servers), root.resolve("merged.zip").toFile(), UUID.randomUUID());
        assertTrue(merged != null && merged.isFile(), warnings.toString());
    }

    private File server(String name, int shared, String own) throws Exception {
        return server(name, shared, own, Map.of());
    }

    /** A server's pack where the proxy puts it: in a folder with the server's name. */
    private File server(String name, int shared, String own, Map<String, String> more) throws Exception {
        Path zip = Files.createDirectories(root.resolve(name)).resolve("bedrock.zip");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            put(out, "manifest.json", "{\"header\":{\"min_engine_version\":[1,21,0]}}");
            put(out, "rspm_artifact_set.json", "{\"generationId\":\"" + name + "\"}");
            put(out, "attachables/" + own + ".json", "{}");
            StringBuilder icons = new StringBuilder(), sounds = new StringBuilder();
            for (int index = 0; index < shared; index++) {
                put(out, "attachables/shared" + index + ".json", "{\"same\":" + index + "}");
                String comma = index == 0 ? "" : ",";
                icons.append(comma).append("\"icon").append(index).append("\":{\"textures\":\"textures/items/").append(index).append("\"}");
                sounds.append(comma).append("\"sound").append(index).append("\":{\"sounds\":[\"sounds/").append(index).append("\"]}");
            }
            put(out, "textures/item_texture.json", "{\"texture_data\":{" + icons + "}}");
            put(out, "sounds/sound_definitions.json", "{\"format_version\":\"1.20.20\",\"sound_definitions\":{" + sounds + "}}");
            for (var file : more.entrySet()) put(out, file.getKey(), file.getValue());
        }
        return zip.toFile();
    }

    private static void put(ZipOutputStream out, String name, String text) throws Exception {
        out.putNextEntry(new ZipEntry(name));
        out.write(text.getBytes());
        out.closeEntry();
    }
}
