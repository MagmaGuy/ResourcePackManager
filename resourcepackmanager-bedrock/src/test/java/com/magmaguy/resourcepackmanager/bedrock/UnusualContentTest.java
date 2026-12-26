package com.magmaguy.resourcepackmanager.bedrock;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.magmaguy.resourcepackmanager.mixer.engine.MixerLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/** Whatever a pack contains, Bedrock players must lose no more than the item that is wrong in it. */
class UnusualContentTest {
    private static final String CUBE = "{\"textures\":{\"0\":\"test:item/%s\"},\"elements\":[{\"from\":[0,0,0],\"to\":[8,8,8],"
            + "\"faces\":{\"north\":{\"uv\":[0,0,16,16],\"texture\":\"#0\"}}}]}";

    @TempDir
    Path root;
    private final List<String> warnings = new ArrayList<>();
    private Path pack;
    private File out;

    /** The converter deletes its folders in the background, and JUnit then fails to delete the same ones. */
    @org.junit.jupiter.api.AfterEach
    void letTheStagingCleanerFinish() throws InterruptedException {
        org.junit.jupiter.api.Assertions.assertTrue(
                com.magmaguy.resourcepackmanager.mixer.engine.internal.AsyncDirectoryCleaner.awaitIdle(10_000));
    }

    @Test
    void aDamagedFileCostsOnlyItsOwnItem() throws Exception {
        newPack();
        item("good");
        write("assets/test/items/cut_off.json", "{\"model\":{");
        write("assets/test/items/empty.json", "");
        write("assets/test/items/list.json", "[]");
        write("assets/test/items/threshold.json", "{\"model\":{\"type\":\"range_dispatch\",\"property\":\"custom_model_data\","
                + "\"entries\":[{\"threshold\":true,\"model\":{\"type\":\"model\",\"model\":\"test:item/good\"}}]}}");
        write("assets/minecraft/models/item/stick.json", "{\"parent\":");
        String[] models = {
                "{\"textures\":{\"0\":\"test:item/good\"},\"elements\":[{\"from\":[0,0],\"to\":[8,8,8]}]}",
                "{\"textures\":{\"0\":\"test:item/good\"},\"elements\":[{\"from\":[0,0,0],\"to\":[8,8,8],\"rotation\":{\"angle\":\"a lot\",\"axis\":\"x\"}}]}",
                CUBE.formatted("good").replace("\"#0\"", "null"),
                CUBE.formatted("good").replace("{\"textures\"", "{\"display\":{\"head\":{\"scale\":[\"big\",1,1]}},\"textures\"")};
        for (int index = 0; index < models.length; index++) {
            write("assets/test/items/model" + index + ".json", "{\"model\":{\"type\":\"model\",\"model\":\"test:item/model" + index + "\"}}");
            write("assets/test/models/item/model" + index + ".json", models[index]);
        }
        cube("solid", 16, 16);
        assertTrue(convert(), warnings::toString);
        assertEquals(List.of("test:good", "test:solid"), mapped());
        for (String name : List.of("cut_off.json", "list.json", "threshold", "stick.json", "model0", "model1", "model2", "model3"))
            assertTrue(warnings.stream().anyMatch(line -> line.contains(name)), name + " is not named in " + warnings);
    }

    @Test
    void aFailedConversionKeepsTheLastGoodPack() throws Exception {
        newPack();
        item("good");
        assertTrue(convert());
        byte[] first = Files.readAllBytes(out.toPath().resolve(BedrockConversion.BEDROCK_PACK_NAME + ".zip"));

        item("another");
        assertFalse(convert(new java.util.concurrent.atomic.AtomicBoolean(true)));
        assertArrayEquals(first, Files.readAllBytes(out.toPath().resolve(BedrockConversion.BEDROCK_PACK_NAME + ".zip")));
        assertEquals(List.of("test:good"), mapped());
    }

    @Test
    void aLegacyItemIsShownAtRestAndNotInItsLastState() throws Exception {
        newPack();
        for (String name : List.of("bow", "bow_0", "bow_2", "worn_only")) flat(name);
        write("assets/minecraft/models/item/bow.json", "{\"parent\":\"item/generated\",\"overrides\":["
                + "{\"predicate\":{\"custom_model_data\":1},\"model\":\"test:item/bow\"},"
                + "{\"predicate\":{\"custom_model_data\":1,\"pulling\":1},\"model\":\"test:item/bow_0\"},"
                + "{\"predicate\":{\"custom_model_data\":1,\"pulling\":1,\"pull\":0.9},\"model\":\"test:item/bow_2\"},"
                + "{\"predicate\":{\"custom_model_data\":2,\"damaged\":0},\"model\":\"test:item/worn_only\"}]}");
        assertTrue(convert());
        Map<Integer, String> icons = new TreeMap<>();
        for (JsonElement entry : mappings().getAsJsonObject("items").getAsJsonArray("minecraft:bow")) {
            JsonObject definition = entry.getAsJsonObject();
            assertNull(icons.put(definition.get("custom_model_data").getAsInt(),
                    definition.getAsJsonObject("bedrock_options").get("icon").getAsString()));
        }
        assertEquals(com.magmaguy.resourcepackmanager.bedrock.util.BedrockShortName.forModel("test:item/bow"), icons.get(1));
        assertEquals(2, icons.size());
    }

    /** Another plugin's own Bedrock files, with everything wrong that can be. */
    @Test
    void aBadBundleFileCostsOnlyItself() throws Exception {
        newPack();
        item("glass");
        String good = "{\"minecraft:client_entity\":{\"description\":{\"identifier\":\"%s\"}}}";
        write("assets/one/rspm_bedrock_pack/entity/good.entity.json", good.formatted("one:good"));
        write("assets/one/rspm_bedrock_pack/entity/cut.entity.json", "{\"minecraft:client_entity\":{");
        write("assets/one/rspm_bedrock_pack/entity/shared.entity.json", good.formatted("one:shared"));
        write("assets/two/rspm_bedrock_pack/entity/shared.entity.json", good.formatted("two:shared"));
        // A path Geyser would warn about, which makes the importer rewrite the references of the whole bundle.
        write("assets/one/rspm_bedrock_pack/entity/" + "l".repeat(80) + ".entity.json", good.formatted("one:long"));
        assertTrue(convert(), warnings::toString);
        assertEquals(List.of("test:glass"), mapped());
        try (var zip = new java.util.zip.ZipFile(new File(out, BedrockConversion.BEDROCK_PACK_NAME + ".zip"))) {
            assertTrue(zip.getEntry("entity/good.entity.json") != null);
            assertNull(zip.getEntry("entity/cut.entity.json"));
            assertTrue(new String(zip.getInputStream(zip.getEntry("entity/shared.entity.json")).readAllBytes()).contains("one:shared"));
        }
        assertEquals(1, warnings.stream().filter(line -> line.contains("cut.entity.json")).count(), warnings::toString);
        assertEquals(1, warnings.stream().filter(line -> line.contains("shared.entity.json") && line.contains("two")).count(), warnings::toString);
    }

    @Test
    void thePlainFishingRodStaysBedrocksOwn() throws Exception {
        newPack();
        for (String name : List.of("rod", "rod_cast", "plain", "plain_cast")) flat(name);
        for (String name : List.of("fishing_rod", "fishing_rod_cast")) write("assets/minecraft/models/item/" + name + ".json",
                "{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\"test:item/" + name.replace("fishing_rod", "plain") + "\"}}");
        String cast = "{\"type\":\"condition\",\"property\":\"fishing_rod/cast\",\"on_true\":{\"type\":\"model\",\"model\":\"%1$s_cast\"},"
                + "\"on_false\":{\"type\":\"model\",\"model\":\"%1$s\"}}";
        write("assets/minecraft/items/fishing_rod.json", "{\"model\":{\"type\":\"range_dispatch\",\"property\":\"custom_model_data\","
                + "\"entries\":[{\"threshold\":7,\"model\":" + cast.formatted("test:item/rod") + "}],"
                + "\"fallback\":" + cast.formatted("minecraft:item/fishing_rod") + "}}");
        assertTrue(convert());
        List<Integer> predicates = new java.util.ArrayList<>();
        for (JsonElement entry : mappings().getAsJsonObject("items").getAsJsonArray("minecraft:fishing_rod"))
            predicates.add(entry.getAsJsonObject().getAsJsonArray("predicate").size());
        assertEquals(List.of(2, 2), predicates, "the custom rod at rest and cast, and nothing for the plain one");
    }

    @Test
    void aTallTextureIsCutOnlyWhenItIsAnimated() throws Exception {
        newPack();
        cube("tall", 16, 32);
        cube("animated", 16, 32);
        write("assets/test/textures/item/animated.png.mcmeta", "{\"animation\":{}}");
        assertTrue(convert());
        assertEquals(new TreeMap<>(Map.of("tall", 32, "animated", 16)), atlasHeights("tall", "animated"));
    }

    @Test
    void aTextureInTheObjectFormIsUsed() throws Exception {
        newPack();
        item("glass");
        write("assets/test/models/item/glass.json", "{\"parent\":\"minecraft:item/generated\",\"textures\":"
                + "{\"layer0\":{\"sprite\":\"test:item/glass\",\"force_translucent\":true}}}");
        assertTrue(convert());
        assertEquals(List.of("test:glass"), mapped());
    }

    private Map<String, Integer> atlasHeights(String... names) throws Exception {
        Map<String, Integer> heights = new TreeMap<>();
        try (ZipFile zip = new ZipFile(new File(out, BedrockConversion.BEDROCK_PACK_NAME + ".zip"))) {
            for (String name : names) {
                String stem = com.magmaguy.resourcepackmanager.bedrock.util.BedrockShortName.forModel("test:item/" + name);
                var entry = zip.getEntry("textures/entity/" + stem + "/" + stem + "/atlas.png");
                assertNotNull(entry, () -> name + " in " + zip.stream().map(Object::toString).toList());
                heights.put(name, ImageIO.read(new ByteArrayInputStream(zip.getInputStream(entry).readAllBytes())).getHeight());
            }
        }
        return heights;
    }

    private void newPack() throws Exception {
        pack = Files.createTempDirectory(root, "pack");
        out = Files.createTempDirectory(root, "out").toFile();
        write("pack.mcmeta", "{\"pack\":{\"pack_format\":84,\"description\":\"\"}}");
    }

    private void item(String name) throws Exception {
        flat(name);
        write("assets/test/items/" + name + ".json", "{\"model\":{\"type\":\"model\",\"model\":\"test:item/" + name + "\"}}");
    }

    private void flat(String name) throws Exception {
        write("assets/test/models/item/" + name + ".json",
                "{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\"test:item/" + name + "\"}}");
        texture(name, 16, 16);
    }

    private void cube(String name, int width, int height) throws Exception {
        write("assets/test/items/" + name + ".json", "{\"model\":{\"type\":\"model\",\"model\":\"test:item/" + name + "\"}}");
        write("assets/test/models/item/" + name + ".json", CUBE.formatted(name));
        texture(name, width, height);
    }

    private void texture(String name, int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) image.setRGB(x, y, 0xff000000 | name.hashCode() & 0xffff | y << 16);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        Path file = pack.resolve("assets/test/textures/item/" + name + ".png");
        Files.createDirectories(file.getParent());
        Files.write(file, bytes.toByteArray());
    }

    private void write(String name, String content) throws Exception {
        Path file = pack.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private JsonObject mappings() throws Exception {
        return JsonParser.parseString(Files.readString(out.toPath().resolve(BedrockConversion.GEYSER_MAPPINGS_NAME))).getAsJsonObject();
    }

    private List<String> mapped() throws Exception {
        var models = new java.util.TreeSet<String>();
        for (var base : mappings().getAsJsonObject("items").entrySet())
            for (JsonElement definition : base.getValue().getAsJsonArray()) models.add(definition.getAsJsonObject().get("model").getAsString());
        return List.copyOf(models);
    }

    private boolean convert() {
        return convert(new java.util.concurrent.atomic.AtomicBoolean());
    }

    private boolean convert(java.util.concurrent.atomic.AtomicBoolean broken) {
        return BedrockConversion.generate(pack.toFile(), out, new BedrockConverterContext() {
            @Override public MixerLogger logger() {
                return new MixerLogger() {
                    @Override public void info(String message) { }
                    @Override public void warn(String message) { warnings.add(message); }
                    @Override public void collision(String message) { }
                };
            }
            @Override public String pluginVersion() { return "2.4.20"; }
            @Override public boolean isBedrockTargetPresent() { return true; }
            @Override public boolean isBedrockConversionEnabled() { return true; }
            @Override public void deployMappingsIfNeeded(File mappingsFile) { }
            @Override public File previousMappingsFile() { return null; }
            @Override public Map<String, List<String>> declaredBaseItems() {
                if (broken.get()) throw new IllegalStateException("no space left on device");
                return Map.of();
            }
        });
    }
}
