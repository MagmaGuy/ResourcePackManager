package com.magmaguy.resourcepackmanager.mixer.engine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Java pack the mixer publishes when {@link MixInput#optimizeJavaPack()} is on. */
final class OptimizedJavaPackTest {
    private static final String TEXTURE = "assets/test/textures/item/gem.png";
    private static final String SOUND = "assets/test/sounds/theme.ogg";
    private static final MixerLogger SILENT = new MixerLogger() {
        public void info(String message) { }
        public void warn(String message) { }
        public void collision(String message) { }
    };

    private Path root;

    @BeforeEach
    void createRoot() throws Exception {
        root = Files.createTempDirectory("rspm-optimized-pack-test");
    }

    /**
     * The mixer hands its staging trees to a background cleaner, so a file can vanish or still be
     * held while this walk runs. Retry until the tree is gone instead of failing the test on it.
     */
    @AfterEach
    void deleteRoot() throws Exception {
        for (int attempt = 0; attempt < 50 && Files.exists(root); attempt++) {
            try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            } catch (java.io.IOException | java.io.UncheckedIOException racing) {
                // retried below
            }
            if (Files.exists(root)) Thread.sleep(100);
        }
    }

    @Test
    void textureIsSmallerInTheArchiveAndPixelIdentical() throws Exception {
        byte[] texture = opaqueNoisePng();
        MixOutput output = mix(root, "out", true, pack(root, texture));

        byte[] published = read(output.mergedZip(), TEXTURE);

        assertTrue(published.length < texture.length,
                "published texture is " + published.length + " bytes, source is " + texture.length);
        assertArrayEquals(argb(texture), argb(published));
    }

    @Test
    void mergedFolderKeepsTheSourceTextureForTheBedrockConverter() throws Exception {
        byte[] texture = opaqueNoisePng();
        MixOutput output = mix(root, "out", true, pack(root, texture));

        assertArrayEquals(texture, Files.readAllBytes(output.mergedDir().toPath().resolve(TEXTURE)));
        assertArrayEquals(texture, Files.readAllBytes(output.bedrockInputDir().toPath().resolve(TEXTURE)));
    }

    @Test
    void everyFileKeepsItsContentForStreamingReaders() throws Exception {
        byte[] texture = opaqueNoisePng();
        File pack = pack(root, texture);
        MixOutput output = mix(root, "out", true, pack);

        Map<String, byte[]> streamed = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(output.mergedZip().toPath()))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                streamed.put(entry.getName(), zip.readAllBytes());
            }
        }

        assertEquals(sourceFiles(texture).keySet(), streamed.keySet());
        try (ZipFile zip = new ZipFile(output.mergedZip())) {
            for (Map.Entry<String, byte[]> file : streamed.entrySet()) {
                try (InputStream in = zip.getInputStream(zip.getEntry(file.getKey()))) {
                    assertArrayEquals(in.readAllBytes(), file.getValue(), file.getKey());
                }
            }
        }
        assertArrayEquals(Files.readAllBytes(output.mergedDir().toPath().resolve(SOUND)), streamed.get(SOUND));
        assertArrayEquals(argb(texture), argb(streamed.get(TEXTURE)));
    }

    @Test
    void archiveCarriesLessBookkeepingPerFile() throws Exception {
        File pack = pack(root, opaqueNoisePng());
        MixOutput plain = mix(root, "plain", false, pack);
        MixOutput optimized = mix(root, "optimized", true, pack);

        long textureSaving = read(plain.mergedZip(), TEXTURE).length - read(optimized.mergedZip(), TEXTURE).length;
        long totalSaving = plain.mergedZip().length() - optimized.mergedZip().length();
        int files = sourceFiles(new byte[0]).size();

        assertTrue(totalSaving >= textureSaving + 30L * files,
                "beyond the " + textureSaving + " texture bytes, " + files + " files should each shed at least"
                        + " 30 bytes of zip records, but the archive only lost " + totalSaving);
    }

    @Test
    void dataThatDoesNotCompressIsStoredAsIs() throws Exception {
        MixOutput output = mix(root, "out", true, pack(root, opaqueNoisePng()));

        try (ZipFile zip = new ZipFile(output.mergedZip())) {
            ZipEntry sound = zip.getEntry(SOUND);
            assertEquals(ZipEntry.STORED, sound.getMethod());
            assertEquals(sound.getSize(), sound.getCompressedSize());
            assertEquals(ZipEntry.DEFLATED, zip.getEntry("assets/test/models/item/gem_0.json").getMethod());
        }
    }

    @Test
    void sameInputsGiveTheSameArchiveHash() throws Exception {
        File pack = pack(root, opaqueNoisePng());

        MixOutput first = mix(root, "first", true, pack);
        MixOutput second = mix(root, "second", true, pack);

        assertEquals(first.sha1Hex(), second.sha1Hex());
        assertArrayEquals(Files.readAllBytes(first.mergedZip().toPath()),
                Files.readAllBytes(second.mergedZip().toPath()));
    }

    @Test
    void switchedOffTheArchiveMatchesWhatZipOutputStreamWrites() throws Exception {
        byte[] texture = opaqueNoisePng();
        MixOutput output = mix(root, "out", false, pack(root, texture));

        // Existing servers hand out this exact hash, so the unoptimized layout must not move.
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(expected)) {
            addInMixerOrder(zip, output.mergedDir(), "");
        }
        assertArrayEquals(expected.toByteArray(), Files.readAllBytes(output.mergedZip().toPath()));
        assertNotEquals(output.sha1Hex(), mix(root, "optimized", true, pack(root, texture)).sha1Hex());
    }

    /** Files and folders of one directory sorted together by name, folders walked in place. */
    private static void addInMixerOrder(ZipOutputStream zip, File directory, String prefix) throws Exception {
        File[] children = directory.listFiles();
        java.util.Arrays.sort(children, java.util.Comparator.comparing(File::getName));
        for (File child : children) {
            if (child.isDirectory()) {
                addInMixerOrder(zip, child, prefix + child.getName() + "/");
                continue;
            }
            ZipEntry entry = new ZipEntry(prefix + child.getName());
            entry.setTime(0L);
            zip.putNextEntry(entry);
            zip.write(Files.readAllBytes(child.toPath()));
            zip.closeEntry();
        }
    }

    private static MixOutput mix(Path root, String name, boolean optimize, File pack) throws Exception {
        return new MixEngine(SILENT, () -> false).run(new MixInput(
                List.of(pack), root.resolve(name).toFile(), root.resolve(name + "-logs").toFile(), "mixed",
                false, null, java.util.Set.of(), false, java.util.Set.of(), optimize));
    }

    private static Map<String, byte[]> sourceFiles(byte[] texture) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("pack.mcmeta", "{\"pack\":{\"pack_format\":75,\"description\":\"test\"}}".getBytes(StandardCharsets.UTF_8));
        files.put(TEXTURE, texture);
        byte[] noise = new byte[20_000];
        new Random(3).nextBytes(noise);
        files.put(SOUND, noise);
        for (int i = 0; i < 40; i++) {
            files.put("assets/test/models/item/gem_" + i + ".json",
                    ("{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\"test:item/gem\"},"
                            + "\"display\":{\"head\":{\"scale\":[" + i + ",1,1]}}}").getBytes(StandardCharsets.UTF_8));
        }
        return files;
    }

    private static File pack(Path root, byte[] texture) throws Exception {
        Path zipPath = root.resolve("source-pack.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            for (Map.Entry<String, byte[]> file : sourceFiles(texture).entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue());
                zip.closeEntry();
            }
        }
        return zipPath.toFile();
    }

    private static byte[] read(File zipFile, String name) throws Exception {
        try (ZipFile zip = new ZipFile(zipFile); InputStream in = zip.getInputStream(zip.getEntry(name))) {
            return in.readAllBytes();
        }
    }

    private static byte[] opaqueNoisePng() throws Exception {
        BufferedImage image = new BufferedImage(96, 96, BufferedImage.TYPE_INT_ARGB);
        Random random = new Random(7);
        for (int y = 0; y < 96; y++) {
            for (int x = 0; x < 96; x++) {
                image.setRGB(x, y, 0xFF000000 | (x * 2 + random.nextInt(4)) << 16
                        | (y * 2 + random.nextInt(4)) << 8 | (x + y + random.nextInt(8)));
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private static int[] argb(byte[] png) throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        return image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
    }
}
