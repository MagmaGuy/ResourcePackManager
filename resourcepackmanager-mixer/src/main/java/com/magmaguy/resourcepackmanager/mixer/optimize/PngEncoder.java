package com.magmaguy.resourcepackmanager.mixer.optimize;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Writes the smallest PNG it can find for a set of pixels without changing any of them: an indexed
 * image when 256 colours or fewer are in use, truecolour otherwise, with the alpha channel dropped
 * when every pixel is opaque. Grayscale output is never produced, so the result only uses formats
 * every supported client version reads the same way.
 */
final class PngEncoder {
    private static final int MAX_PALETTE = 256;
    private static final int SMALL_IMAGE_PIXELS = 64 * 64;
    /** Scanline filters tried for truecolour data; 5 picks the cheapest filter row by row. */
    private static final int[] TRUECOLOUR_FILTERS = {0, 1, 2, 3, 4, 5};
    private static final int ADAPTIVE = 5;

    private PngEncoder() {
    }

    static byte[] encode(PngPixels pixels) {
        int[] argb = pixels.argb();
        int[] palette = distinctColours(argb);
        byte[] indexed = palette == null ? null : encodeIndexed(pixels, palette);
        // Truecolour only beats a palette when the image is too small to repay the palette chunk.
        if (indexed != null && argb.length > SMALL_IMAGE_PIXELS) return indexed;
        byte[] truecolour = encodeTruecolour(pixels, isOpaque(argb));
        return indexed != null && indexed.length <= truecolour.length ? indexed : truecolour;
    }

    private static boolean isOpaque(int[] argb) {
        for (int colour : argb) {
            if (colour >>> 24 != 0xFF) return false;
        }
        return true;
    }

    /**
     * The colours in use, or {@code null} when there are more than a palette holds. Translucent
     * colours sort first so the transparency chunk can stop at the last of them.
     */
    private static int[] distinctColours(int[] argb) {
        int[] table = new int[1024];
        boolean[] used = new boolean[1024];
        int count = 0;
        int last = argb.length == 0 ? 0 : ~argb[0];
        for (int colour : argb) {
            if (colour == last) continue;
            last = colour;
            int slot = (colour * 0x9E3779B1) >>> 22;
            while (used[slot] && table[slot] != colour) slot = (slot + 1) & 1023;
            if (used[slot]) continue;
            if (count == MAX_PALETTE) return null;
            used[slot] = true;
            table[slot] = colour;
            count++;
        }
        long[] keyed = new long[count];
        int next = 0;
        for (int slot = 0; slot < table.length; slot++) {
            if (!used[slot]) continue;
            int colour = table[slot];
            long opaque = colour >>> 24 == 0xFF ? 1L : 0L;
            keyed[next++] = opaque << 32 | colour & 0xFFFFFFFFL;
        }
        Arrays.sort(keyed);
        int[] palette = new int[count];
        for (int i = 0; i < count; i++) palette[i] = (int) keyed[i];
        return palette;
    }

    private static byte[] encodeIndexed(PngPixels pixels, int[] palette) {
        int width = pixels.width();
        int height = pixels.height();
        int[] argb = pixels.argb();
        int depth = palette.length <= 2 ? 1 : palette.length <= 4 ? 2 : palette.length <= 16 ? 4 : 8;
        int rowBytes = (width * depth + 7) / 8;
        byte[] raw = new byte[height * (rowBytes + 1)];

        int[] keys = new int[1024];
        int[] values = new int[1024];
        Arrays.fill(values, -1);
        for (int index = 0; index < palette.length; index++) {
            int slot = (palette[index] * 0x9E3779B1) >>> 22;
            while (values[slot] >= 0) slot = (slot + 1) & 1023;
            keys[slot] = palette[index];
            values[slot] = index;
        }

        int in = 0;
        int lastColour = 0;
        int lastIndex = -1;
        for (int row = 0; row < height; row++) {
            int out = row * (rowBytes + 1) + 1;
            for (int x = 0; x < width; x++) {
                int colour = argb[in++];
                if (lastIndex < 0 || colour != lastColour) {
                    int slot = (colour * 0x9E3779B1) >>> 22;
                    while (keys[slot] != colour || values[slot] < 0) slot = (slot + 1) & 1023;
                    lastColour = colour;
                    lastIndex = values[slot];
                }
                if (depth == 8) {
                    raw[out + x] = (byte) lastIndex;
                } else {
                    int bit = x * depth;
                    raw[out + (bit >>> 3)] |= (byte) (lastIndex << (8 - depth - (bit & 7)));
                }
            }
        }

        byte[] paletteChunk = new byte[palette.length * 3];
        int translucent = 0;
        for (int index = 0; index < palette.length; index++) {
            int colour = palette[index];
            paletteChunk[index * 3] = (byte) (colour >>> 16);
            paletteChunk[index * 3 + 1] = (byte) (colour >>> 8);
            paletteChunk[index * 3 + 2] = (byte) colour;
            if (colour >>> 24 != 0xFF) translucent = index + 1;
        }
        byte[] transparencyChunk = new byte[translucent];
        for (int index = 0; index < translucent; index++) transparencyChunk[index] = (byte) (palette[index] >>> 24);

        ByteArrayOutputStream out = start(width, height, depth, 3);
        chunk(out, PngDecoder.PLTE, paletteChunk);
        if (translucent > 0) chunk(out, PngDecoder.TRNS, transparencyChunk);
        chunk(out, PngDecoder.IDAT, deflate(raw, Deflater.BEST_COMPRESSION));
        return finish(out);
    }

    private static byte[] encodeTruecolour(PngPixels pixels, boolean opaque) {
        int width = pixels.width();
        int height = pixels.height();
        int[] argb = pixels.argb();
        int channels = opaque ? 3 : 4;
        int rowBytes = width * channels;
        byte[] samples = new byte[height * rowBytes];
        int out = 0;
        for (int colour : argb) {
            samples[out++] = (byte) (colour >>> 16);
            samples[out++] = (byte) (colour >>> 8);
            samples[out++] = (byte) colour;
            if (!opaque) samples[out++] = (byte) (colour >>> 24);
        }

        // Each filter choice is ranked by a fast compression pass; only the winner pays for the
        // slow one. Ranking at full strength gives the same winner on almost every image for
        // several times the work.
        byte[] bestFiltered = new byte[height * (rowBytes + 1)];
        int bestEstimate = Integer.MAX_VALUE;
        byte[] filtered = new byte[height * (rowBytes + 1)];
        byte[] scratch = new byte[rowBytes];
        for (int filter : TRUECOLOUR_FILTERS) {
            for (int row = 0; row < height; row++) {
                int target = row * (rowBytes + 1);
                int rowFilter = filter;
                if (filter == ADAPTIVE) {
                    long bestCost = Long.MAX_VALUE;
                    for (int candidate = 0; candidate <= 4; candidate++) {
                        long cost = filterRow(samples, row, rowBytes, channels, candidate, scratch, 0);
                        if (cost < bestCost) {
                            bestCost = cost;
                            rowFilter = candidate;
                        }
                    }
                }
                filtered[target] = (byte) rowFilter;
                filterRow(samples, row, rowBytes, channels, rowFilter, filtered, target + 1);
            }
            int estimate = deflate(filtered, Deflater.BEST_SPEED).length;
            if (estimate < bestEstimate) {
                bestEstimate = estimate;
                byte[] swap = bestFiltered;
                bestFiltered = filtered;
                filtered = swap;
            }
        }

        ByteArrayOutputStream png = start(width, height, 8, opaque ? 2 : 6);
        chunk(png, PngDecoder.IDAT, deflate(bestFiltered, Deflater.BEST_COMPRESSION));
        return finish(png);
    }

    /** Filters one scanline into {@code target} and returns the sum of its filtered bytes as signed magnitudes. */
    private static long filterRow(byte[] samples, int row, int rowBytes, int bytesPerPixel, int filter,
                                  byte[] target, int targetOffset) {
        int current = row * rowBytes;
        int previous = current - rowBytes;
        boolean first = row == 0;
        long cost = 0;
        for (int i = 0; i < rowBytes; i++) {
            int value = samples[current + i] & 0xFF;
            int left = i >= bytesPerPixel ? samples[current + i - bytesPerPixel] & 0xFF : 0;
            int up = first ? 0 : samples[previous + i] & 0xFF;
            int predicted = switch (filter) {
                case 1 -> left;
                case 2 -> up;
                case 3 -> (left + up) >>> 1;
                case 4 -> PngDecoder.paeth(left, up,
                        first || i < bytesPerPixel ? 0 : samples[previous + i - bytesPerPixel] & 0xFF);
                default -> 0;
            };
            byte result = (byte) (value - predicted);
            target[targetOffset + i] = result;
            cost += Math.abs(result);
        }
        return cost;
    }

    private static byte[] deflate(byte[] raw, int level) {
        Deflater deflater = new Deflater(level);
        try {
            deflater.setInput(raw);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 4));
            byte[] buffer = new byte[16 * 1024];
            while (!deflater.finished()) {
                out.write(buffer, 0, deflater.deflate(buffer));
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static ByteArrayOutputStream start(int width, int height, int depth, int colourType) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(PngDecoder.SIGNATURE, 0, PngDecoder.SIGNATURE.length);
        byte[] header = new byte[13];
        writeInt(header, 0, width);
        writeInt(header, 4, height);
        header[8] = (byte) depth;
        header[9] = (byte) colourType;
        chunk(out, PngDecoder.IHDR, header);
        return out;
    }

    private static byte[] finish(ByteArrayOutputStream out) {
        chunk(out, PngDecoder.IEND, new byte[0]);
        return out.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream out, int type, byte[] data) {
        byte[] head = new byte[8];
        writeInt(head, 0, data.length);
        writeInt(head, 4, type);
        CRC32 crc = new CRC32();
        crc.update(head, 4, 4);
        crc.update(data, 0, data.length);
        byte[] tail = new byte[4];
        writeInt(tail, 0, (int) crc.getValue());
        out.write(head, 0, head.length);
        out.write(data, 0, data.length);
        out.write(tail, 0, tail.length);
    }

    private static void writeInt(byte[] buffer, int offset, int value) {
        buffer[offset] = (byte) (value >>> 24);
        buffer[offset + 1] = (byte) (value >>> 16);
        buffer[offset + 2] = (byte) (value >>> 8);
        buffer[offset + 3] = (byte) value;
    }
}
