package com.magmaguy.resourcepackmanager.mixer.engine.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Bedrock pack's zip: the optimised layout, with PNG files kept byte for byte. */
class ParallelZipWriterAsIsTest {
    @TempDir
    Path directory;

    @Test
    void keepsPngBytesAndWritesTheLeanLayout() throws Exception {
        Path png = directory.resolve("icon.png");
        BufferedImage image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        for (int x = 0; x < 32; x++) image.setRGB(x, x, 0xFF00FF00);
        ImageIO.write(image, "png", png.toFile());
        Path json = directory.resolve("a.json");
        Files.writeString(json, "{\"a\":\"" + "x".repeat(500) + "\"}", StandardCharsets.UTF_8);
        List<ParallelZipWriter.Entry> entries = List.of(
                new ParallelZipWriter.Entry("a.json", json), new ParallelZipWriter.Entry("icon.png", png));

        ByteArrayOutputStream asIs = new ByteArrayOutputStream();
        ParallelZipWriter.writeOptimizedAsIs(entries, asIs, () -> false);
        ByteArrayOutputStream recompressed = new ByteArrayOutputStream();
        ParallelZipWriter.writeOptimized(entries, recompressed, () -> false);

        byte[] stored = entry(asIs.toByteArray(), "icon.png");
        assertArrayEquals(Files.readAllBytes(png), stored, "the PNG is not decoded again");
        assertFalse(java.util.Arrays.equals(Files.readAllBytes(png), entry(recompressed.toByteArray(), "icon.png")),
                "writeOptimized does recompress it, so the test image leaves room");
        assertArrayEquals(Files.readAllBytes(json), entry(asIs.toByteArray(), "a.json"));

        byte[] zip = asIs.toByteArray();
        int flag = (zip[6] & 0xFF) | (zip[7] & 0xFF) << 8;
        assertEquals(0, flag & 0x08, "sizes in the local header, no data descriptor");
        int extraLength = (zip[28] & 0xFF) | (zip[29] & 0xFF) << 8;
        assertEquals(0, extraLength, "no timestamp extra");
        assertTrue(asIs.size() < recompressed.size() + 1000);
    }

    private static byte[] entry(byte[] zip, String name) throws Exception {
        try (ZipInputStream in = new ZipInputStream(new java.io.ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                if (entry.getName().equals(name)) return in.readAllBytes();
            }
        }
        throw new AssertionError(name + " missing");
    }
}
