package com.magmaguy.resourcepackmanager.mixer.optimize;

import org.junit.jupiter.api.Test;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PngOptimizerTest {
    @Test
    void fewColourTruecolourImageShrinksAndKeepsEveryPixel() throws Exception {
        BufferedImage image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        int[] colours = {0xFF3A2F1B, 0xFF7C5A2E, 0xFFC9A66B, 0x80FFFFFF, 0x00000000};
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                image.setRGB(x, y, colours[(x / 7 + y / 5) % colours.length]);
            }
        }
        byte[] original = png(image);

        byte[] optimized = PngOptimizer.optimize(original);

        assertTrue(optimized.length < original.length,
                "a five-colour RGBA image must come out smaller, was " + original.length
                        + " bytes and is " + optimized.length);
        assertArrayEquals(argb(original), argb(optimized), "every pixel must decode to the same ARGB value");
    }

    @Test
    void colourHiddenUnderTransparentPixelsSurvives() throws Exception {
        BufferedImage image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 32; y++) {
            for (int x = 0; x < 32; x++) {
                // Fully transparent pixels that still carry three different colours.
                image.setRGB(x, y, x < 16 ? 0x00FF0000 : y < 16 ? 0x0000FF00 : 0x00123456);
            }
        }
        image.setRGB(5, 5, 0xFFFFFFFF);
        byte[] original = png(image);

        byte[] optimized = PngOptimizer.optimize(original);

        assertTrue(optimized.length < original.length);
        int[] pixels = argb(optimized);
        assertEquals(0x00FF0000, pixels[0]);
        assertEquals(0x0000FF00, pixels[31]);
        assertEquals(0x00123456, pixels[31 * 32 + 31]);
        assertArrayEquals(argb(original), pixels);
    }

    @Test
    void twoColourImageIsStoredAtOneBitPerPixel() throws Exception {
        // Noise, so the pixel data cannot shrink below one bit per pixel in any encoding. The odd
        // width leaves unused bits at the end of every packed row.
        BufferedImage image = new BufferedImage(203, 64, BufferedImage.TYPE_INT_ARGB);
        Random random = new Random(11);
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 203; x++) image.setRGB(x, y, random.nextBoolean() ? 0xFF101010 : 0x00000000);
        }
        byte[] original = png(image);

        byte[] optimized = PngOptimizer.optimize(original);

        assertEquals(1, optimized[24], "bit depth");
        assertEquals(3, optimized[25], "colour type: indexed");
        assertArrayEquals(argb(original), argb(optimized));
    }

    @Test
    void imageWithMoreThan256ColoursStaysExact() throws Exception {
        BufferedImage image = noisyGradient(BufferedImage.TYPE_INT_ARGB, true);
        byte[] original = png(image);

        byte[] optimized = PngOptimizer.optimize(original);

        assertTrue(optimized.length <= original.length);
        assertArrayEquals(argb(original), argb(optimized));
    }

    @Test
    void opaqueImageDropsItsAlphaChannel() throws Exception {
        byte[] original = png(noisyGradient(BufferedImage.TYPE_INT_ARGB, false));

        byte[] optimized = PngOptimizer.optimize(original);

        assertEquals(6, original[25], "the source is written as RGBA");
        assertEquals(2, optimized[25], "an opaque image needs no alpha channel");
        assertTrue(optimized.length < original.length);
        assertArrayEquals(argb(original), argb(optimized));
    }

    @Test
    void sameInputAlwaysGivesTheSameBytes() throws Exception {
        byte[] original = png(noisyGradient(BufferedImage.TYPE_INT_ARGB, true));

        assertArrayEquals(PngOptimizer.optimize(original), PngOptimizer.optimize(original.clone()));
    }

    @Test
    void fileThatCannotShrinkIsReturnedAsIs() throws Exception {
        byte[] once = PngOptimizer.optimize(png(noisyGradient(BufferedImage.TYPE_INT_ARGB, false)));

        assertSame(once, PngOptimizer.optimize(once));
    }

    @Test
    void sixteenBitImageIsLeftUntouched() throws Exception {
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_USHORT_GRAY);
        for (int i = 0; i < 256; i++) image.getRaster().setSample(i % 16, i / 16, 0, i * 257);
        byte[] original = png(image);

        assertEquals(16, original[24], "the fixture must really be 16-bit");
        assertSame(original, PngOptimizer.optimize(original));
    }

    @Test
    void imageAboveTheSizeLimitIsLeftUntouched() throws Exception {
        // One pixel row past 2048 x 2048. A flat colour would shrink a lot if it were processed.
        byte[] original = png(new BufferedImage(2048, 2049, BufferedImage.TYPE_INT_ARGB));
        byte[] atLimit = png(new BufferedImage(2048, 2048, BufferedImage.TYPE_INT_ARGB));

        assertSame(original, PngOptimizer.optimize(original));
        assertTrue(PngOptimizer.optimize(atLimit).length < atLimit.length);
    }

    @Test
    void interlacedImageIsLeftUntouched() throws Exception {
        BufferedImage image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        ImageWriter writer = ImageIO.getImageWritersByFormatName("png").next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(stream);
            writer.write(null, new IIOImage(image, null, null), param);
        }
        writer.dispose();
        byte[] original = out.toByteArray();

        assertEquals(1, original[28], "the fixture must really be interlaced");
        assertSame(original, PngOptimizer.optimize(original));
    }

    @Test
    void damagedFilesAreLeftUntouched() throws Exception {
        // A file that shrinks when intact, so only the damage can be the reason it is kept.
        byte[] intact = png(noisyGradient(BufferedImage.TYPE_INT_ARGB, false));
        assertTrue(PngOptimizer.optimize(intact).length < intact.length);
        // The data chunk's checksum sits just before the 12-byte end chunk.
        byte[] flipped = intact.clone();
        flipped[flipped.length - 14] ^= 0x55;
        byte[] truncated = new byte[intact.length - 30];
        System.arraycopy(intact, 0, truncated, 0, truncated.length);
        byte[] notPng = "{\"not\":\"a png\"}".getBytes();
        byte[] empty = new byte[0];

        assertSame(flipped, PngOptimizer.optimize(flipped));
        assertSame(truncated, PngOptimizer.optimize(truncated));
        assertSame(notPng, PngOptimizer.optimize(notPng));
        assertSame(empty, PngOptimizer.optimize(empty));
    }

    @Test
    void grayscaleDecodesToEqualRedGreenAndBlue() throws Exception {
        byte[] rows = new byte[4 * (1 + 4)];
        int[] expected = new int[16];
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 4; x++) {
                int gray = y * 60 + x * 5;
                rows[y * 5 + 1 + x] = (byte) gray;
                expected[y * 4 + x] = 0xFF000000 | gray << 16 | gray << 8 | gray;
            }
        }

        PngPixels pixels = PngDecoder.decode(rawPng(4, 4, 8, 0, null, null, rows));

        assertNotNull(pixels);
        assertArrayEquals(expected, pixels.argb());
    }

    @Test
    void colourKeyMakesOnlyThatColourTransparent() {
        byte[] rows = {0, 10, 20, 30, 10, 20, 31, (byte) 200, (byte) 200, (byte) 200};
        byte[] key = {0, 10, 0, 20, 0, 30};

        PngPixels pixels = PngDecoder.decode(rawPng(3, 1, 8, 2, null, key, rows));

        assertNotNull(pixels);
        assertArrayEquals(new int[]{0x000A141E, 0xFF0A141F, 0xFFC8C8C8}, pixels.argb());
    }

    @Test
    void indexedSourceWithPartialTransparencyDecodesPerEntry() {
        byte[] palette = {(byte) 255, 0, 0, 0, (byte) 255, 0, 0, 0, (byte) 255};
        byte[] alpha = {0, (byte) 128};
        // Two-bit indices 0,1,2,1 packed into one byte: 00 01 10 01.
        byte[] rows = {0, 0b00011001};

        PngPixels pixels = PngDecoder.decode(rawPng(4, 1, 2, 3, palette, alpha, rows));

        assertNotNull(pixels);
        assertArrayEquals(new int[]{0x00FF0000, 0x8000FF00, 0xFF0000FF, 0x8000FF00}, pixels.argb());
    }

    @Test
    void filesTheClientWouldRejectAreNotDecoded() {
        byte[] rgba = {0, 1, 2, 3, 4};
        byte[] index = {0, 5};
        byte[] palette = {1, 2, 3};

        assertNull(PngDecoder.decode(rawPng(1, 1, 8, 6, null, new byte[]{0, 0, 0, 0, 0, 0}, rgba)),
                "a transparency chunk on an RGBA image");
        assertNull(PngDecoder.decode(rawPng(1, 1, 8, 3, palette, null, index)),
                "an index beyond the palette");
        assertNull(PngDecoder.decode(rawPng(1, 1, 8, 3, null, null, index)),
                "an indexed image without a palette");
    }

    private static BufferedImage noisyGradient(int type, boolean translucent) {
        BufferedImage image = new BufferedImage(96, 96, type);
        Random random = new Random(7);
        for (int y = 0; y < 96; y++) {
            for (int x = 0; x < 96; x++) {
                int alpha = translucent ? 64 + (x + y) % 192 : 255;
                image.setRGB(x, y, alpha << 24 | (x * 2 + random.nextInt(4)) << 16
                        | (y * 2 + random.nextInt(4)) << 8 | (x + y + random.nextInt(8)));
            }
        }
        return image;
    }

    static byte[] png(BufferedImage image) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", out));
        return out.toByteArray();
    }

    /** Decodes with the JDK's own reader, which shares no code with the optimizer. */
    static int[] argb(byte[] png) throws Exception {
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png));
        return image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
    }

    /** Builds a PNG chunk by chunk from already filtered scanlines, for cases ImageIO cannot write. */
    static byte[] rawPng(int width, int height, int depth, int colourType,
                         byte[] palette, byte[] transparency, byte[] scanlines) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        byte[] header = new byte[13];
        putInt(header, 0, width);
        putInt(header, 4, height);
        header[8] = (byte) depth;
        header[9] = (byte) colourType;
        chunk(out, "IHDR", header);
        if (palette != null) chunk(out, "PLTE", palette);
        if (transparency != null) chunk(out, "tRNS", transparency);
        Deflater deflater = new Deflater();
        deflater.setInput(scanlines);
        deflater.finish();
        byte[] buffer = new byte[scanlines.length + 64];
        int length = deflater.deflate(buffer);
        deflater.end();
        byte[] data = new byte[length];
        System.arraycopy(buffer, 0, data, 0, length);
        chunk(out, "IDAT", data);
        chunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream out, String type, byte[] data) {
        byte[] length = new byte[4];
        putInt(length, 0, data.length);
        byte[] name = type.getBytes();
        CRC32 crc = new CRC32();
        crc.update(name);
        crc.update(data);
        byte[] check = new byte[4];
        putInt(check, 0, (int) crc.getValue());
        out.writeBytes(length);
        out.writeBytes(name);
        out.writeBytes(data);
        out.writeBytes(check);
    }

    private static void putInt(byte[] buffer, int offset, int value) {
        buffer[offset] = (byte) (value >>> 24);
        buffer[offset + 1] = (byte) (value >>> 16);
        buffer[offset + 2] = (byte) (value >>> 8);
        buffer[offset + 3] = (byte) value;
    }
}
