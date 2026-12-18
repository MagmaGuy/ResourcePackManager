package com.magmaguy.resourcepackmanager.bedrock.compact;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BedrockPackCompactorTest {
    @TempDir
    Path directory;

    @Test
    void pngsShrinkAndKeepEveryPixelIncludingUnderTransparency() throws Exception {
        int[] pixels = pixels();
        Path png = directory.resolve("textures/entity/a/atlas.png");
        Files.createDirectories(png.getParent());
        Files.write(png, uncompressedPng(16, 16, pixels));
        long before = Files.size(png);

        BedrockPackCompactor.FileResult result = BedrockPackCompactor.recompressPngs(directory, () -> false);

        assertEquals(1, result.filesRewritten());
        assertTrue(Files.size(png) < before, Files.size(png) + " < " + before);
        BufferedImage decoded = ImageIO.read(png.toFile());
        int[] after = new int[pixels.length];
        for (int y = 0; y < 16; y++)
            for (int x = 0; x < 16; x++)
                after[y * 16 + x] = decoded.getRGB(x, y);
        assertArrayEquals(pixels, after);
    }

    @Test
    void jsonPassMinifiesValidFilesAndLeavesTheRest() throws Exception {
        Path good = directory.resolve("animations/good.animation.json");
        Path bad = directory.resolve("animations/bad.animation.json");
        Files.createDirectories(good.getParent());
        Files.writeString(good, "{\n  \"format_version\": \"1.8.0\"\n}", StandardCharsets.UTF_8);
        String badText = "{\n  // a comment Bedrock tolerates\n  \"format_version\": \"1.8.0\"\n}";
        Files.writeString(bad, badText, StandardCharsets.UTF_8);

        BedrockPackCompactor.minifyJson(directory, () -> false);

        assertEquals("{\"format_version\":\"1.8.0\"}", Files.readString(good, StandardCharsets.UTF_8));
        assertEquals(badText, Files.readString(bad, StandardCharsets.UTF_8));
    }

    @Test
    void theSharedModelPartIconIsWrittenOnceUnderItsKey() throws Exception {
        Map<String, String> icons = new LinkedHashMap<>();
        File root = directory.toFile();
        SharedModelPartIcon.ensure(root, icons);
        SharedModelPartIcon.ensure(root, icons);
        assertEquals(Map.of(SharedModelPartIcon.KEY, "textures/items/" + SharedModelPartIcon.KEY), icons);
        BufferedImage icon = ImageIO.read(directory.resolve("textures/items/" + SharedModelPartIcon.KEY + ".png").toFile());
        assertEquals(16, icon.getWidth());
        assertEquals(0, icon.getRGB(0, 0) >>> 24, "transparent corner");
    }

    /** A gradient with colour hidden under fully transparent pixels, which must survive. */
    private static int[] pixels() {
        int[] argb = new int[256];
        for (int i = 0; i < argb.length; i++) {
            int alpha = i % 3 == 0 ? 0 : 0xFF;
            argb[i] = alpha << 24 | (i * 7 & 0xFF) << 16 | (i * 3 & 0xFF) << 8 | (i & 0x0F);
        }
        return argb;
    }

    /** An RGBA PNG stored without compression, so the optimizer always finds something to save. */
    private static byte[] uncompressedPng(int width, int height, int[] argb) throws Exception {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (int y = 0; y < height; y++) {
            raw.write(0);
            for (int x = 0; x < width; x++) {
                int c = argb[y * width + x];
                raw.write(c >>> 16 & 0xFF);
                raw.write(c >>> 8 & 0xFF);
                raw.write(c & 0xFF);
                raw.write(c >>> 24);
            }
        }
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflate = new DeflaterOutputStream(idat, new Deflater(Deflater.NO_COMPRESSION))) {
            raw.writeTo(deflate);
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        png.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        byte[] header = new byte[13];
        putInt(header, 0, width);
        putInt(header, 4, height);
        header[8] = 8;
        header[9] = 6;
        chunk(png, "IHDR", header);
        chunk(png, "IDAT", idat.toByteArray());
        chunk(png, "IEND", new byte[0]);
        return png.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[] data) {
        byte[] length = new byte[4];
        putInt(length, 0, data.length);
        out.writeBytes(length);
        byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        out.writeBytes(typeBytes);
        out.writeBytes(data);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        byte[] crcBytes = new byte[4];
        putInt(crcBytes, 0, (int) crc.getValue());
        out.writeBytes(crcBytes);
    }

    private static void putInt(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }
}
