package com.magmaguy.resourcepackmanager.mixer.optimize;

import java.util.Arrays;

/**
 * A decoded image as the Minecraft client sees it: one non-premultiplied 8-bit ARGB value per pixel,
 * row by row. Colour under a fully transparent pixel is kept, because packs can carry data there.
 */
record PngPixels(int width, int height, int[] argb) {
    boolean samePixels(PngPixels other) {
        return other != null && width == other.width && height == other.height
                && Arrays.equals(argb, other.argb);
    }
}
