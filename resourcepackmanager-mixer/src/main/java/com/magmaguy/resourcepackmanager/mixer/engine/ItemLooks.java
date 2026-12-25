package com.magmaguy.resourcepackmanager.mixer.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;

/**
 * Joins what two packs say about the look of one item ({@code assets/<namespace>/items/*.json}, Minecraft
 * 1.21.4 and newer), so that the custom items of both keep their models.
 *
 * <p>A pack tells its custom items from the plain one by a number, a text, a flag or a component of the item:
 * its rules. The rules of the higher priority pack are asked first, then those of the lower one, and an item
 * that none of them knows looks as the higher priority pack says.</p>
 *
 * <p>States, such as a drawn bow or the hand that holds the item, belong to a look. They are never taken apart,
 * because one pack's bow at rest and another's drawn bow do not fit together. The same goes for what is not a
 * choice at all, such as {@code composite}: joining the lists in there would stack the layers of both packs.</p>
 */
final class ItemLooks {
    private ItemLooks() {
    }

    /** @return the look to use, made from parts of both arguments. */
    static JsonObject merge(JsonObject higher, JsonObject lower) {
        // Two packs that both add cases for one state, such as their own armor trims.
        if (sameChoice(higher, lower) && !containsRule(higher) && !containsRule(lower)) {
            joinAnswers(higher, lower, false);
            if (plain(higher) == null && plain(lower) != null) higher.add("fallback", plain(lower));
            return higher;
        }
        return join(higher, lower);
    }

    /** Either may be null when a pack leaves this look out. */
    private static JsonObject join(JsonObject higher, JsonObject lower) {
        if (higher == null) return lower;
        if (lower == null) return higher;
        if (isRule(higher) && sameChoice(higher, lower)) {
            JsonObject own = plain(higher), other = plain(lower);
            if (own != null) setPlain(higher, own);
            if (type(higher).equals("condition")) higher.add("on_true", join(model(higher, "on_true"), model(lower, "on_true")));
            else joinAnswers(higher, lower, true);
            JsonObject plain = join(own, other);
            if (plain != null) setPlain(higher, plain);
            passOn(higher);
            return higher;
        }
        if (!hasRules(lower)) {
            fillGaps(higher, lower);
            return higher;
        }
        if (hasRules(higher)) {
            if (!isRule(higher)) {
                replaceBranches(higher, branch -> join(branch, lower.deepCopy()));
                return higher;
            }
            setPlain(higher, join(plain(higher), lower));
            passOn(higher);
            return higher;
        }
        // Rules in a place where those of another pack cannot be asked after them, such as one layer of several.
        if (containsRule(higher)) return higher;
        return before(lower, higher);
    }

    /** Without a look for items that no rule knows, the client draws the purple and black one. */
    private static void fillGaps(JsonObject rules, JsonObject look) {
        if (rules == null || !hasRules(rules)) return;
        if (isRule(rules)) {
            if (plain(rules) == null) setPlain(rules, look);
            else fillGaps(plain(rules), look);
            return;
        }
        for (JsonObject branch : branches(rules)) fillGaps(branch, look);
        if (!type(rules).equals("condition") && !rules.has("fallback")) rules.add("fallback", look);
    }

    /** The numbers or texts that {@code rules} has an answer for somewhere, when asked the {@code question}. */
    private static void collectAnswers(JsonObject rules, JsonObject question, Set<Object> answers) {
        if (!hasRules(rules)) return;
        if (sameChoice(rules, question)) {
            for (JsonElement entry : list(rules, "entries")) if (threshold(entry) > 0) answers.add(threshold(entry));
            Map<String, JsonElement> cases = new LinkedHashMap<>();
            addCases(cases, list(rules, "cases"));
            answers.addAll(cases.keySet());
        }
        for (JsonObject branch : branches(rules)) collectAnswers(branch, question, answers);
    }

    /** An entry counts for every number up to the next one, so it would also catch another pack's items further down. */
    private static void passOn(JsonObject range) {
        if (!type(range).equals("range_dispatch")) return;
        Set<Object> furtherDown = new HashSet<>();
        collectAnswers(model(range, "fallback"), range, furtherDown);
        if (furtherDown.isEmpty()) return;
        TreeSet<Double> numbers = new TreeSet<>();
        for (Object number : furtherDown) numbers.add((Double) number);
        TreeMap<Double, JsonElement> entries = new TreeMap<>();
        for (JsonElement entry : list(range, "entries")) entries.put(threshold(entry), entry);
        for (double own : List.copyOf(entries.keySet())) {
            Double next = entries.higherKey(own), other = numbers.higher(own);
            if (other == null || next != null && other >= next) continue;
            JsonObject entry = new JsonObject();
            entry.addProperty("threshold", other);
            entry.add("model", model(range, "fallback").deepCopy());
            entries.put(other, entry);
        }
        range.add("entries", array(entries.values()));
    }

    /** The rules of {@code rules}, with {@code look} for every item they do not know. */
    private static JsonObject before(JsonObject rules, JsonObject look) {
        if (rules == null || !hasRules(rules)) return look.deepCopy();
        if (isRule(rules)) setPlain(rules, before(plain(rules), look));
        else replaceBranches(rules, branch -> before(branch, look));
        return rules;
    }

    /** Both packs ask the same question, so their answers go into one list. The higher priority one wins a conflict. */
    private static void joinAnswers(JsonObject higher, JsonObject lower, boolean rule) {
        // Answers of a pack in between, which had other questions first.
        Set<Object> furtherDown = new HashSet<>();
        if (rule) collectAnswers(model(higher, "fallback"), higher, furtherDown);
        if (type(higher).equals("range_dispatch")) {
            TreeMap<Double, JsonElement> entries = new TreeMap<>();
            for (JsonElement entry : list(lower, "entries")) entries.put(threshold(entry), entry);
            entries.keySet().removeAll(furtherDown);
            for (JsonElement entry : list(higher, "entries")) entries.put(threshold(entry), entry);
            higher.add("entries", array((rule ? entries.tailMap(0D, false) : entries).values()));
        } else if (type(higher).equals("select")) {
            Map<String, JsonElement> cases = new LinkedHashMap<>();
            addCases(cases, list(lower, "cases"));
            cases.keySet().removeAll(furtherDown);
            addCases(cases, list(higher, "cases"));
            higher.add("cases", array(cases.values()));
        }
    }

    /** What an item without a number, a text or a flag of its own gets from this rule, or null when nothing is said. */
    private static JsonObject plain(JsonObject choice) {
        JsonObject plain = model(choice, type(choice).equals("condition") ? "on_false" : "fallback");
        if (!type(choice).equals("range_dispatch") || !isRule(choice)) return plain;
        // The client takes the last entry that is not above the item's number, and that is 0 without one.
        double highest = Double.NEGATIVE_INFINITY;
        for (JsonElement entry : list(choice, "entries")) {
            if (threshold(entry) > 0 || threshold(entry) < highest) continue;
            highest = threshold(entry);
            plain = model(entry.getAsJsonObject(), "model");
        }
        return plain;
    }

    private static void setPlain(JsonObject rule, JsonObject look) {
        if (type(rule).equals("range_dispatch")) {
            JsonArray numbered = new JsonArray();
            for (JsonElement entry : list(rule, "entries")) if (threshold(entry) > 0) numbered.add(entry);
            rule.add("entries", numbered);
        }
        rule.add(type(rule).equals("condition") ? "on_false" : "fallback", look);
    }

    /** Every look a state can lead to, also the one for a state the pack does not name. */
    private static void replaceBranches(JsonObject state, UnaryOperator<JsonObject> change) {
        if (type(state).equals("condition")) {
            for (String branch : List.of("on_true", "on_false")) state.add(branch, change.apply(model(state, branch)));
            return;
        }
        for (JsonElement choice : list(state, type(state).equals("select") ? "cases" : "entries"))
            choice.getAsJsonObject().add("model", change.apply(model(choice.getAsJsonObject(), "model")));
        state.add("fallback", change.apply(model(state, "fallback")));
    }

    /** Whether rules can be reached by choices alone, so that another look can take the place of the plain one. */
    private static boolean hasRules(JsonObject look) {
        // A transformation applies to everything below it, so it would also move what is put in there.
        if (look == null || !isChoice(look) || look.has("transformation")) return false;
        return isRule(look) || branches(look).stream().anyMatch(ItemLooks::hasRules);
    }

    /** Every look a choice can lead to. One of them is null when the pack leaves it out. */
    private static List<JsonObject> branches(JsonObject choice) {
        if (type(choice).equals("condition")) return Arrays.asList(model(choice, "on_true"), model(choice, "on_false"));
        List<JsonObject> branches = new ArrayList<>();
        for (JsonElement answer : list(choice, type(choice).equals("select") ? "cases" : "entries"))
            branches.add(model(answer.getAsJsonObject(), "model"));
        branches.add(model(choice, "fallback"));
        return branches;
    }

    private static boolean containsRule(JsonElement part) {
        if (part.isJsonArray()) {
            for (JsonElement element : part.getAsJsonArray()) if (containsRule(element)) return true;
        } else if (part.isJsonObject()) {
            if (isRule(part.getAsJsonObject())) return true;
            for (Map.Entry<String, JsonElement> entry : part.getAsJsonObject().entrySet())
                if (containsRule(entry.getValue())) return true;
        }
        return false;
    }

    /** Whether this choice tells one item from another, and not a state of the same item. */
    private static boolean isRule(JsonObject look) {
        if (!isChoice(look)) return false;
        return switch (name(look, "property")) {
            case "custom_model_data" -> true;
            case "damage" -> type(look).equals("range_dispatch");
            case "component" -> !type(look).equals("range_dispatch");
            case "has_component" -> type(look).equals("condition");
            default -> false;
        };
    }

    private static boolean isChoice(JsonObject look) {
        return List.of("range_dispatch", "select", "condition").contains(type(look));
    }

    /** Whether two choices look at the same value of the item, however their packs spell it. */
    private static boolean sameChoice(JsonObject one, JsonObject other) {
        return isChoice(one) && type(one).equals(type(other)) && parameters(one).equals(parameters(other));
    }

    private static JsonObject parameters(JsonObject choice) {
        JsonObject parameters = new JsonObject();
        for (Map.Entry<String, JsonElement> entry : choice.entrySet())
            if (!List.of("type", "entries", "cases", "fallback", "on_true", "on_false").contains(entry.getKey()))
                parameters.add(entry.getKey(), entry.getValue());
        for (String key : List.of("property", "component", "predicate"))
            if (parameters.has(key) && parameters.get(key).isJsonPrimitive()) parameters.addProperty(key, name(parameters, key));
        // The defaults mean the same whether or not a pack writes them out.
        if (new JsonPrimitive(0).equals(parameters.get("index"))) parameters.remove("index");
        if (new JsonPrimitive(1).equals(parameters.get("scale"))) parameters.remove("scale");
        if (new JsonPrimitive(true).equals(parameters.get("normalize"))) parameters.remove("normalize");
        return parameters;
    }

    private static void addCases(Map<String, JsonElement> cases, JsonArray input) {
        for (JsonElement element : input) {
            JsonObject definition = element.getAsJsonObject();
            JsonElement when = definition.get("when");
            if (when == null) continue;
            Iterable<JsonElement> values = when.isJsonArray() ? when.getAsJsonArray() : List.of(when);
            for (JsonElement value : values) {
                JsonObject scalarCase = definition.deepCopy();
                scalarCase.add("when", value);
                cases.put(value.isJsonPrimitive() ? value.getAsString() : value.toString(), scalarCase);
            }
        }
    }

    private static String type(JsonObject look) {
        return name(look, "type");
    }

    private static String name(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString().replace("minecraft:", "") : "";
    }

    private static JsonObject model(JsonObject owner, String key) {
        return owner.has(key) ? owner.getAsJsonObject(key) : null;
    }

    private static JsonArray list(JsonObject owner, String key) {
        return owner.has(key) ? owner.getAsJsonArray(key) : new JsonArray();
    }

    private static double threshold(JsonElement entry) {
        JsonElement threshold = entry.getAsJsonObject().get("threshold");
        return threshold == null ? 0 : threshold.getAsDouble();
    }

    private static JsonArray array(Iterable<JsonElement> elements) {
        JsonArray array = new JsonArray();
        elements.forEach(array::add);
        return array;
    }
}
