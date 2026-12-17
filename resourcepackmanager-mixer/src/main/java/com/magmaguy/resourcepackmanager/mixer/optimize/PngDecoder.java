package com.magmaguy.resourcepackmanager.mixer.optimize;

import java.io.ByteArrayOutputStream;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Decodes the PNG variants the optimizer rewrites, to the pixel values the client's own decoder
 * (stb_image, asked for four channels) produces. Returns {@code null} for anything else, which
 * leaves that file untouched: 16-bit samples, interlacing, animated PNG, grayscale below 8 bits,
 * unknown critical chunks, checksum mismatches, and files the client itself would reject.
 */
final class PngDecoder {
    /**
     * Larger images are left alone. Recompressing takes about 16 bytes of heap per pixel, so this
     * caps one image at roughly 70 MB.
     */
    static final int MAX_PIXELS = 2048 * 2048;

    static final int IHDR = 0x49484452;
    static final int PLTE = 0x504C5445;
    static final int IDAT = 0x49444154;
    static final int IEND = 0x49454E44;
    static final int TRNS = 0x74524E53;
    private static final int ACTL = 0x6163544C;
    private static final int FCTL = 0x6663544C;
    private static final int FDAT = 0x66644154;

    static final byte[] SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};

    private PngDecoder() {
    }

    static PngPixels decode(byte[] png) {
        try {
            return decodeChecked(png);
        } catch (DataFormatException | RuntimeException malformed) {
            return null;
        }
    }

    private static PngPixels decodeChecked(byte[] png) throws DataFormatException {
        if (png == null || png.length < SIGNATURE.length) return null;
        for (int i = 0; i < SIGNATURE.length; i++) {
            if (png[i] != SIGNATURE[i]) return null;
        }

        int width = 0;
        int height = 0;
        int depth = 0;
        int colourType = 0;
        boolean sawHeader = false;
        boolean sawData = false;
        boolean dataClosed = false;
        boolean sawEnd = false;
        byte[] palette = null;
        byte[] transparency = null;
        ByteArrayOutputStream data = new ByteArrayOutputStream(png.length);
        CRC32 crc = new CRC32();

        int position = SIGNATURE.length;
        while (!sawEnd) {
            if (png.length - position < 12) return null;
            int length = readInt(png, position);
            if (length < 0 || length > png.length - position - 12) return null;
            int type = readInt(png, position + 4);
            int start = position + 8;
            crc.reset();
            crc.update(png, position + 4, 4 + length);
            if ((int) crc.getValue() != readInt(png, start + length)) return null;
            position = start + length + 4;

            if (!sawHeader) {
                if (type != IHDR || length != 13) return null;
                width = readInt(png, start);
                height = readInt(png, start + 4);
                depth = png[start + 8] & 0xFF;
                colourType = png[start + 9] & 0xFF;
                boolean standardCoding = png[start + 10] == 0 && png[start + 11] == 0 && png[start + 12] == 0;
                if (!standardCoding || width <= 0 || height <= 0) return null;
                if ((long) width * height > MAX_PIXELS) return null;
                if (!supported(colourType, depth)) return null;
                sawHeader = true;
                continue;
            }
            if (type != IDAT && sawData) dataClosed = true;

            switch (type) {
                case IHDR -> {
                    return null;
                }
                case PLTE -> {
                    if (palette != null || sawData || length == 0 || length > 768 || length % 3 != 0) return null;
                    palette = slice(png, start, length);
                }
                case TRNS -> {
                    if (transparency != null || sawData) return null;
                    // The client rejects transparency chunks on alpha images, before the palette,
                    // longer than the palette, or of the wrong length for a colour key.
                    if (colourType == 4 || colourType == 6) return null;
                    if (colourType == 3 && (palette == null || length > palette.length / 3)) return null;
                    if (colourType == 0 && length != 2) return null;
                    if (colourType == 2 && length != 6) return null;
                    transparency = slice(png, start, length);
                }
                case IDAT -> {
                    if (dataClosed) return null;
                    sawData = true;
                    data.write(png, start, length);
                }
                case IEND -> sawEnd = true;
                default -> {
                    boolean critical = ((type >>> 24) & 0x20) == 0;
                    if (critical || type == ACTL || type == FCTL || type == FDAT) return null;
                }
            }
        }
        if (!sawData) return null;
        if (colourType == 3 && palette == null) return null;

        int channels = switch (colourType) {
            case 0, 3 -> 1;
            case 2 -> 3;
            case 4 -> 2;
            default -> 4;
        };
        int bitsPerPixel = channels * depth;
        int rowBytes = (int) (((long) width * bitsPerPixel + 7) / 8);
        long expected = (long) height * (rowBytes + 1);
        if (expected > Integer.MAX_VALUE - 16) return null;
        byte[] raw = inflateExactly(data.toByteArray(), (int) expected);
        if (raw == null) return null;
        if (!unfilter(raw, height, rowBytes, Math.max(1, bitsPerPixel / 8))) return null;

        int[] argb = new int[width * height];
        if (!expand(raw, argb, width, height, rowBytes, colourType, depth, palette, transparency)) return null;
        return new PngPixels(width, height, argb);
    }

    private static boolean supported(int colourType, int depth) {
        return switch (colourType) {
            case 0, 2, 4, 6 -> depth == 8;
            case 3 -> depth == 1 || depth == 2 || depth == 4 || depth == 8;
            default -> false;
        };
    }

    private static byte[] inflateExactly(byte[] compressed, int expected) throws DataFormatException {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            byte[] raw = new byte[expected];
            int filled = 0;
            while (filled < expected) {
                int read = inflater.inflate(raw, filled, expected - filled);
                if (read == 0) {
                    if (inflater.finished() || inflater.needsInput() || inflater.needsDictionary()) return null;
                }
                filled += read;
            }
            // More image data than the header announces is not something to reinterpret.
            if (!inflater.finished() && inflater.inflate(new byte[1]) != 0) return null;
            return raw;
        } finally {
            inflater.end();
        }
    }

    private static boolean unfilter(byte[] raw, int height, int rowBytes, int bytesPerPixel) {
        int stride = rowBytes + 1;
        for (int row = 0; row < height; row++) {
            int current = row * stride + 1;
            int previous = current - stride;
            boolean first = row == 0;
            switch (raw[current - 1]) {
                case 0 -> {
                }
                case 1 -> {
                    for (int i = bytesPerPixel; i < rowBytes; i++) {
                        raw[current + i] += raw[current + i - bytesPerPixel];
                    }
                }
                case 2 -> {
                    if (!first) {
                        for (int i = 0; i < rowBytes; i++) raw[current + i] += raw[previous + i];
                    }
                }
                case 3 -> {
                    for (int i = 0; i < rowBytes; i++) {
                        int left = i >= bytesPerPixel ? raw[current + i - bytesPerPixel] & 0xFF : 0;
                        int up = first ? 0 : raw[previous + i] & 0xFF;
                        raw[current + i] += (byte) ((left + up) >>> 1);
                    }
                }
                case 4 -> {
                    for (int i = 0; i < rowBytes; i++) {
                        int left = i >= bytesPerPixel ? raw[current + i - bytesPerPixel] & 0xFF : 0;
                        int up = first ? 0 : raw[previous + i] & 0xFF;
                        int upLeft = first || i < bytesPerPixel ? 0 : raw[previous + i - bytesPerPixel] & 0xFF;
                        raw[current + i] += (byte) paeth(left, up, upLeft);
                    }
                }
                default -> {
                    return false;
                }
            }
        }
        return true;
    }

    static int paeth(int left, int up, int upLeft) {
        int estimate = left + up - upLeft;
        int leftDistance = Math.abs(estimate - left);
        int upDistance = Math.abs(estimate - up);
        int upLeftDistance = Math.abs(estimate - upLeft);
        if (leftDistance <= upDistance && leftDistance <= upLeftDistance) return left;
        return upDistance <= upLeftDistance ? up : upLeft;
    }

    private static boolean expand(byte[] raw, int[] argb, int width, int height, int rowBytes, int colourType,
                                  int depth, byte[] palette, byte[] transparency) {
        int stride = rowBytes + 1;
        int out = 0;
        for (int row = 0; row < height; row++) {
            int in = row * stride + 1;
            switch (colourType) {
                case 0 -> {
                    int key = transparency == null ? -1 : transparency[1] & 0xFF;
                    for (int x = 0; x < width; x++) {
                        int gray = raw[in + x] & 0xFF;
                        argb[out++] = (gray == key ? 0 : 0xFF000000) | gray << 16 | gray << 8 | gray;
                    }
                }
                case 2 -> {
                    int key = transparency == null ? -1
                            : (transparency[1] & 0xFF) << 16 | (transparency[3] & 0xFF) << 8 | transparency[5] & 0xFF;
                    for (int x = 0; x < width; x++) {
                        int rgb = (raw[in] & 0xFF) << 16 | (raw[in + 1] & 0xFF) << 8 | raw[in + 2] & 0xFF;
                        in += 3;
                        argb[out++] = (rgb == key ? 0 : 0xFF000000) | rgb;
                    }
                }
                case 3 -> {
                    int entries = palette.length / 3;
                    int mask = (1 << depth) - 1;
                    for (int x = 0; x < width; x++) {
                        int index;
                        if (depth == 8) {
                            index = raw[in + x] & 0xFF;
                        } else {
                            int bit = x * depth;
                            index = (raw[in + (bit >>> 3)] & 0xFF) >>> (8 - depth - (bit & 7)) & mask;
                        }
                        if (index >= entries) return false;
                        int alpha = transparency != null && index < transparency.length
                                ? transparency[index] & 0xFF : 0xFF;
                        argb[out++] = alpha << 24 | (palette[index * 3] & 0xFF) << 16
                                | (palette[index * 3 + 1] & 0xFF) << 8 | palette[index * 3 + 2] & 0xFF;
                    }
                }
                case 4 -> {
                    for (int x = 0; x < width; x++) {
                        int gray = raw[in] & 0xFF;
                        argb[out++] = (raw[in + 1] & 0xFF) << 24 | gray << 16 | gray << 8 | gray;
                        in += 2;
                    }
                }
                default -> {
                    for (int x = 0; x < width; x++) {
                        argb[out++] = (raw[in + 3] & 0xFF) << 24 | (raw[in] & 0xFF) << 16
                                | (raw[in + 1] & 0xFF) << 8 | raw[in + 2] & 0xFF;
                        in += 4;
                    }
                }
            }
        }
        return true;
    }

    private static byte[] slice(byte[] source, int start, int length) {
        byte[] copy = new byte[length];
        System.arraycopy(source, start, copy, 0, length);
        return copy;
    }

    static int readInt(byte[] buffer, int offset) {
        return (buffer[offset] & 0xFF) << 24 | (buffer[offset + 1] & 0xFF) << 16
                | (buffer[offset + 2] & 0xFF) << 8 | buffer[offset + 3] & 0xFF;
    }
}
