package com.magmaguy.resourcepackmanager.mixer.optimize;

/**
 * Lossless PNG recompression. The result decodes to exactly the pixels of the input, including the
 * colour stored under fully transparent pixels; only the encoding and the metadata chunks the
 * client never reads are dropped.
 */
public final class PngOptimizer {
    /** Images above this many pixels are recompressed one at a time, whatever the caller's thread count. */
    private static final int LARGE_IMAGE_PIXELS = 512 * 512;
    private static final Object LARGE_IMAGE_LOCK = new Object();

    private PngOptimizer() {
    }

    /**
     * Safe to call from several threads at once.
     *
     * @return a smaller PNG with identical pixels, or {@code png} itself when the file is not a PNG
     * this optimizer rewrites, cannot be made smaller, or fails the decode-and-compare check
     */
    public static byte[] optimize(byte[] png) {
        if (announcedPixels(png) <= LARGE_IMAGE_PIXELS) return recompress(png);
        // Several large images in flight at once would multiply the peak heap use.
        synchronized (LARGE_IMAGE_LOCK) {
            return recompress(png);
        }
    }

    private static byte[] recompress(byte[] png) {
        try {
            PngPixels pixels = PngDecoder.decode(png);
            if (pixels == null) return png;
            byte[] candidate = PngEncoder.encode(pixels);
            if (candidate.length >= png.length) return png;
            return pixels.samePixels(PngDecoder.decode(candidate)) ? candidate : png;
        } catch (RuntimeException unexpected) {
            return png;
        }
    }

    /** Width times height as the header states them, or 0 when there is no readable header. */
    private static long announcedPixels(byte[] png) {
        if (png == null || png.length < 24) return 0;
        long width = PngDecoder.readInt(png, 16);
        long height = PngDecoder.readInt(png, 20);
        return width <= 0 || height <= 0 ? 0 : width * height;
    }
}
