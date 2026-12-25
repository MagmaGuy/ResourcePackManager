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

    /** Neither the layers of a composite nor what a transformation moves can take in another pack's items. */
    @Test
    void whatCannotBeCombinedStaysAsTheHigherPriorityPackHasIt() {
        String items = NUMBER.formatted(9, flat("low:nine"), flat("low:plain"));
        for (String whole : List.of(
                "{\"type\":\"composite\",\"models\":[" + flat("high:base") + "," + NUMBER.formatted(7, flat("high:seven"), "{\"type\":\"empty\"}") + "]}",
                NUMBER.formatted(7, flat("high:seven"), flat("high:plain")).replaceFirst("}$", ",\"transformation\":{\"scale\":[2,2,2]}}"))) {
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
            List<String> kinds = new ArrayList<>(List.of("number0", "number1", "text0", "damage", "flag", "holds"));
            Collections.shuffle(kinds, random);
            for (String kind : kinds.subList(0, random.nextInt(4))) {
                List<Object> own = new ArrayList<>();
                for (int i = 0; i <= random.nextInt(3); i++) {
                    Object value = switch (kind) {
                        case "text0" -> "text" + random.nextInt(9);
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
            boolean text = kind.equals("text0");
            node.addProperty("type", text ? "select" : "range_dispatch");
            node.addProperty("property", kind.equals("damage") ? "damage" : "custom_model_data");
            if (kind.equals("damage")) node.addProperty("normalize", false);
            if (kind.equals("number1")) node.addProperty("index", 1);
            JsonArray answers = new JsonArray();
            List<Object> values = new ArrayList<>(rule.getValue());
            if (!text) values.sort((a, b) -> Integer.compare((Integer) a, (Integer) b));
            // Some packs write the plain look as the entry for number 0.
            if (!text && next != null && random.nextBoolean()) {
                answers.add(answer("threshold", 0, next));
                next = random.nextBoolean() ? null : shown(name + "/unused", random);
            }
            for (Object value : values) answers.add(answer(text ? "when" : "threshold", value, shown(name + "/" + kind + "=" + value, random)));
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
                Object value = property.equals("display_context") ? item.getOrDefault("context", "hand") : item.get("text" + index);
                for (JsonElement answer : node.getAsJsonArray("cases"))
                    if (answer.getAsJsonObject().get("when").getAsString().equals(value))
                        return look(answer.getAsJsonObject().getAsJsonObject("model"), item);
                return look(node.getAsJsonObject("fallback"), item);
            }
            case "range_dispatch" -> {
                int value = (Integer) item.getOrDefault(property.equals("damage") ? "damage" : "number" + index, 0);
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
