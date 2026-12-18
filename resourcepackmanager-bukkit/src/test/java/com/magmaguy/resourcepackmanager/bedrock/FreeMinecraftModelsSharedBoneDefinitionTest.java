package com.magmaguy.resourcepackmanager.bedrock;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;
import com.magmaguy.resourcepackmanager.mixer.engine.internal.AsyncDirectoryCleaner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FreeMinecraftModels used to write one items definition per bone,
 * {@code items/<model>/<bone>.json}. It now writes one per model,
 * {@code items/bones/<model>.json}, which selects the bone by the item's custom model data
 * string. A bone's armor stand wears leather horse armor with that item model and the bone's
 * name as the string, and that is all a Bedrock viewer gets to tell bones apart. Both layouts go
 * through {@link BedrockConversion} here and have to come out as the same Bedrock items.
 */
final class FreeMinecraftModelsSharedBoneDefinitionTest {

    private static final String HORSE_ARMOR = "minecraft:leather_horse_armor";
    private static final List<String> BONES = List.of("head", "left_arm", "sword_arm");

    @TempDir
    Path temp;

    @Test
    void eachBoneOfASharedDefinitionBecomesOneBedrockItemMatchedByItsName() throws IOException {
        Converted shared = convert(true);

        List<Mapping> bones = shared.mappings().stream()
                .filter(mapping -> mapping.model().equals("freeminecraftmodels:bones/ghoul")).toList();
        assertEquals(BONES.size(), bones.size(), "one Bedrock item per bone: " + bones);
        assertEquals(new TreeSet<>(BONES), bones.stream().map(Mapping::matchedString).collect(Collectors.toCollection(TreeSet::new)),
                "each item is matched by its bone's custom model data string");
        assertEquals(BONES.size(), bones.stream().map(Mapping::bedrockIdentifier).distinct().count(),
                "each bone is a Bedrock item of its own");
    }

    /** Ten more guessed base items per bone ran one server past the custom items Geyser can number. */
    @Test
    void aSharedDefinitionMapsOnlyUnderTheBoneCarrier() throws IOException {
        Converted shared = convert(true);

        assertEquals(Set.of(HORSE_ARMOR), shared.mappings().stream().map(Mapping::base).collect(Collectors.toSet()));
    }

    @Test
    void bothLayoutsMakeTheSameBedrockPack() throws IOException {
        Converted perBone = convert(false);
        Converted shared = convert(true);

        assertEquals(BONES.size(), perBone.mappings().size(), "the per-bone layout's items: " + perBone.mappings());
        assertEquals(perBone.mappings().size(), shared.mappings().size(), "Bedrock items");
        assertEquals(perBone.packFilesByFolder(), shared.packFilesByFolder(),
                "geometry, attachables and textures in the Bedrock pack");
    }

    private record Mapping(String base, String model, String bedrockIdentifier, String matchedString) {
    }

    private record Converted(List<Mapping> mappings, Map<String, Integer> packFilesByFolder) {
    }

    private Converted convert(boolean sharedDefinition) throws IOException {
        Path pack = Files.createTempDirectory(temp, "pack-");
        BedrockMappingFixture.write(pack.resolve("pack.mcmeta"), "{\"pack\":{\"pack_format\":84,\"description\":\"fmm\"}}");
        Path assets = pack.resolve("assets/freeminecraftmodels");
        for (String bone : BONES)
            BedrockMappingFixture.write(assets.resolve("models/ghoul/" + bone + ".json"), """
                    {"textures":{"0":"freeminecraftmodels:entity/ghoul/skin","particle":"freeminecraftmodels:entity/ghoul/skin"},
                     "elements":[{"from":[4,4,4],"to":[12,12,12],"faces":{
                       "north":{"uv":[0,0,8,8],"texture":"#0","tintindex":0},"south":{"uv":[0,0,8,8],"texture":"#0","tintindex":0},
                       "east":{"uv":[0,0,8,8],"texture":"#0","tintindex":0},"west":{"uv":[0,0,8,8],"texture":"#0","tintindex":0},
                       "up":{"uv":[0,0,8,8],"texture":"#0","tintindex":0},"down":{"uv":[0,0,8,8],"texture":"#0","tintindex":0}}}]}
                    """);
        png(assets.resolve("textures/entity/ghoul/skin.png"));

        // Each leaf is what FreeMinecraftModels writes for a bone, in either layout.
        if (sharedDefinition) {
            StringBuilder cases = new StringBuilder();
            for (String bone : BONES)
                cases.append(cases.isEmpty() ? "" : ",").append("{\"when\":\"").append(bone).append("\",\"model\":")
                        .append(leaf(bone)).append("}");
            BedrockMappingFixture.write(assets.resolve("items/bones/ghoul.json"),
                    "{\"model\":{\"type\":\"minecraft:select\",\"property\":\"minecraft:custom_model_data\",\"cases\":["
                            + cases + "]}}");
        } else {
            for (String bone : BONES)
                BedrockMappingFixture.write(assets.resolve("items/ghoul/" + bone + ".json"), "{\"model\":" + leaf(bone) + "}");
        }

        File out = Files.createTempDirectory(temp, "out-").toFile();
        MixerLogger silent = new MixerLogger() {
            @Override public void info(String message) { }
            @Override public void warn(String message) { }
            @Override public void collision(String message) { }
        };
        BedrockConverterContext context = new BedrockConverterContext() {
            @Override public MixerLogger logger() { return silent; }
            @Override public String pluginVersion() { return "ticket"; }
            @Override public boolean isBedrockTargetPresent() { return true; }
            @Override public boolean isBedrockConversionEnabled() { return true; }
            @Override public void deployMappingsIfNeeded(File mappingsFile) { }
            @Override public File previousMappingsFile() { return null; }
        };
        assertTrue(BedrockConversion.generate(pack.toFile(), out, context));

        JsonObject root = JsonParser.parseString(Files.readString(
                new File(out, BedrockConversion.GEYSER_MAPPINGS_NAME).toPath())).getAsJsonObject();
        List<Mapping> mappings = new ArrayList<>();
        for (Map.Entry<String, JsonElement> base : root.getAsJsonObject("items").entrySet())
            for (JsonElement definition : base.getValue().getAsJsonArray()) {
                JsonObject object = definition.getAsJsonObject();
                mappings.add(new Mapping(base.getKey(), object.get("model").getAsString(),
                        object.get("bedrock_identifier").getAsString(), matchedString(object)));
            }

        // The converter reclaims its staging folders in the background. Let that finish
        // before the pack is counted and before JUnit deletes the same temporary tree.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (hasTrash(out.toPath())) {
            assertTrue(System.nanoTime() < deadline, "Bedrock staging cleanup did not finish");
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }
        return new Converted(mappings, filesByFolder(new File(out, BedrockConversion.BEDROCK_PACK_NAME).toPath()));
    }

    private static String leaf(String bone) {
        return "{\"tints\":[{\"type\":\"minecraft:custom_model_data\",\"index\":0,\"default\":16777215}],"
                + "\"type\":\"minecraft:model\",\"model\":\"freeminecraftmodels:ghoul/" + bone + "\"}";
    }

    /** The custom model data string at index 0 that Geyser has to see on the item, or null. */
    private static String matchedString(JsonObject definition) {
        if (!definition.has("predicate")) return null;
        JsonElement predicate = definition.get("predicate");
        JsonArray predicates = new JsonArray();
        if (predicate.isJsonArray()) predicates = predicate.getAsJsonArray();
        else predicates.add(predicate);
        for (JsonElement element : predicates) {
            JsonObject object = element.getAsJsonObject();
            if (!"match".equals(object.get("type").getAsString())) continue;
            if (!"custom_model_data".equals(object.get("property").getAsString())) continue;
            if (object.has("index") && object.get("index").getAsInt() != 0) continue;
            return object.get("value").getAsString();
        }
        return null;
    }

    /** How many files each folder of the Bedrock pack holds; names carry a hash of the Java item. */
    private static Map<String, Integer> filesByFolder(Path bedrockPack) throws IOException {
        Map<String, Integer> counts = new TreeMap<>();
        if (!Files.isDirectory(bedrockPack)) return counts;
        try (Stream<Path> files = Files.walk(bedrockPack)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Path folder = bedrockPack.relativize(file).getParent();
                counts.merge(folder == null ? "" : folder.toString().replace('\\', '/'), 1, Integer::sum);
            }
        }
        return counts;
    }

    private static boolean hasTrash(Path directory) throws IOException {
        try (Stream<Path> children = Files.list(directory)) {
            return children.anyMatch(path -> path.getFileName().toString().startsWith(AsyncDirectoryCleaner.TRASH_PREFIX));
        }
    }

    private static void png(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int x = 0; x < 16; x++)
            for (int y = 0; y < 16; y++)
                image.setRGB(x, y, 0xFFC86432);
        ImageIO.write(image, "png", file.toFile());
    }
}
