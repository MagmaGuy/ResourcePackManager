package com.magmaguy.resourcepackmanager.bedrock.generic;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * FreeMinecraftModels writes one items definition per bone, and a bone only ever shows on
 * leather horse armor. Guessing ten more base items per bone gave one server 32,005 Geyser
 * custom items for 3,078 models, more than the 16-bit ids Geyser writes them with can number.
 */
class BaseItemResolverFreeMinecraftModelsBoneTest {
    private static final String BONE_CARRIER = "minecraft:leather_horse_armor";

    @TempDir
    Path directory;

    private ItemsDefinition freeMinecraftModels(String path) throws Exception {
        Path items = directory.resolve("assets/freeminecraftmodels/items/" + path + ".json");
        Files.createDirectories(items.getParent());
        Files.writeString(items, "{\"model\": {\"type\": \"minecraft:model\", \"model\": \"freeminecraftmodels:"
                + path + "\"}}");
        return new ItemsDefinition("freeminecraftmodels", path, items.toFile(), new JsonObject());
    }

    private List<String> resolve(ItemsDefinition definition, Map<String, List<String>> declared, List<String> carriers) {
        return BaseItemResolver.resolve(definition, new AssetResolver(directory.toFile()), declared, carriers);
    }

    private static List<String> guessesThenBoneCarrier(List<String> guesses) {
        List<String> bases = new ArrayList<>(guesses);
        bases.add(BONE_CARRIER);
        return bases;
    }

    @Test
    void aBoneMapsOnlyUnderTheBoneCarrier() throws Exception {
        assertEquals(List.of(BONE_CARRIER), resolve(freeMinecraftModels("em_ghoul/head"), Map.of(), List.of()),
                "a bone nothing declares must not also map under the ten generic fallback items");
    }

    /** After FreeMinecraftModels 2.19.4 a model's bones share {@code items/bones/<model>.json}. */
    @Test
    void aModelsSharedBoneDefinitionMapsOnlyUnderTheBoneCarrier() throws Exception {
        assertEquals(List.of(BONE_CARRIER), resolve(freeMinecraftModels("bones/em_ghoul"), Map.of(), List.of()));
        assertEquals(List.of(BONE_CARRIER), resolve(freeMinecraftModels("bones/em_knight_sword"), Map.of(), List.of()),
                "a model called sword is not a sword either");
    }

    @Test
    void aBoneNamedLikeAToolMapsOnlyUnderTheBoneCarrier() throws Exception {
        assertEquals(List.of(BONE_CARRIER), resolve(freeMinecraftModels("em_knight/sword_arm"), Map.of(), List.of()),
                "a bone called sword_arm is not a sword: none of the six guessed swords");
    }

    @Test
    void aBoneInANestedFolderMapsOnlyUnderTheBoneCarrier() throws Exception {
        assertEquals(List.of(BONE_CARRIER),
                resolve(freeMinecraftModels("em_ghoul/left_arm/hand"), Map.of(), List.of()));
        // Windows scans can hand the relative path over with backslashes.
        assertEquals(List.of(BONE_CARRIER), resolve(new ItemsDefinition("freeminecraftmodels", "em_ghoul\\head",
                freeMinecraftModels("em_ghoul/head").file(), new JsonObject()), Map.of(), List.of()));
    }

    @Test
    void aDisplayModelKeepsItsGuessedBaseItems() throws Exception {
        assertEquals(guessesThenBoneCarrier(FilenameHeuristic.genericFallback()),
                resolve(freeMinecraftModels("display/em_chair"), Map.of(), List.of()),
                "a display model can sit in a player's hand on any base item, so its guesses stay");
        assertEquals(List.of("minecraft:stick", BONE_CARRIER),
                resolve(freeMinecraftModels("display/fmm_default_arcane_wand"), Map.of(), List.of()));
    }

    @Test
    void aParticleSpriteKeepsItsGuessedBaseItems() throws Exception {
        assertEquals(guessesThenBoneCarrier(FilenameHeuristic.genericFallback()),
                resolve(freeMinecraftModels("particle/fmm_default_arcane_wand_particles/0"), Map.of(), List.of()));
    }

    @Test
    void aDeclaredOrPackCarriedBoneKeepsWhatItResolvedToBefore() throws Exception {
        assertEquals(List.of("minecraft:paper", BONE_CARRIER, "minecraft:bone"),
                resolve(freeMinecraftModels("em_ghoul/head"),
                        Map.of("freeminecraftmodels:em_ghoul/head", List.of("minecraft:bone")), List.of()),
                "a producer that names a base item for a bone is taken at its word");
        assertEquals(List.of("minecraft:carved_pumpkin", BONE_CARRIER),
                resolve(freeMinecraftModels("em_ghoul/head"), Map.of(), List.of("minecraft:carved_pumpkin")),
                "a base item the pack itself puts the bone on stays");
    }

    @Test
    void otherNamespacesKeepTheHeuristic() throws Exception {
        Path items = directory.resolve("assets/pack/items/em_ghoul/head.json");
        Files.createDirectories(items.getParent());
        Files.writeString(items, "{\"model\": {\"type\": \"minecraft:model\", \"model\": \"pack:em_ghoul/head\"}}");
        assertEquals(FilenameHeuristic.genericFallback(), resolve(
                new ItemsDefinition("pack", "em_ghoul/head", items.toFile(), new JsonObject()), Map.of(), List.of()));
    }
}
