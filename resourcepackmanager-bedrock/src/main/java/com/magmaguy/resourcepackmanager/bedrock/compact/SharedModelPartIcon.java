package com.magmaguy.resourcepackmanager.bedrock.compact;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;

/**
 * The one inventory icon every FreeMinecraftModels bone item shares when the pack is optimised.
 * A bone is a piece of a model worn by an armor stand; no player holds one, yet each used to get a
 * 64x64 icon rendered from its cubes. A small neutral box stands in for all of them. Every other
 * model keeps its own rendered icon.
 */
public final class SharedModelPartIcon {
    /** The icon's key in {@code textures/item_texture.json} and in the Geyser mappings. */
    public static final String KEY = "rspm_model_part";
    public static final String TEXTURE_PATH = "textures/items/" + KEY;
    private static final int SIZE = 16;
    private static final int FILL = 0xFF9A9A9A;
    private static final int EDGE = 0xFF5A5A5A;

    private SharedModelPartIcon() {
    }

    /** Writes the icon once and registers its key. */
    public static void ensure(File bedrockDir, Map<String, String> iconTextureMap) throws IOException {
        if (iconTextureMap.containsKey(KEY)) return;
        File file = new File(bedrockDir, TEXTURE_PATH + ".png");
        Files.createDirectories(file.getParentFile().toPath());
        if (!ImageIO.write(image(), "png", file)) throw new IOException("No PNG writer for " + file);
        iconTextureMap.put(KEY, TEXTURE_PATH);
    }

    static BufferedImage image() {
        BufferedImage image = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_ARGB);
        for (int y = 3; y <= 12; y++) {
            for (int x = 3; x <= 12; x++) {
                boolean edge = x == 3 || x == 12 || y == 3 || y == 12;
                image.setRGB(x, y, edge ? EDGE : FILL);
            }
        }
        return image;
    }
}
