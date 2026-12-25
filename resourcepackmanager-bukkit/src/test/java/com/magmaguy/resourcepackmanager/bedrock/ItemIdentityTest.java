package com.magmaguy.resourcepackmanager.bedrock;

import com.google.gson.JsonParser;
import com.magmaguy.resourcepackmanager.bedrock.generic.ItemComponentSnapshot;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * When a custom item counts as changed, so that the Bedrock pack is converted again. Item plugins can give an
 * item another id, time, lore or damage each time it is built.
 */
class ItemIdentityTest {
    private static final String PLAIN_IRON_HELMET = "{\"minecraft:max_stack_size\":1,\"minecraft:equippable\":{\"slot\":\"head\"},"
            + "\"minecraft:attribute_modifiers\":[{\"type\":\"minecraft:armor\",\"id\":\"minecraft:armor.helmet\",\"amount\":2.0,"
            + "\"operation\":\"add_value\",\"slot\":\"head\"}]}";

    @Test
    void whatOnlyTheServerUsesDoesNotCount() throws Exception {
        String first = digest(item("1111", "Forged at 1766600000", 4.7, 3));
        String second = digest(item("2222", "Forged at 1766699999", 5.2, 3));
        assertEquals(first, second);
    }

    @Test
    void theOrderInWhichItemsAreReadDoesNotCount() throws Exception {
        ItemComponentSnapshot helmet = item("1111", "a", 1, 3);
        ItemComponentSnapshot food = stack("minecraft:paper", "{\"minecraft:item_model\":\"my:bread\",\"minecraft:food\":{\"nutrition\":4,\"saturation\":2.0}}");
        assertEquals(digest(helmet, food), digest(food, helmet));
    }

    @Test
    void everythingThatChangesTheItemOnBedrockCounts() throws Exception {
        String before = digest(item("1111", "a", 1, 3));
        assertNotEquals(before, digest(item("1111", "a", 1, 5)), "armor points");
        String patch = "{\"minecraft:item_model\":\"my:hat\",\"minecraft:max_stack_size\":16}";
        String hat = digest(stack("minecraft:paper", patch));
        for (Map.Entry<String, ItemComponentSnapshot> changed : Map.of(
                "model", stack("minecraft:paper", patch.replace("my:hat", "my:cap")),
                "stack size", stack("minecraft:paper", patch.replace("16", "8")),
                "base item", stack("minecraft:stick", patch),
                "a new component", stack("minecraft:paper", patch.replace("}", ",\"minecraft:food\":{\"nutrition\":4,\"saturation\":2.0}}")),
                "a removed one", stack("minecraft:paper", patch.replace("}", ",\"!minecraft:consumable\":{}}")),
                "dye", stack("minecraft:paper", patch.replace("}", ",\"minecraft:dyed_color\":255}")),
                "custom model data", stack("minecraft:paper", patch.replace("}", ",\"minecraft:custom_model_data\":{\"floats\":[7.0]}}"))).entrySet())
            assertNotEquals(hat, digest(changed.getValue()), changed.getKey());
        assertNotEquals(hat, digest(stack("minecraft:paper", patch), stack("minecraft:paper", patch)), "a second item on the model");
    }

    /** A helmet the way MythicMobs can build it: with an id, a time and a damage of its own each time. */
    private static ItemComponentSnapshot item(String uuid, String lore, double damage, int armor) {
        return stack("minecraft:iron_helmet", "{\"minecraft:item_model\":\"my:helmet\",\"minecraft:lore\":[\"" + lore + "\"],"
                + "\"minecraft:custom_data\":{\"id\":\"" + uuid + "\"},\"minecraft:attribute_modifiers\":["
                + "{\"type\":\"minecraft:armor\",\"id\":\"my:" + uuid + "\",\"amount\":" + armor + ",\"operation\":\"add_value\",\"slot\":\"head\"},"
                + "{\"type\":\"minecraft:attack_damage\",\"id\":\"my:d" + uuid + "\",\"amount\":" + damage + ",\"operation\":\"add_value\",\"slot\":\"head\"}]}");
    }

    private static ItemComponentSnapshot stack(String base, String patch) {
        return new ItemComponentSnapshot("MythicMobs", "item", base, JsonParser.parseString(patch).getAsJsonObject(),
                JsonParser.parseString(base.equals("minecraft:iron_helmet") ? PLAIN_IRON_HELMET
                        : "{\"minecraft:max_stack_size\":64,\"minecraft:consumable\":{}}").getAsJsonObject());
    }

    private static String digest(ItemComponentSnapshot... items) throws Exception {
        BukkitBedrockConverterContext context = new BukkitBedrockConverterContext();
        set(context, "declaredItemComponents", List.of(items));
        set(context, "declaredBaseItems", Map.of());
        return context.declaredBaseItemsDigest();
    }

    private static void set(Object owner, String name, Object value) throws Exception {
        Field field = BukkitBedrockConverterContext.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(owner, value);
    }
}
