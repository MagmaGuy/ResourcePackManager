package com.magmaguy.resourcepackmanager.mixer.optimize;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Byte-identical textures shared between models: which copies go, and what is rewritten to point at the one kept. */
final class DuplicateTexturesTest {
    private static final byte[] SKIN = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3, 4, 5};
    private static final byte[] OTHER = {(byte) 0x89, 'P', 'N', 'G', 9, 9, 9};
    private final Map<String, byte[]> pack = new LinkedHashMap<>();

    /** Two goblins whose models each carry their own copy of the same skin, both listed in the blocks atlas. */
    private void twoGoblins() {
        pack.put("assets/fmm/textures/entity/goblin_a/skin.png", SKIN);
        pack.put("assets/fmm/textures/entity/goblin_b/skin.png", SKIN);
        pack.put("assets/fmm/textures/entity/goblin_b/hat.png", OTHER);
        text("assets/fmm/models/goblin_a/body.json", "{\"textures\":{\"0\":\"fmm:entity/goblin_a/skin\"},\"elements\":[]}");
        text("assets/fmm/models/goblin_b/body.json",
                "{\"textures\":{\"0\":\"fmm:entity/goblin_b/skin\",\"1\":\"fmm:entity/goblin_b/hat\"},\"elements\":[]}");
        text("assets/minecraft/atlases/blocks.json", "{\"sources\":["
                + "{\"type\":\"minecraft:single\",\"resource\":\"fmm:entity/goblin_a/skin\"},"
                + "{\"type\":\"minecraft:single\",\"resource\":\"fmm:entity/goblin_b/hat\"},"
                + "{\"type\":\"minecraft:single\",\"resource\":\"fmm:entity/goblin_b/skin\"}]}");
    }

    @Test
    void secondCopyIsRemovedAndItsModelUsesTheFirst() throws Exception {
        twoGoblins();

        DuplicateTextures.Plan plan = plan();

        assertEquals(Set.of("assets/fmm/textures/entity/goblin_b/skin.png"), plan.removed());
        JsonObject model = json(plan.rewritten().get("assets/fmm/models/goblin_b/body.json"));
        assertEquals("fmm:entity/goblin_a/skin", model.getAsJsonObject("textures").get("0").getAsString());
        assertEquals("fmm:entity/goblin_b/hat", model.getAsJsonObject("textures").get("1").getAsString());
        assertTrue(model.has("elements"), "the rest of the model is carried over");
        assertFalse(plan.rewritten().containsKey("assets/fmm/models/goblin_a/body.json"), "the first copy's model is untouched");
    }

    @Test
    void atlasListsTheKeptTextureOnce() throws Exception {
        twoGoblins();

        JsonArray sources = json(plan().rewritten().get("assets/minecraft/atlases/blocks.json")).getAsJsonArray("sources");

        assertEquals(2, sources.size());
        assertEquals("fmm:entity/goblin_a/skin", sources.get(0).getAsJsonObject().get("resource").getAsString());
        assertEquals("fmm:entity/goblin_b/hat", sources.get(1).getAsJsonObject().get("resource").getAsString());
    }

    @Test
    void atlasThatOnlyListedTheRemovedCopyNowListsTheKeptOne() throws Exception {
        twoGoblins();
        text("assets/minecraft/atlases/blocks.json",
                "{\"sources\":[{\"type\":\"single\",\"resource\":\"fmm:entity/goblin_b/skin\"}]}");

        JsonArray sources = json(plan().rewritten().get("assets/minecraft/atlases/blocks.json")).getAsJsonArray("sources");

        assertEquals(1, sources.size());
        assertEquals("fmm:entity/goblin_a/skin", sources.get(0).getAsJsonObject().get("resource").getAsString());
    }

    @Test
    void copyNamedAnywhereElseIsKept() throws Exception {
        twoGoblins();
        text("assets/fmm/font/icons.json",
                "{\"providers\":[{\"type\":\"bitmap\",\"file\":\"fmm:entity/goblin_b/skin.png\",\"chars\":[\"a\"]}]}");

        DuplicateTextures.Plan plan = plan();

        assertTrue(plan.removed().isEmpty(), "a font draws from this file by its path, which is not rewritten");
        assertTrue(plan.rewritten().isEmpty());
    }

    @Test
    void copyTheAtlasServesUnderAnotherNameIsKept() throws Exception {
        twoGoblins();
        text("assets/minecraft/atlases/blocks.json", "{\"sources\":[{\"type\":\"single\","
                + "\"resource\":\"other:safe/copy\",\"sprite\":\"fmm:entity/goblin_b/skin\"}]}");

        assertTrue(plan().removed().isEmpty());
    }

    @Test
    void animatedVanillaAndUnusedCopiesAreKept() throws Exception {
        twoGoblins();
        // animated: its frame timing sits beside it
        text("assets/fmm/textures/entity/goblin_b/skin.png.mcmeta", "{\"animation\":{}}");
        // vanilla namespace: the client finds these by path
        pack.put("assets/minecraft/textures/block/a.png", OTHER);
        pack.put("assets/minecraft/textures/block/b.png", OTHER);
        // no model names it, so how it is used is unknown
        pack.put("assets/fmm/textures/entity/spare/hat.png", OTHER);

        assertTrue(plan().removed().isEmpty());
    }

    @Test
    void texturesFoundByConventionAreKept() throws Exception {
        pack.put("assets/fmm/textures/entity/equipment/humanoid/a.png", SKIN);
        pack.put("assets/fmm/textures/entity/equipment/humanoid/b.png", SKIN);
        text("assets/fmm/models/x.json", "{\"textures\":{\"0\":\"fmm:entity/equipment/humanoid/b\"}}");

        assertTrue(plan().removed().isEmpty(), "equipment layers are looked up by name, not through models");
    }

    @Test
    void copyNoAtlasListsByNameIsKept() throws Exception {
        twoGoblins();
        pack.remove("assets/minecraft/atlases/blocks.json");

        assertTrue(plan().removed().isEmpty(), "without a listing there is no telling which atlas it belongs to");
    }

    @Test
    void copyInAFolderAnAtlasScansIsKeptWhenTheKeptTextureIsOutsideThatFolder() throws Exception {
        twoGoblins();
        text("assets/fmm/atlases/special.json",
                "{\"sources\":[{\"type\":\"directory\",\"source\":\"entity/goblin_b\",\"prefix\":\"entity/goblin_b/\"}]}");

        assertTrue(plan().removed().isEmpty(), "the model would then draw from a texture that atlas does not hold");
    }

    @Test
    void folderScanCoveringBothCopiesChangesNothing() throws Exception {
        twoGoblins();
        text("assets/fmm/atlases/special.json",
                "{\"sources\":[{\"type\":\"directory\",\"source\":\"entity\",\"prefix\":\"entity/\"}]}");

        assertEquals(Set.of("assets/fmm/textures/entity/goblin_b/skin.png"), plan().removed());
    }

    @Test
    void atlasSourceOfAKindThisDoesNotUnderstandStopsEverything() throws Exception {
        twoGoblins();
        text("assets/fmm/atlases/special.json",
                "{\"sources\":[{\"type\":\"minecraft:unstitch\",\"resource\":\"fmm:sheet\",\"regions\":[]}]}");

        assertTrue(plan().removed().isEmpty());
    }

    @Test
    void firstNameInOrderIsTheOneKeptWhateverTheListingOrder() throws Exception {
        twoGoblins();
        Map<String, byte[]> reversed = new LinkedHashMap<>();
        pack.entrySet().stream().sorted((a, b) -> b.getKey().compareTo(a.getKey())).forEach(e -> reversed.put(e.getKey(), e.getValue()));

        DuplicateTextures.Plan forward = plan();
        DuplicateTextures.Plan backward = DuplicateTextures.plan(reversed.keySet(), reversed::get);

        assertEquals(forward.removed(), backward.removed());
        assertEquals(new String(forward.rewritten().get("assets/fmm/models/goblin_b/body.json"), StandardCharsets.UTF_8),
                new String(backward.rewritten().get("assets/fmm/models/goblin_b/body.json"), StandardCharsets.UTF_8));
    }

    @Test
    void packWithoutDuplicatesChangesNothing() throws Exception {
        pack.put("assets/fmm/textures/entity/a/skin.png", SKIN);
        pack.put("assets/fmm/textures/entity/b/skin.png", OTHER);
        text("assets/fmm/models/a.json", "{\"textures\":{\"0\":\"fmm:entity/a/skin\"}}");

        DuplicateTextures.Plan plan = plan();

        assertTrue(plan.removed().isEmpty());
        assertTrue(plan.rewritten().isEmpty());
    }

    @Test
    void anOverlayReplacingTheKeptTextureKeepsBothCopies() throws Exception {
        twoGoblins();
        // Newer clients draw goblin_a with a different skin; goblin_b must keep the base one.
        pack.put("overlay_26/assets/fmm/textures/entity/goblin_a/skin.png", OTHER);

        DuplicateTextures.Plan plan = plan();

        assertTrue(plan.removed().isEmpty(), "goblin_b would show goblin_a's overlay skin");
        assertTrue(plan.rewritten().isEmpty());
    }

    @Test
    void anOverlayHoldingOnlyTheMetadataOfEitherTextureKeepsBothCopies() throws Exception {
        twoGoblins();
        pack.put("overlay_26/assets/fmm/textures/entity/goblin_b/skin.png.mcmeta",
                "{\"animation\":{}}".getBytes(StandardCharsets.UTF_8));
        assertTrue(plan().removed().isEmpty(), "the copy is animated on newer clients");

        pack.remove("overlay_26/assets/fmm/textures/entity/goblin_b/skin.png.mcmeta");
        pack.put("overlay_26/assets/fmm/textures/entity/goblin_a/skin.png.mcmeta",
                "{\"animation\":{}}".getBytes(StandardCharsets.UTF_8));
        assertTrue(plan().removed().isEmpty(), "the kept texture is animated on newer clients");
    }

    @Test
    void aCopyNamedWithEscapedSlashesIsKept() throws Exception {
        twoGoblins();
        text("assets/fmm/font/icons.json",
                "{\"providers\":[{\"type\":\"bitmap\",\"file\":\"fmm:entity\\/goblin_b\\/skin.png\",\"chars\":[\"a\"]}]}");

        assertTrue(plan().removed().isEmpty(), "the client reads that path as fmm:entity/goblin_b/skin.png");
    }

    @Test
    void aCopyNamedWithUnicodeEscapesIsKept() throws Exception {
        twoGoblins();
        text("assets/fmm/font/icons.json",
                "{\"providers\":[{\"type\":\"bitmap\",\"file\":\"fmm:entity/goblin_\\u0062/skin.png\",\"chars\":[\"a\"]}]}");

        assertTrue(plan().removed().isEmpty(), "the client reads that path as fmm:entity/goblin_b/skin.png");
    }

    @Test
    void aModelNamingTheCopyWithEscapesIsRewrittenLikeAnyOther() throws Exception {
        twoGoblins();
        text("assets/fmm/models/goblin_b/body.json",
                "{\"textures\":{\"0\":\"fmm:entity\\/goblin_b\\/skin\",\"1\":\"fmm:entity/goblin_b/hat\"}}");

        DuplicateTextures.Plan plan = plan();

        assertEquals(Set.of("assets/fmm/textures/entity/goblin_b/skin.png"), plan.removed());
        JsonObject model = json(plan.rewritten().get("assets/fmm/models/goblin_b/body.json"));
        assertEquals("fmm:entity/goblin_a/skin", model.getAsJsonObject("textures").get("0").getAsString());
    }

    @Test
    void anUnreadableJsonFileWithEscapesStopsEverything() throws Exception {
        twoGoblins();
        text("assets/fmm/font/icons.json", "{\"file\":\"fmm:entity\\/goblin_b\\/skin.png\" broken");

        assertTrue(plan().removed().isEmpty(), "its references cannot be read reliably");
    }

    @Test
    void texturesAreDigestedFromAStreamNeverReadWhole() throws Exception {
        twoGoblins();
        DuplicateTextures.Reader streamingOnly = new DuplicateTextures.Reader() {
            @Override
            public byte[] read(String entryName) throws java.io.IOException {
                if (entryName.endsWith(".png")) throw new AssertionError("read whole: " + entryName);
                return pack.get(entryName);
            }

            @Override
            public java.io.InputStream open(String entryName) {
                return new java.io.ByteArrayInputStream(pack.get(entryName));
            }

            @Override
            public long size(String entryName) {
                return pack.get(entryName).length;
            }
        };

        assertEquals(Set.of("assets/fmm/textures/entity/goblin_b/skin.png"),
                DuplicateTextures.plan(pack.keySet(), streamingOnly).removed());
    }

    @Test
    void aTextFileOverThePerFileLimitStopsEverythingWithoutBeingRead() throws Exception {
        twoGoblins();
        text("assets/fmm/lang/en_us.json", "{}");
        DuplicateTextures.Reader reader = new DuplicateTextures.Reader() {
            @Override
            public byte[] read(String entryName) {
                if (entryName.endsWith("en_us.json")) throw new AssertionError("an oversized file was read");
                return pack.get(entryName);
            }

            @Override
            public long size(String entryName) {
                return entryName.endsWith("en_us.json") ? DuplicateTextures.MAX_FILE_BYTES + 1 : pack.get(entryName).length;
            }
        };

        DuplicateTextures.Plan plan = DuplicateTextures.plan(pack.keySet(), reader);

        assertTrue(plan.removed().isEmpty());
        assertTrue(plan.rewritten().isEmpty());
    }

    @Test
    void moreRetainedJsonThanTheBudgetStopsEverything() throws Exception {
        twoGoblins();

        DuplicateTextures.Plan plan = DuplicateTextures.plan(pack.keySet(), pack::get,
                DuplicateTextures.MAX_FILE_BYTES, 64);

        assertTrue(plan.removed().isEmpty(), "the models and atlas naming the copy hold more than 64 bytes");
        assertTrue(plan.rewritten().isEmpty());
    }

    /** demo:a and demo:b are the same bytes, demo:c is other content, and a model draws demo:b. */
    private void aliasedPair(String atlas) {
        pack.put("assets/demo/textures/a.png", SKIN);
        pack.put("assets/demo/textures/b.png", SKIN);
        pack.put("assets/demo/textures/c.png", OTHER);
        text("assets/demo/models/item.json", "{\"textures\":{\"0\":\"demo:b\"}}");
        text("assets/minecraft/atlases/blocks.json", atlas);
    }

    @Test
    void aKeptNameTheAtlasGivesToAnotherTextureKeepsBothCopies() throws Exception {
        // Sharing would point the model at demo:a, and the atlas's demo:a is demo:c's pixels.
        aliasedPair("{\"sources\":[{\"type\":\"single\",\"resource\":\"demo:b\"},"
                + "{\"type\":\"single\",\"resource\":\"demo:c\",\"sprite\":\"demo:a\"}]}");

        DuplicateTextures.Plan plan = plan();

        assertTrue(plan.removed().isEmpty(), plan.removed().toString());
        assertTrue(plan.rewritten().isEmpty(), plan.rewritten().keySet().toString());
    }

    @Test
    void aRemovedNameTheAtlasGivesToAnotherTextureKeepsBothCopies() throws Exception {
        // The model draws the atlas's demo:b, which is demo:c's pixels; demo:a would be other pixels.
        aliasedPair("{\"sources\":[{\"type\":\"single\",\"resource\":\"demo:a\"},"
                + "{\"type\":\"single\",\"resource\":\"demo:c\",\"sprite\":\"demo:b\"}]}");

        DuplicateTextures.Plan plan = plan();

        assertTrue(plan.removed().isEmpty(), plan.removed().toString());
        assertTrue(plan.rewritten().isEmpty(), plan.rewritten().keySet().toString());
    }

    @Test
    void aKeptNameAFolderScanGivesToAnotherTextureKeepsBothCopies() throws Exception {
        // A folder scan whose prefix is not its folder names demo:other/a's sprite demo:a.
        aliasedPair("{\"sources\":[{\"type\":\"single\",\"resource\":\"demo:b\"},"
                + "{\"type\":\"directory\",\"source\":\"other\",\"prefix\":\"\"}]}");
        pack.put("assets/demo/textures/other/a.png", OTHER);

        DuplicateTextures.Plan plan = plan();

        assertTrue(plan.removed().isEmpty(), plan.removed().toString());
        assertTrue(plan.rewritten().isEmpty(), plan.rewritten().keySet().toString());
    }

    @Test
    void aKeptNameAFolderScanGivesToATextureOnlyAnOverlayHoldsKeepsBothCopies() throws Exception {
        // The scanned folder is empty in the pack itself. An overlay puts other/a there, and a client that uses the
        // overlay draws its pixels as the sprite demo:a.
        aliasedPair("{\"sources\":[{\"type\":\"single\",\"resource\":\"demo:b\"},"
                + "{\"type\":\"directory\",\"source\":\"other\",\"prefix\":\"\"}]}");
        pack.put("newer_clients/assets/demo/textures/other/a.png", OTHER);

        DuplicateTextures.Plan plan = plan();

        assertTrue(plan.removed().isEmpty(), plan.removed().toString());
        assertTrue(plan.rewritten().isEmpty(), plan.rewritten().keySet().toString());
    }

    @Test
    void aCopyAFolderScanServesUnderAnotherNameIsKept() throws Exception {
        // A scan of "other" with an empty prefix makes the sprites demo:a and demo:b out of demo:other/a and
        // demo:other/b. Taking other/b out of the pack would take the sprite demo:b with it.
        pack.put("assets/demo/textures/other/a.png", SKIN);
        pack.put("assets/demo/textures/other/b.png", SKIN);
        text("assets/demo/models/item.json", "{\"textures\":{\"0\":\"demo:other/b\",\"1\":\"demo:b\"}}");
        text("assets/minecraft/atlases/blocks.json", "{\"sources\":[{\"type\":\"single\",\"resource\":\"demo:other/b\"},"
                + "{\"type\":\"directory\",\"source\":\"other\",\"prefix\":\"\"}]}");

        DuplicateTextures.Plan plan = plan();

        assertTrue(plan.removed().isEmpty(), plan.removed().toString());
        assertTrue(plan.rewritten().isEmpty(), plan.rewritten().keySet().toString());
    }

    @Test
    void aTextureASingleSourceServesUnderAnotherNameIsNeverACopyToRemove() throws Exception {
        // demo:b is drawn by a model as itself and served as the sprite demo:shown; it must stay in the pack.
        pack.put("assets/demo/textures/a.png", SKIN);
        pack.put("assets/demo/textures/b.png", SKIN);
        text("assets/demo/models/item.json", "{\"textures\":{\"0\":\"demo:b\",\"1\":\"demo:shown\"}}");
        text("assets/minecraft/atlases/blocks.json", "{\"sources\":[{\"type\":\"single\",\"resource\":\"demo:b\"},"
                + "{\"type\":\"single\",\"resource\":\"demo:b\",\"sprite\":\"demo:shown\"}]}");

        DuplicateTextures.Plan plan = plan();

        assertTrue(plan.removed().isEmpty(), plan.removed().toString());
        assertTrue(plan.rewritten().isEmpty(), plan.rewritten().keySet().toString());
    }

    @Test
    void sharingOnePairLeavesEveryOtherListingWhereItWas() throws Exception {
        // The client takes the last source that names a sprite. demo:x is listed, then given demo:y's pixels, then
        // listed again as itself; that last listing has to survive the sharing of demo:a and demo:b.
        pack.put("assets/demo/textures/a.png", SKIN);
        pack.put("assets/demo/textures/b.png", SKIN);
        pack.put("assets/demo/textures/x.png", OTHER);
        pack.put("assets/demo/textures/y.png", new byte[]{(byte) 0x89, 'P', 'N', 'G', 7, 7});
        text("assets/demo/models/item.json", "{\"textures\":{\"0\":\"demo:b\"}}");
        String others = "{\"type\":\"single\",\"resource\":\"demo:x\"},"
                + "{\"type\":\"single\",\"resource\":\"demo:y\",\"sprite\":\"demo:x\"},"
                + "{\"type\":\"single\",\"resource\":\"demo:x\",\"sprite\":\"demo:x\"}";
        text("assets/minecraft/atlases/blocks.json",
                "{\"sources\":[{\"type\":\"single\",\"resource\":\"demo:b\"}," + others + "]}");

        DuplicateTextures.Plan plan = plan();

        assertEquals(Set.of("assets/demo/textures/b.png"), plan.removed());
        assertEquals(JsonParser.parseString("{\"sources\":[{\"type\":\"single\",\"resource\":\"demo:a\"}," + others + "]}"),
                json(plan.rewritten().get("assets/minecraft/atlases/blocks.json")));
    }

    @Test
    void aCopyInAFolderTheClientScansByItselfIsKeptWhenTheKeptTextureIsOutsideIt() throws Exception {
        // Every client stitches textures/item and textures/block without being told. Only clients that load the
        // overlay see its atlas, so for the others demo:a would be in no atlas at all.
        for (String folder : new String[]{"item", "block", "entity/chest"}) {
            pack.clear();
            pack.put("assets/demo/textures/a.png", SKIN);
            pack.put("assets/demo/textures/" + folder + "/b.png", SKIN);
            text("assets/demo/models/thing.json", "{\"textures\":{\"layer0\":\"demo:" + folder + "/b\"}}");
            text("newer_clients/assets/minecraft/atlases/items.json",
                    "{\"sources\":[{\"type\":\"single\",\"resource\":\"demo:" + folder + "/b\"}]}");

            DuplicateTextures.Plan plan = plan();

            assertTrue(plan.removed().isEmpty(), folder + ": " + plan.removed());
            assertTrue(plan.rewritten().isEmpty(), folder + ": " + plan.rewritten().keySet());
        }
    }

    @Test
    void anAliasElsewhereLeavesOtherPairsShared() throws Exception {
        twoGoblins();
        pack.put("assets/demo/textures/c.png", new byte[]{(byte) 0x89, 'P', 'N', 'G', 7});
        text("assets/minecraft/atlases/blocks.json", "{\"sources\":["
                + "{\"type\":\"minecraft:single\",\"resource\":\"fmm:entity/goblin_a/skin\"},"
                + "{\"type\":\"minecraft:single\",\"resource\":\"fmm:entity/goblin_b/hat\"},"
                + "{\"type\":\"minecraft:single\",\"resource\":\"fmm:entity/goblin_b/skin\"},"
                + "{\"type\":\"single\",\"resource\":\"demo:c\",\"sprite\":\"demo:unrelated\"}]}");

        assertEquals(Set.of("assets/fmm/textures/entity/goblin_b/skin.png"), plan().removed());
    }

    private DuplicateTextures.Plan plan() throws Exception {
        return DuplicateTextures.plan(pack.keySet(), pack::get);
    }

    private void text(String name, String content) {
        pack.put(name, content.getBytes(StandardCharsets.UTF_8));
    }

    private static JsonObject json(byte[] content) {
        return JsonParser.parseString(new String(content, StandardCharsets.UTF_8)).getAsJsonObject();
    }
}
