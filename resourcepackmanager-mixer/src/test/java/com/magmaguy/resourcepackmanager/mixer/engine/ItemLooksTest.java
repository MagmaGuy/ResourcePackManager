package com.magmaguy.resourcepackmanager.mixer.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two packs that tell their custom items apart in different ways. {@link #look} answers as the client does, so
 * every item can be compared with what its own pack shows alone.
 */
class ItemLooksTest {
    private static final String FLAT = "{\"type\":\"model\",\"model\":\"%s\"}";
    private static final String NUMBER = "{\"type\":\"minecraft:range_dispatch\",\"property\":\"minecraft:custom_model_data\","
            + "\"entries\":[{\"threshold\":%s,\"model\":%s}],\"fallback\":%s}";
    private static final String TEXT = "{\"type\":\"select\",\"property\":\"custom_model_data\","
            + "\"cases\":[{\"when\":\"%s\",\"model\":%s}],\"fallback\":%s}";

    @Test
    void aNumberInOnePackAndATextInTheOtherBothWork() {
        JsonObject merged = join(NUMBER.formatted(7, flat("high:seven"), flat("high:plain")),
                TEXT.formatted("ruby", flat("low:ruby"), flat("low:plain")));
        assertEquals("high:seven", look(merged, Map.of("number0", 7)));
        assertEquals("low:ruby", look(merged, Map.of("text0", "ruby")));
        assertEquals("high:plain", look(merged, Map.of()));
        assertEquals("high:seven", look(merged, Map.of("number0", 7, "text0", "ruby")), "the higher priority pack first");
    }

    @Test
    void anotherLookForThePlainItemDoesNotHideTheOtherPacksItems() {
        String items = NUMBER.formatted(7, flat("low:seven"), flat("low:plain"));
        JsonObject merged = join(flat("high:plain"), items);
        assertEquals("low:seven", look(merged, Map.of("number0", 7)));
        assertEquals("high:plain", look(merged, Map.of()));
        assertEquals(JsonParser.parseString(items), join(items, flat("low:other")));
    }

    /** Taking the states apart would show one pack's bow at rest and the other's when it is drawn. */
    @Test
    void theStatesOfALookStayTogether() {
        String drawn = "{\"type\":\"condition\",\"property\":\"using_item\",\"on_true\":%s,\"on_false\":%s}";
        JsonObject merged = join(flat("high:bow"), drawn.formatted(flat("low:drawn"), flat("low:bow")));
        assertEquals("high:bow", look(merged, Map.of("using", true)));
        merged = join(NUMBER.formatted(7, flat("high:seven"), flat("high:bow")),
                drawn.formatted(NUMBER.formatted(9, flat("low:nine_drawn"), flat("low:drawn")), NUMBER.formatted(9, flat("low:nine"), flat("low:bow"))));
        assertEquals("low:nine_drawn", look(merged, Map.of("number0", 9, "using", true)));
        assertEquals("low:nine", look(merged, Map.of("number0", 9)));
        assertEquals("high:seven", look(merged, Map.of("number0", 7, "using", true)));
        assertEquals("high:bow", look(merged, Map.of("using", true)));
    }

    /** Found with real packs: a mace changed its art when it was worn down to a fifth. */
    @Test
    void aWornOutItemKeepsTheArtOfItsPack() {
        String worn = "{\"type\":\"range_dispatch\",\"property\":\"damage\",\"entries\":[{\"threshold\":0,\"model\":%s},{\"threshold\":0.8,\"model\":%s}]}";
        String low = worn.formatted(flat("low:new"), flat("low:worn"));
        assertEquals("high:mace", look(join(flat("high:mace"), low), Map.of("damage", 0.9)));
        JsonObject merged = join(NUMBER.formatted(7, flat("high:seven"), flat("high:mace")), low);
        assertEquals("high:mace", look(merged, Map.of("damage", 0.9)));
        merged = join(worn.formatted(flat("high:new"), flat("high:worn")), NUMBER.formatted(9, flat("low:nine"), flat("low:mace")));
        assertEquals("high:worn", look(merged, Map.of("damage", 0.9)));
        assertEquals("low:nine", look(merged, Map.of("damage", 0.9, "number0", 9)));
        // Minecraft's own compass asks for a lodestone in the same way as packs ask for their items.
        String compass = "{\"type\":\"condition\",\"property\":\"has_component\",\"component\":\"minecraft:lodestone_tracker\",\"on_true\":%s,\"on_false\":%s}";
        assertEquals(json(flat("high:compass")), join(flat("high:compass"), compass.formatted(flat("low:lodestone"), flat("low:compass"))));
    }

    /** Found with real packs that both go by the hand, the trim and the name: 71 KB became 1.4 MB. */
    @Test
    void twoPacksThatGoByTheSameStatesDoNotMultiply() {
        StringBuilder[] cases = {new StringBuilder(), new StringBuilder()};
        for (int hand = 0; hand < 12; hand++) for (int pack = 0; pack < 2; pack++)
            cases[pack].append(hand == 0 ? "" : ",").append("{\"when\":\"place").append(hand).append("\",\"model\":")
                    .append(TEXT.formatted("name" + pack, flat("p" + pack + ":named" + hand), flat("p" + pack + ":plain" + hand))).append("}");
        String state = "{\"type\":\"select\",\"property\":\"display_context\",\"cases\":[%s],\"fallback\":%s}";
        String high = state.formatted(cases[0], flat("high:other")), low = state.formatted(cases[1], flat("low:other"));
        JsonObject merged = join(high, low);
        assertTrue(merged.toString().length() < high.length() + low.length(), merged::toString);
        assertEquals("p1:named3", look(merged, Map.of("context", "place3", "text0", "name1")));
        assertEquals("p0:plain3", look(merged, Map.of("context", "place3")));
        assertEquals("high:other", look(merged, Map.of("context", "elsewhere", "text0", "name1")), "the lower pack has no look of its own there");
    }

    /** Found with three real packs, whose crossbow became 25 MB. */
    @Test
    void looksThatWouldBecomeTooLargeAreNotJoined() {
        StringBuilder states = new StringBuilder(), names = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            states.append(i == 0 ? "" : ",").append("{\"when\":\"s").append(i).append("\",\"model\":")
                    .append(NUMBER.formatted(1, flat("high:a" + i), flat("high:b" + i))).append("}");
            names.append(i == 0 ? "" : ",").append("{\"when\":\"n").append(i).append("\",\"model\":").append(flat("low:" + i)).append("}");
        }
        assertNull(join("{\"type\":\"select\",\"property\":\"block_state\",\"block_state_property\":\"level\",\"cases\":[" + states + "]}",
                "{\"type\":\"select\",\"property\":\"custom_model_data\",\"cases\":[" + names + "],\"fallback\":" + flat("low:plain") + "}"));
    }

    /** What is written into the gaps of the other pack, once for each name or once for each branch counts as well. */
    @Test
    void everythingThatIsWrittenAgainCountsTowardsTheLimit() {
        StringBuilder gaps = new StringBuilder(), states = new StringBuilder(), names = new StringBuilder(), cases = new StringBuilder();
        for (int i = 1; i <= 2000; i++) {
            String comma = i == 1 ? "" : ",";
            gaps.append(comma).append("{\"threshold\":").append(i).append(",\"model\":{\"type\":\"range_dispatch\",\"property\":"
                    + "\"custom_model_data\",\"entries\":[{\"threshold\":1,\"model\":").append(flat("high:" + i)).append("}]}}");
            states.append(comma).append("{\"threshold\":").append(i).append(",\"model\":").append(flat("low:" + i)).append("}");
            names.append(comma).append("\"n").append(i).append("\"");
            cases.append(comma).append("{\"when\":\"c").append(i).append("\",\"model\":").append(flat("high:" + i)).append("}");
        }
        String time = "{\"type\":\"range_dispatch\",\"property\":\"%s\",\"entries\":[%s],\"fallback\":%s}";
        String text = "{\"type\":\"select\",\"property\":\"custom_model_data\",\"cases\":[%s],\"fallback\":%s%s}";
        String look = time.formatted("compass", states, flat("low:plain"));
        assertNull(join(time.formatted("time", gaps, flat("high:plain")), look), "gaps");
        String named = "{\"when\":[" + names + "],\"model\":" + look + "}";
        assertNull(join(text.formatted(named, flat("high:plain"), ""), TEXT.formatted("x", flat("low:x"), flat("low:plain"))), "names");
        assertNull(join(text.formatted(cases, flat("high:plain"), ",\"transformation\":[" + names + "]"),
                TEXT.formatted("x", flat("low:x"), flat("low:plain"))), "branches");
        assertEquals("low:x", look(join(text.formatted(cases, flat("high:plain"), ""), TEXT.formatted("x", flat("low:x"), flat("low:plain"))),
                Map.of("text0", "x")), "many items are no copies");
    }

    /** Found with real packs. The client reads neither the field nor a list without cases. */
    @Test
    void fieldsAndListsWithoutAMeaningDoNotKeepPacksApart() {
        JsonObject merged = join(TEXT.formatted("ruby", flat("high:ruby"), flat("high:plain")).replaceFirst("\\{", "{\"model\":\"left over\","),
                TEXT.formatted("jade", flat("low:jade"), flat("low:plain")));
        assertEquals(2, merged.getAsJsonArray("cases").size(), merged::toString);
        String empty = "{\"type\":\"select\",\"property\":\"custom_model_data\",\"cases\":[],\"fallback\":" + flat("high:plain") + "}";
        merged = join(empty, NUMBER.formatted(9, flat("low:nine"), flat("low:plain")));
        assertFalse(merged.toString().contains("[]"), "Minecraft refuses the whole file: " + merged);
        assertEquals("low:nine", look(merged, Map.of("number0", 9)));
        assertEquals("high:plain", look(merged, Map.of()));
    }

    /** Found with real packs of potions. The client refuses a file in which one value has two looks. */
    @Test
    void oneValueInTwoSpellingsIsOneValue() {
        String potions = "{\"type\":\"select\",\"property\":\"component\",\"component\":\"potion_contents\",\"cases\":[{\"when\":%s,\"model\":%s}]}";
        JsonObject merged = join(potions.formatted("\"minecraft:luck\"", flat("high:luck")), potions.formatted("\"luck\"", flat("low:luck")));
        assertEquals("[\"high:luck\"]", merged.getAsJsonArray("cases").toString().replaceAll(".*\"model\":(\"[a-z:]+\").*", "[$1]"));
        assertEquals(1, merged.getAsJsonArray("cases").size(), merged::toString);
        // The client reads both forms, so the second must not come into the same list.
        merged = join(potions.formatted("\"luck\"", flat("high:luck")), potions.formatted("{\"potion\":\"luck\"}", flat("low:luck")));
        assertEquals(1, merged.getAsJsonArray("cases").size(), merged::toString);
        // A text is what somebody chose, and there the difference counts.
        merged = join(TEXT.formatted("minecraft:ruby", flat("high:ruby"), flat("high:plain")), TEXT.formatted("ruby", flat("low:ruby"), flat("low:plain")));
        assertEquals(2, merged.getAsJsonArray("cases").size(), merged::toString);
    }

    /** Found with real packs: one asks for a number at once, the other first whether there is any. */
    @Test
    void aQuestionThatOnlyLeadsToTheNextIsNoAnswer() {
        String gate = "{\"type\":\"condition\",\"property\":\"has_component\",\"component\":\"custom_model_data\",\"on_true\":%s,\"on_false\":%s}";
        String gated = gate.formatted(NUMBER.formatted(9, flat("low:nine"), flat("low:unknown")), flat("low:sword"));
        String open = NUMBER.formatted(7, flat("high:seven"), flat("high:sword"));
        for (JsonObject merged : List.of(join(open, gated), join(gated.replace("low:", "high:").replace("nine", "seven").replace(":9,", ":7,"),
                NUMBER.formatted(9, flat("low:nine"), flat("low:sword"))))) {
            assertEquals("high:seven", look(merged, Map.of("number0", 7, "holds", "custom_model_data")));
            assertEquals("low:nine", look(merged, Map.of("number0", 9, "holds", "custom_model_data")));
            assertEquals("high:sword", look(merged, Map.of()));
        }
        assertEquals("high:sword", look(join(open, gated), Map.of("number0", 3, "holds", "custom_model_data")), "a number no pack knows");
    }

    /** Two versions of one pack, of which only one asks first whether there is a name. */
    @Test
    void aQuestionWithoutAnyAnswerLeftIsNoAnswer() {
        String names = "{\"type\":\"select\",\"property\":\"component\",\"component\":\"custom_name\",\"cases\":[{\"when\":\"%s\",\"model\":%s}],\"fallback\":%s}";
        String gate = "{\"type\":\"condition\",\"property\":\"has_component\",\"component\":\"custom_name\",\"on_true\":%s,\"on_false\":%s}";
        String high = names.formatted("Excalibur", flat("high:excalibur"), flat("high:sword"));
        for (String unknown : List.of("low:sword", "low:tagged")) {
            String low = gate.formatted(names.formatted("Excalibur", flat("low:excalibur"), flat(unknown)), flat("low:sword"));
            JsonObject merged = join(high, low);
            assertEquals("high:sword", look(merged, Map.of("named", "Bob", "holds", "custom_name")), "renamed in an anvil");
            assertEquals("high:excalibur", look(merged, Map.of("named", "Excalibur", "holds", "custom_name")));
            assertEquals("high:sword", look(merged, Map.of()));
            merged = ItemLooks.merge(merged, json(names.formatted("Mjolnir", flat("third:mjolnir"), flat("third:sword"))));
            assertEquals("third:mjolnir", look(merged, Map.of("named", "Mjolnir", "holds", "custom_name")), "a third pack");
            assertEquals("high:sword", look(merged, Map.of("named", "Bob", "holds", "custom_name")));
            // Without a look for the plain item in the higher pack, the lower one's counts, also for a renamed item.
            merged = join(high.replace(",\"fallback\":" + flat("high:sword"), ""), low);
            assertEquals(unknown, look(merged, Map.of("named", "Bob", "holds", "custom_name")));
            assertEquals("low:sword", look(merged, Map.of()));
        }
        // The same where the numbers behind the question are left out, because the higher pack has some in its layers.
        String layers = "{\"type\":\"composite\",\"models\":[" + flat("high:base") + "," + NUMBER.formatted(7, flat("high:seven"), flat("high:layer")) + "]}";
        JsonObject merged = join(layers, gate.formatted(NUMBER.formatted(9, flat("low:nine"), flat("low:sword")),
                TEXT.formatted("ruby", flat("low:ruby"), flat("low:sword"))));
        assertEquals("low:ruby", look(merged, Map.of("text0", "ruby")));
        assertFalse(merged.toString().contains("custom_name") || merged.toString().contains("low:sword"), merged::toString);
    }

    /** The higher pack has numbers in its layers, so those of the lower one are left out, and nothing may be left of an answer. */
    @Test
    void anAnswerOfWhichNothingIsLeftShowsTheHigherPacksLook() {
        String layers = "{\"type\":\"composite\",\"models\":[" + flat("high:base") + "," + NUMBER.formatted(7, flat("high:seven"), flat("high:layer")) + "]}";
        String numbers = "{\"type\":\"range_dispatch\",\"property\":\"custom_model_data\",\"entries\":[{\"threshold\":9,\"model\":" + flat("low:nine") + "}]}";
        String drawn = "{\"type\":\"condition\",\"property\":\"using_item\",\"on_true\":%s,\"on_false\":%s}";
        assertEquals(json(layers), join(layers, drawn.formatted(numbers, flat("low:bow"))), "nothing but numbers");
        String ruby = TEXT.formatted("ruby", flat("low:ruby"), flat("low:bow"));
        for (String low : List.of(drawn.formatted(numbers, ruby), TEXT.formatted("jade", numbers, ruby))) {
            JsonObject merged = join(layers, low);
            assertEquals("low:ruby", look(merged, Map.of("text0", "ruby")), low);
            assertFalse(merged.toString().contains("low:nine") || merged.toString().contains("null"), merged::toString);
            assertEquals(json(layers), below(merged, low.contains("jade") ? Map.of("text0", "jade") : Map.of("using", true)), low);
        }
    }

    /** Minecraft's own shield is one choice with a transformation for all of it, and packs put their shields in there. */
    @Test
    void rulesBelowATransformationAreFound() {
        String shield = "{\"type\":\"condition\",\"property\":\"using_item\",\"on_true\":%s,\"on_false\":%s,\"transformation\":{\"scale\":[1,-1,-1]}}"
                .formatted(TEXT.formatted("round", flat("low:round_up"), flat("low:up")), TEXT.formatted("round", flat("low:round"), flat("low:down")));
        JsonObject merged = join(NUMBER.formatted(7, flat("high:seven"), flat("high:shield")), shield);
        assertEquals("low:round_up", look(merged, Map.of("text0", "round", "using", true)));
        assertEquals("high:shield", look(merged, Map.of("using", true)));
        assertEquals("high:seven", look(merged, Map.of("number0", 7)));
        assertEquals(2, merged.toString().split("\\[1,-1,-1]", -1).length - 1, "only the models of the pack that moves them are moved: " + merged);
    }

    /** Found with real packs. The name counts, although its own pack shows the same model without it. */
    @Test
    void aCustomItemThatLooksLikeThePlainOneOfItsPackKeepsItsLook() {
        String named = "{\"type\":\"select\",\"property\":\"display_context\",\"cases\":[{\"when\":\"gui\",\"model\":"
                + TEXT.formatted("Mace", flat("low:mace"), flat("low:mace")) + "}],\"fallback\":" + flat("low:hand") + "}";
        JsonObject merged = join(TEXT.formatted("Hammer", flat("high:hammer"), flat("high:mace")), named);
        assertEquals("low:mace", look(merged, Map.of("text0", "Mace", "context", "gui")));
        assertEquals("high:mace", look(merged, Map.of("context", "gui")));
    }

    /** Found with packs that draw an outline for every enchantment on top of the item. */
    @Test
    void itemsOfAnotherPackAreFoundBeforeAnItemWithLayers() {
        String layers = "{\"type\":\"composite\",\"models\":[" + flat("high:sword") + ",{\"type\":\"condition\",\"property\":\"has_component\","
                + "\"component\":\"enchantments\",\"on_true\":" + flat("high:outline") + ",\"on_false\":{\"type\":\"empty\"}}]}";
        JsonObject merged = join(layers, NUMBER.formatted(9, flat("low:nine"), flat("low:sword")));
        assertEquals("low:nine", look(merged, Map.of("number0", 9)));
        assertEquals(json(layers), merged.getAsJsonObject("fallback"));
    }

    /** Neither the layers of a composite nor what a transformation moves can take in another pack's items. */
    @Test
    void whatCannotBeCombinedStaysAsTheHigherPriorityPackHasIt() {
        String items = NUMBER.formatted(9, flat("low:nine"), flat("low:plain"));
        String moved = ",\"transformation\":{\"scale\":[2,2,2]}}";
        for (String whole : List.of(
                "{\"type\":\"composite\",\"models\":[" + flat("high:base") + "," + NUMBER.formatted(7, flat("high:seven"), "{\"type\":\"empty\"}") + "]}",
                NUMBER.formatted(7, flat("high:seven").replace("}", moved), flat("high:plain")).replaceFirst("}$", moved))) {
            assertEquals(JsonParser.parseString(whole), join(whole, items));
            assertEquals(JsonParser.parseString(items), join(items, whole));
        }
    }

    @Test
    void everyItemLooksAsInItsOwnPack() {
        for (int seed = 0; seed < 4000; seed++) {
            Random random = new Random(seed);
            List<Pack> packs = List.of(new Pack("high", random), new Pack("middle", random), new Pack("low", random));
            JsonObject joined = packs.get(0).look.deepCopy();
            for (int i = 1; i < packs.size(); i++) joined = ItemLooks.merge(joined, packs.get(i).look.deepCopy());
            JsonObject merged = joined;
            String which = "seed " + seed + ", item ";
            for (Map<String, Object> state : List.<Map<String, Object>>of(Map.of(), Map.of("using", true), Map.of("context", "gui"),
                    Map.of("using", true, "context", "gui"))) {
                List<Map<String, Object>> asked = new ArrayList<>(List.of(state));
                for (Pack pack : packs) for (Map<String, Object> item : pack.items) asked.add(and(item, state));
                for (Map<String, Object> item : asked) {
                    Pack owner = packs.stream().filter(pack -> pack.items.stream().anyMatch(own -> item.entrySet().containsAll(own.entrySet())))
                            .findFirst().orElse(null);
                    String expected = null;
                    if (owner != null) expected = look(owner.look, item);
                    else for (Pack pack : packs) if (expected == null) expected = look(pack.look, state);
                    assertEquals(expected, look(merged, item), () -> which + item + "\n" + packs.get(0).look
                            + "\n" + packs.get(1).look + "\n" + packs.get(2).look + "\n" + merged);
                }
            }
        }
    }

    /** A pack with custom items told apart in one to three ways, in a random order, inside or around states. */
    private static final class Pack {
        final List<Map<String, Object>> items = new ArrayList<>();
        final JsonObject look;

        Pack(String name, Random random) {
            Map<String, List<Object>> values = new LinkedHashMap<>();
            List<String> kinds = new ArrayList<>(List.of("number0", "number1", "text0", "named", "flag", "holds"));
            Collections.shuffle(kinds, random);
            for (String kind : kinds.subList(0, random.nextInt(4))) {
                List<Object> own = new ArrayList<>();
                for (int i = 0; i <= random.nextInt(3); i++) {
                    Object value = switch (kind) {
                        case "text0", "named" -> "text" + random.nextInt(9);
                        case "flag", "holds" -> name;
                        default -> 1 + random.nextInt(12);
                    };
                    if (!own.contains(value)) own.add(value);
                }
                values.put(kind, own);
                for (Object value : own) items.add(Map.of(kind, value));
            }
            boolean plain = random.nextInt(4) > 0;
            look = random.nextInt(3) > 0 ? chain(name, new ArrayList<>(values.entrySet()), plain, random)
                    : state(random, branch -> chain(name + "/" + branch, new ArrayList<>(values.entrySet()), true, random));
        }

        private static JsonObject chain(String name, List<Map.Entry<String, List<Object>>> rules, boolean plain, Random random) {
            if (rules.isEmpty()) return shown(name + "/plain", random);
            Map.Entry<String, List<Object>> rule = rules.remove(0);
            String kind = rule.getKey();
            JsonObject next = !rules.isEmpty() || plain || kind.equals("flag") || kind.equals("holds") ? chain(name, rules, plain, random) : null;
            JsonObject node = new JsonObject();
            if (kind.equals("flag") || kind.equals("holds")) {
                node.addProperty("type", "condition");
                node.addProperty("property", kind.equals("flag") ? "custom_model_data" : "has_component");
                if (kind.equals("flag")) node.addProperty("index", List.of("high", "middle", "low").indexOf(name.split("/")[0]));
                else node.addProperty("component", name.split("/")[0]);
                node.add("on_true", shown(name + "/" + kind, random));
                node.add("on_false", next);
                return node;
            }
            boolean text = kind.equals("text0") || kind.equals("named");
            node.addProperty("type", text ? "select" : "range_dispatch");
            node.addProperty("property", kind.equals("named") ? "component" : "custom_model_data");
            if (kind.equals("named")) node.addProperty("component", "minecraft:custom_name");
            // Two packs can count in other steps.
            int scale = kind.startsWith("number") && random.nextInt(4) == 0 ? 2 : 1;
            if (scale == 2) node.addProperty("scale", 2);
            if (kind.equals("number1")) node.addProperty("index", 1);
            JsonArray answers = new JsonArray();
            List<Object> values = new ArrayList<>(rule.getValue());
            if (!text) values.sort((a, b) -> Integer.compare((Integer) a, (Integer) b));
            // Some packs write the plain look as the entry for number 0.
            if (!text && next != null && random.nextBoolean()) {
                answers.add(answer("threshold", 0, next));
                next = random.nextBoolean() ? null : shown(name + "/unused", random);
            }
            for (Object value : values) answers.add(answer(text ? "when" : "threshold", text ? value : (Integer) value * scale, shown(name + "/" + kind + "=" + value, random)));
            node.add(text ? "cases" : "entries", answers);
            if (next != null) node.add("fallback", next);
            return node;
        }

        private static JsonObject answer(String key, Object value, JsonObject look) {
            JsonObject answer = new JsonObject();
            if (value instanceof Integer number) answer.addProperty(key, number);
            else answer.addProperty(key, (String) value);
            answer.add("model", look);
            return answer;
        }

        private static JsonObject shown(String name, Random random) {
            return random.nextInt(3) == 0 ? state(random, branch -> json(flat(name + "/" + branch))) : json(flat(name));
        }

        private static JsonObject state(Random random, java.util.function.Function<String, JsonObject> look) {
            JsonObject node = new JsonObject();
            if (random.nextBoolean()) {
                node.addProperty("type", "condition");
                node.addProperty("property", "using_item");
                node.add("on_true", look.apply("drawn"));
                node.add("on_false", look.apply("rest"));
            } else {
                node.addProperty("type", "select");
                node.addProperty("property", "display_context");
                JsonArray cases = new JsonArray();
                cases.add(answer("when", "gui", look.apply("gui")));
                node.add("cases", cases);
                node.add("fallback", look.apply("hand"));
            }
            return node;
        }
    }

    /** The part with layers that the client comes to for an item. */
    private static JsonObject below(JsonObject node, Map<String, Object> item) {
        JsonObject[] found = new JsonObject[1];
        JsonObject marked = node.deepCopy();
        mark(marked, found);
        assertEquals("layers", look(marked, item));
        return found[0];
    }

    private static void mark(JsonObject node, JsonObject[] found) {
        if (node.get("type").getAsString().equals("composite")) {
            found[0] = node.deepCopy();
            node.keySet().removeIf(key -> true);
            node.addProperty("type", "model");
            node.addProperty("model", "layers");
            return;
        }
        for (String key : List.of("on_true", "on_false", "fallback", "model")) if (node.get(key) instanceof JsonObject next) mark(next, found);
        for (String key : List.of("cases", "entries")) if (node.has(key)) for (JsonElement answer : node.getAsJsonArray(key)) mark(answer.getAsJsonObject().getAsJsonObject("model"), found);
    }

    /** The model the client shows for an item, or null when the definition has none for it. */
    private static String look(JsonObject node, Map<String, Object> item) {
        if (node == null) return null;
        String property = node.has("property") ? node.get("property").getAsString().replace("minecraft:", "") : "";
        int index = node.has("index") ? node.get("index").getAsInt() : 0;
        switch (node.get("type").getAsString().replace("minecraft:", "")) {
            case "model" -> {
                return node.get("model").getAsString();
            }
            case "condition" -> {
                boolean holds = switch (property) {
                    case "using_item" -> item.containsKey("using");
                    case "has_component" -> node.get("component").getAsString().equals(item.get("holds"));
                    default -> List.of("high", "middle", "low").get(index).equals(item.get("flag"));
                };
                return look(node.getAsJsonObject(holds ? "on_true" : "on_false"), item);
            }
            case "select" -> {
                Object value = property.equals("display_context") ? item.getOrDefault("context", "hand")
                        : item.get(property.equals("component") ? "named" : "text" + index);
                for (JsonElement answer : node.getAsJsonArray("cases"))
                    if (answer.getAsJsonObject().get("when").getAsString().equals(value))
                        return look(answer.getAsJsonObject().getAsJsonObject("model"), item);
                return look(node.getAsJsonObject("fallback"), item);
            }
            case "range_dispatch" -> {
                double value = property.equals("damage") ? (Double) item.getOrDefault("damage", 0D)
                        : (Integer) item.getOrDefault("number" + index, 0) * (node.has("scale") ? node.get("scale").getAsDouble() : 1);
                JsonObject last = node.getAsJsonObject("fallback");
                double before = Double.NEGATIVE_INFINITY;
                for (JsonElement answer : node.getAsJsonArray("entries")) {
                    double threshold = answer.getAsJsonObject().get("threshold").getAsDouble();
                    if (threshold < before) throw new AssertionError("entries out of order: " + node);
                    before = threshold;
                    if (threshold <= value) last = answer.getAsJsonObject().getAsJsonObject("model");
                }
                return look(last, item);
            }
            default -> throw new AssertionError("unexpected " + node);
        }
    }

    private static Map<String, Object> and(Map<String, Object> one, Map<String, Object> other) {
        Map<String, Object> both = new LinkedHashMap<>(one);
        both.putAll(other);
        return both;
    }

    private static JsonObject join(String higher, String lower) {
        return ItemLooks.merge(json(higher), json(lower));
    }

    private static String flat(String model) {
        return FLAT.formatted(model);
    }

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }
}
