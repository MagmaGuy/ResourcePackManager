package com.magmaguy.resourcepackmanager.mixer.optimize;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.magmaguy.resourcepackmanager.mixer.engine.MixEngine;
import com.magmaguy.resourcepackmanager.mixer.engine.MixInput;
import com.magmaguy.resourcepackmanager.mixer.engine.MixOutput;
import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A whole mix of a pack in which two models each carry a copy of the same texture. */
final class DuplicateTexturesInMixTest {
    private static final String KEPT = "assets/fmm/textures/entity/goblin_a/skin.png";
    private static final String COPY = "assets/fmm/textures/entity/goblin_b/skin.png";
    private static final String MODEL_B = "assets/fmm/models/goblin_b/body.json";
    private Path root;

    @BeforeEach
    void createRoot() throws Exception {
        root = Files.createTempDirectory("rspm-shared-texture-test");
    }

    /** The mixer deletes its staging trees on a background thread, so this retries instead of failing on a race. */
    @AfterEach
    void deleteRoot() throws Exception {
        for (int attempt = 0; attempt < 50 && Files.exists(root); attempt++) {
            try (Stream<Path> paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            } catch (java.io.IOException | java.io.UncheckedIOException racing) {
                // retried below
            }
            if (Files.exists(root)) Thread.sleep(100);
        }
    }

    /** Sharing is switched off (see {@link DuplicateTextures#ENABLED}): the optimised archive keeps every copy. */
    @Test
    void optimizedArchiveKeepsEveryCopyWhileSharingIsOff() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(DuplicateTextures.ENABLED);
        MixOutput output = mix("optimized-unshared", true);

        try (ZipFile zip = new ZipFile(output.mergedZip())) {
            assertNotNull(zip.getEntry(KEPT));
            assertNotNull(zip.getEntry(COPY), "the second copy is published as the pack shipped it");
            assertEquals("fmm:entity/goblin_b/skin", textureOf(zip, MODEL_B));
            String atlas = new String(read(zip, "assets/minecraft/atlases/blocks.json"), StandardCharsets.UTF_8);
            assertTrue(atlas.contains("goblin_b/skin"), "the atlas still lists the copy: " + atlas);
        }
    }

    @Test
    void optimizedArchiveHoldsOneCopyAndBothModelsUseIt() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(DuplicateTextures.ENABLED,
                "duplicate-texture sharing is switched off; see DuplicateTextures.ENABLED");
        MixOutput output = mix("optimized", true);

        try (ZipFile zip = new ZipFile(output.mergedZip())) {
            assertNotNull(zip.getEntry(KEPT));
            assertNull(zip.getEntry(COPY), "the second copy is not published");
            assertEquals("fmm:entity/goblin_a/skin", textureOf(zip, MODEL_B));
            assertEquals("fmm:entity/goblin_a/skin", textureOf(zip, "assets/fmm/models/goblin_a/body.json"));
            String atlas = new String(read(zip, "assets/minecraft/atlases/blocks.json"), StandardCharsets.UTF_8);
            assertTrue(atlas.contains("fmm:entity/goblin_a/skin"), atlas);
            assertTrue(!atlas.contains("goblin_b/skin"), "the atlas no longer lists the removed copy: " + atlas);
        }
        // The Bedrock converter reads the merged folder, which keeps every file as the packs shipped it.
        assertTrue(Files.isRegularFile(output.mergedDir().toPath().resolve(COPY)));
        String merged = Files.readString(output.mergedDir().toPath().resolve(MODEL_B));
        assertTrue(merged.contains("fmm:entity/goblin_b/skin"), merged);
    }

    @Test
    void plainArchiveKeepsEveryCopy() throws Exception {
        MixOutput output = mix("plain", false);

        try (ZipFile zip = new ZipFile(output.mergedZip())) {
            assertNotNull(zip.getEntry(COPY));
            assertEquals("fmm:entity/goblin_b/skin", textureOf(zip, MODEL_B));
        }
    }

    private MixOutput mix(String name, boolean optimize) throws Exception {
        byte[] skin = png(0xFF336699);
        Path pack = root.resolve("pack-" + name + ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(pack))) {
            entry(zip, "pack.mcmeta", "{\"pack\":{\"pack_format\":75,\"description\":\"test\"}}".getBytes(StandardCharsets.UTF_8));
            entry(zip, KEPT, skin);
            entry(zip, COPY, skin);
            entry(zip, "assets/fmm/textures/entity/goblin_b/hat.png", png(0xFFCC2211));
            entry(zip, "assets/fmm/models/goblin_a/body.json", model("fmm:entity/goblin_a/skin"));
            entry(zip, MODEL_B, model("fmm:entity/goblin_b/skin"));
            entry(zip, "assets/minecraft/atlases/blocks.json", ("{\"sources\":["
                    + "{\"type\":\"minecraft:single\",\"resource\":\"fmm:entity/goblin_a/skin\"},"
                    + "{\"type\":\"minecraft:single\",\"resource\":\"fmm:entity/goblin_b/hat\"},"
                    + "{\"type\":\"minecraft:single\",\"resource\":\"fmm:entity/goblin_b/skin\"}]}").getBytes(StandardCharsets.UTF_8));
        }
        MixerLogger silent = new MixerLogger() {
            public void info(String message) { }
            public void warn(String message) { }
            public void collision(String message) { }
        };
        return new MixEngine(silent, () -> false).run(new MixInput(
                List.of(pack.toFile()), root.resolve(name).toFile(), root.resolve(name + "-logs").toFile(), "mixed",
                false, null, Set.of(), false, Set.of(), optimize));
    }

    private static byte[] model(String texture) {
        return ("{\"textures\":{\"0\":\"" + texture + "\"},\"elements\":[{\"from\":[0,0,0],\"to\":[16,16,16],"
                + "\"faces\":{\"north\":{\"uv\":[0,0,16,16],\"texture\":\"#0\"}}}]}").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] png(int argb) throws Exception {
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) image.setRGB(x, y, (x + y) % 3 == 0 ? argb : 0xFF000000 | x * 16);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private static void entry(ZipOutputStream zip, String name, byte[] content) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content);
        zip.closeEntry();
    }

    private static byte[] read(ZipFile zip, String name) throws Exception {
        try (InputStream in = zip.getInputStream(zip.getEntry(name))) {
            return in.readAllBytes();
        }
    }

    private static String textureOf(ZipFile zip, String model) throws Exception {
        JsonObject json = JsonParser.parseString(new String(read(zip, model), StandardCharsets.UTF_8)).getAsJsonObject();
        return json.getAsJsonObject("textures").get("0").getAsString();
    }
}
