package com.magmaguy.resourcepackmanager.mixer.engine;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiFunction;

/**
 * Joins what two packs say about the look of one item ({@code assets/<namespace>/items/*.json}, Minecraft
 * 1.21.4 and newer), so that the custom items of both keep their models.
 *
 * <p>A pack tells its custom items from the plain one by a number, a text, a flag or a component of the item:
 * its rules. The rules of the higher priority pack are asked first, then those of the lower one, and an item
 * that none of them knows looks as the higher priority pack says.</p>
 *
 * <p>States, such as a drawn bow, a worn-out sword or the hand that holds the item, belong to a look. They are
 * never taken apart, because one pack's bow at rest and another's drawn bow do not fit together. The same goes
 * for what is not a choice at all, such as {@code composite}: joining the lists in there would stack the layers
 * of both packs.</p>
 */
final class ItemLooks {
    /**
     * Components that change while an item is used, or that Minecraft's own definitions go by: durability, a
     * compass bound to a lodestone, dyed armor, a loaded crossbow, a filled bundle.
     */
    private static final Set<String> STATES = Set.of("damage", "lodestone_tracker", "dyed_color", "charged_projectiles", "bundle_contents");

    /**
     * How many parts of a definition may be written more than once. Where one pack goes by a state, everything the
     * other goes by is needed in each of its branches. Few files need more than a tenth of this, but three packs
     * for one crossbow became 25 MB without a limit. Everything that is written again counts, see {@link #count}.
     */
    private static final int MOST_COPIES = 100_000;
    private int copies;

    private ItemLooks() {
    }

    /**
     * @return the look to use, made from parts of both arguments, or null when it would become too large and the
     * higher priority pack has to be used alone. The arguments cannot be used any more afterwards.
     */
    static JsonObject merge(JsonObject higher, JsonObject lower) {
        try {
            return new ItemLooks().mergeAll(higher, lower);
        } catch (TooLarge tooLarge) {
            return null;
        }
    }

    private static final class TooLarge extends RuntimeException {
        private TooLarge() {
            super(null, null, false, false);
        }
    }

    private JsonObject copy(JsonObject look) {
        if (look == null) return null;
        count(look);
        return look.deepCopy();
    }

    private void count(JsonElement copied) {
        copies += parts(copied);
        if (copies > MOST_COPIES) throw new TooLarge();
    }

    private static int parts(JsonElement look) {
        int parts = 1;
        if (look.isJsonArray()) for (JsonElement part : look.getAsJsonArray()) parts += parts(part);
        else if (look.isJsonObject()) for (Map.Entry<String, JsonElement> part : look.getAsJsonObject().entrySet()) parts += parts(part.getValue());
        return parts;
    }

    private JsonObject mergeAll(JsonObject higher, JsonObject lower) {
        higher = tidy(higher);
        lower = tidy(lower);
        // Two packs that both add their own armor trims to the ones of the game.
        if (sameChoice(higher, lower) && name(higher, "property").equals("trim_material")
                && !containsRule(higher) && !containsRule(lower)) {
            joinAnswers(higher, lower, false);
            if (plain(higher) == null && plain(lower) != null) higher.add("fallback", plain(lower));
            return higher;
        }
        return join(higher, lower);
    }

    /**
     * Brings a definition into the form the rest works with, which looks the same. Numbers are written without a
     * scale, so that two packs with different ones can be compared. A transformation of a choice moves to its
     * answers: Minecraft's own shield and trident have one at the top, and packs put their rules below it. Choices
     * without an answer, which make the client refuse the whole file, are left out.
     */
    private JsonObject tidy(JsonObject look) {
        if (look == null || !isChoice(look)) return look;
        if (look.has("transformation") && containsRule(look) && branches(look).stream().noneMatch(branch -> branch != null
                && (branch.has("transformation") || type(branch).equals("bundle/selected_item")))) {
            JsonElement transformation = look.remove("transformation");
            for (JsonObject branch : branches(look)) {
                if (branch == null) continue;
                count(transformation);
                branch.add("transformation", transformation.deepCopy());
            }
        }
        String answers = answerList(look);
        if (answers != null && list(look, answers).isEmpty() && look.has("fallback") && !look.has("transformation"))
            return tidy(model(look, "fallback"));
        if (type(look).equals("range_dispatch") && name(look, "property").equals("custom_model_data") && look.has("scale")
                && look.get("scale").getAsDouble() > 0) {
            double scale = look.remove("scale").getAsDouble();
            if (scale != 1) for (JsonElement entry : list(look, "entries"))
                entry.getAsJsonObject().addProperty("threshold", threshold(entry) / scale);
        }
        changeBranches(look, (branch, known) -> tidy(branch));
        return look;
    }

    /** Either may be null when a pack leaves this look out. */
    private JsonObject join(JsonObject higher, JsonObject lower) {
        if (higher == null) return lower;
        if (lower == null) return higher;
        if (isRule(higher) && type(higher).equals("condition")) {
            JsonObject condition = higher;
            boolean gate = isGate(higher);
            changeBranches(higher, (branch, known) -> gate || known.values().contains("false")
                    ? join(branch, given(copy(lower), condition, known)) : branch);
            return higher;
        }
        // The answers of both go into one list, unless a pack in between has other rules, which come before the lower one's.
        if (isRule(higher) && sameChoice(higher, lower)
                && (!hasRules(plain(higher)) && isComparable(higher) && isComparable(lower) || takesTurns(higher, lower))) {
            JsonObject own = plain(higher), other = plain(lower);
            if (own != null) setPlain(higher, own);
            joinAnswers(higher, lower, true);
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
                JsonObject state = higher;
                changeBranches(higher, (branch, known) -> join(branch, given(copy(lower), state, known)));
                return simplest(higher);
            }
            setPlain(higher, join(plain(higher), type(higher).equals("select")
                    ? given(lower, higher, new Known(named(higher), false, null)) : lower));
            passOn(higher);
            return higher;
        }
        // Rules in a place where those of another pack cannot be asked after them, such as one layer of several.
        // What the lower pack goes by is asked first then, as long as the higher one does not go by the same.
        Set<String> kinds = new HashSet<>();
        collectKinds(higher, kinds);
        JsonObject others = without(lower, kinds);
        if (!hasRules(others)) return higher;
        Set<String> left = new HashSet<>();
        collectKinds(others, left);
        return Collections.disjoint(left, kinds) ? before(others, higher) : higher;
    }

    /** Without a look for items that no rule knows, the client draws the purple and black one. */
    private void fillGaps(JsonObject rules, JsonObject look) {
        if (rules == null || !hasRules(rules)) return;
        if (isRule(rules) && !isGate(rules)) {
            if (plain(rules) == null) setPlain(rules, copy(look));
            else fillGaps(plain(rules), look);
            return;
        }
        for (JsonObject branch : branches(rules)) fillGaps(branch, look);
        if (!type(rules).equals("condition") && !rules.has("fallback")) rules.add("fallback", copy(look));
    }

    /** The numbers that {@code rules} has an answer for somewhere, when asked the question of {@code range}. */
    private static void collectNumbers(JsonObject rules, JsonObject range, TreeSet<Double> numbers) {
        if (!hasRules(rules)) return;
        if (sameChoice(rules, range))
            for (JsonElement entry : list(rules, "entries")) if (threshold(entry) > 0) numbers.add(threshold(entry));
        for (JsonObject branch : branches(rules)) collectNumbers(branch, range, numbers);
    }

    /** Whether the numbers of two packs are so mixed that {@link #passOn} would write everything many times. */
    private static boolean takesTurns(JsonObject higher, JsonObject lower) {
        TreeSet<Double> own = steps(higher), all = new TreeSet<>(own);
        all.addAll(steps(lower));
        int turns = 0;
        boolean before = false;
        for (double number : all) {
            if (own.contains(number) != before) turns++;
            before = own.contains(number);
        }
        return turns > 8;
    }

    /** An entry counts for every number up to the next one, so it would also catch another pack's items further down. */
    private void passOn(JsonObject range) {
        if (!type(range).equals("range_dispatch")) return;
        TreeSet<Double> numbers = new TreeSet<>();
        collectNumbers(model(range, "fallback"), range, numbers);
        if (numbers.isEmpty()) return;
        TreeMap<Double, JsonElement> entries = new TreeMap<>();
        for (JsonElement entry : list(range, "entries")) entries.put(threshold(entry), entry);
        for (double own : List.copyOf(entries.keySet())) {
            Double next = entries.higherKey(own), other = numbers.higher(own);
            if (other == null || next != null && other >= next) continue;
            JsonObject entry = new JsonObject();
            entry.addProperty("threshold", other);
            entry.add("model", copy(model(range, "fallback")));
            entries.put(other, entry);
        }
        range.add("entries", array(entries.values()));
    }

    /** The rules of {@code rules}, with {@code look} for every item they do not know. */
    private JsonObject before(JsonObject rules, JsonObject look) {
        if (rules == null || !hasRules(rules)) return copy(look);
        if (isRule(rules) && !isGate(rules)) {
            setPlain(rules, before(plain(rules), look));
            // An answer of which nothing was left by "without".
            changeBranches(rules, (branch, known) -> branch == null ? copy(look) : branch);
            return rules;
        }
        changeBranches(rules, (branch, known) -> before(branch, given(copy(look), rules, known)));
        return simplest(rules);
    }

    /** Both packs ask the same question, so their answers go into one list. The higher priority one wins a conflict. */
    private void joinAnswers(JsonObject higher, JsonObject lower, boolean rule) {
        if (type(higher).equals("range_dispatch")) {
            // Numbers of a pack in between, which had other questions first.
            TreeSet<Double> furtherDown = new TreeSet<>();
            if (rule) collectNumbers(model(higher, "fallback"), higher, furtherDown);
            TreeMap<Double, JsonElement> entries = new TreeMap<>();
            for (JsonElement entry : list(lower, "entries")) entries.put(threshold(entry), entry);
            entries.keySet().removeAll(furtherDown);
            for (JsonElement entry : list(higher, "entries")) entries.put(threshold(entry), entry);
            higher.add("entries", array((rule ? entries.tailMap(0D, false) : entries).values()));
        } else if (type(higher).equals("select")) {
            Map<String, JsonElement> cases = new LinkedHashMap<>();
            addCases(cases, lower);
            addCases(cases, higher);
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

    /**
     * What is known about the answer inside one branch of a choice: it is one of these values or none of them, or a
     * number from the first of the range up to the second. A condition has the values "true" and "false".
     */
    private record Known(Set<String> values, boolean oneOfThem, double[] range) {
        /** Whether the answer can still be one of {@code other}. */
        private boolean allows(Set<String> other) {
            return oneOfThem ? other.stream().anyMatch(values::contains) : !values.containsAll(other);
        }

        private boolean allows(double from, double to) {
            return from < range[1] && to > range[0];
        }
    }

    /** Changes every look a choice can lead to, also the one for a state the pack does not name. */
    private static void changeBranches(JsonObject choice, BiFunction<JsonObject, Known, JsonObject> change) {
        if (type(choice).equals("condition")) {
            for (String branch : List.of("on_true", "on_false"))
                put(choice, branch, change.apply(model(choice, branch), new Known(Set.of(branch.substring(3)), true, null)));
            return;
        }
        boolean numbers = type(choice).equals("range_dispatch");
        TreeSet<Double> steps = steps(choice);
        for (JsonElement answer : list(choice, answerList(choice)))
            put(answer.getAsJsonObject(), "model", change.apply(model(answer.getAsJsonObject(), "model"), numbers
                    ? new Known(null, false, reach(steps, threshold(answer))) : new Known(values(choice, answer), true, null)));
        put(choice, "fallback", change.apply(model(choice, "fallback"), numbers
                ? new Known(null, false, new double[]{Double.NEGATIVE_INFINITY, steps.isEmpty() ? Double.POSITIVE_INFINITY : steps.first()})
                : new Known(named(choice), false, null)));
    }

    /** A look that is null is left out. */
    private static void put(JsonObject owner, String key, JsonObject look) {
        if (look == null) owner.remove(key);
        else owner.add(key, look);
    }

    private static Set<String> named(JsonObject select) {
        Set<String> named = new HashSet<>();
        for (JsonElement answer : list(select, "cases")) named.addAll(values(select, answer));
        return named;
    }

    private static TreeSet<Double> steps(JsonObject range) {
        TreeSet<Double> steps = new TreeSet<>();
        for (JsonElement entry : list(range, "entries")) steps.add(threshold(entry));
        return steps;
    }

    private static double[] reach(TreeSet<Double> steps, double step) {
        Double next = steps.higher(step);
        return new double[]{step, next == null ? Double.POSITIVE_INFINITY : next};
    }

    /**
     * The part of {@code look} that can still be seen where the answer to {@code choice} is known. Two packs often
     * go by the same states, and without this every branch of one would hold all branches of the other.
     */
    private static JsonObject given(JsonObject look, JsonObject choice, Known known) {
        if (look == null || !isChoice(look) || look.has("transformation")) return look;
        if (sameChoice(look, choice)) {
            List<JsonObject> possible = new ArrayList<>();
            if (type(look).equals("condition")) {
                possible.add(model(look, "on_" + known.values().iterator().next()));
            } else {
                boolean numbers = type(look).equals("range_dispatch");
                TreeSet<Double> steps = steps(look);
                JsonArray left = new JsonArray();
                for (JsonElement answer : list(look, answerList(look))) {
                    double[] reach = numbers ? reach(steps, threshold(answer)) : null;
                    if (numbers ? known.allows(reach[0], reach[1]) : known.allows(values(look, answer))) left.add(answer);
                }
                for (JsonElement answer : left) possible.add(model(answer.getAsJsonObject(), "model"));
                if (numbers ? known.allows(Double.NEGATIVE_INFINITY, steps.isEmpty() ? Double.POSITIVE_INFINITY : steps.first())
                        : !known.oneOfThem() || !named(look).containsAll(known.values())) possible.add(model(look, "fallback"));
                if (!left.isEmpty()) look.add(answerList(look), left);
            }
            JsonObject first = possible.isEmpty() ? null : possible.get(0);
            // A rule stays also when all its answers look the same: the plain look may still come from another pack.
            if (first != null && (possible.size() == 1 || !isRule(look) && possible.stream().allMatch(first::equals)))
                return given(first, choice, known);
        }
        JsonObject asked = isGate(look) ? model(look, "on_true").deepCopy() : null;
        changeBranches(look, (branch, own) -> given(branch, choice, known));
        // Every answer it leads to is taken. The question alone would look like an answer of its own then.
        if (asked != null && !isGate(look)) {
            if (model(look, "on_true").equals(model(look, "on_false"))) return model(look, "on_false");
            look.add("on_true", asked);
        }
        return look;
    }

    /** A state that makes no difference any more is left out. */
    private static JsonObject simplest(JsonObject state) {
        List<JsonObject> branches = branches(state);
        JsonObject first = branches.get(0);
        return first != null && !state.has("transformation") && branches.stream().allMatch(first::equals) ? first : state;
    }

    /** {@code look} without the choices that go by one of {@code kinds}: their items get the plain look. */
    private static JsonObject without(JsonObject look, Set<String> kinds) {
        if (look == null || !hasRules(look)) return look;
        if (isRule(look) && kinds.contains(kind(look))) return without(plain(look), kinds);
        boolean gate = isGate(look);
        changeBranches(look, (branch, known) -> without(branch, kinds));
        return gate && !isGate(look) ? plain(look) : look;
    }

    private static void collectKinds(JsonElement part, Set<String> kinds) {
        if (part.isJsonArray()) {
            for (JsonElement element : part.getAsJsonArray()) collectKinds(element, kinds);
        } else if (part.isJsonObject()) {
            if (isRule(part.getAsJsonObject())) kinds.add(kind(part.getAsJsonObject()));
            for (Map.Entry<String, JsonElement> entry : part.getAsJsonObject().entrySet()) collectKinds(entry.getValue(), kinds);
        }
    }

    /** Whether rules can be reached by choices alone, so that another look can take the place of the plain one. */
    private static boolean hasRules(JsonObject look) {
        // A transformation applies to everything below it, so it would also move what is put in there.
        if (look == null || !isChoice(look) || look.has("transformation")) return false;
        return isRule(look) || branches(look).stream().anyMatch(ItemLooks::hasRules);
    }

    /** Every look a choice can lead to. One of them is null when the pack leaves it out. */
    private static List<JsonObject> branches(JsonObject choice) {
        List<JsonObject> branches = new ArrayList<>();
        if (type(choice).equals("condition")) {
            branches.add(model(choice, "on_true"));
            branches.add(model(choice, "on_false"));
            return branches;
        }
        for (JsonElement answer : list(choice, answerList(choice))) branches.add(model(answer.getAsJsonObject(), "model"));
        branches.add(model(choice, "fallback"));
        return branches;
    }

    private static boolean containsRule(JsonElement part) {
        Set<String> kinds = new HashSet<>();
        collectKinds(part, kinds);
        return !kinds.isEmpty();
    }

    /** Whether this choice tells one item from another, and not a state of the same item. */
    private static boolean isRule(JsonObject look) {
        if (!isChoice(look)) return false;
        return switch (name(look, "property")) {
            case "custom_model_data" -> true;
            case "component", "has_component" -> !STATES.contains(name(look, "component")) && !STATES.contains(name(look, "predicate"));
            default -> false;
        };
    }

    /** "Does it have a name?" is often asked only to go on to which one, and then a yes is no answer yet. */
    private static boolean isGate(JsonObject rule) {
        return type(rule).equals("condition") && name(rule, "property").equals("has_component") && hasRules(model(rule, "on_true"));
    }

    /** What a rule goes by, whatever answer it waits for: "enchantments", or a number. */
    private static String kind(JsonObject rule) {
        String component = name(rule, "component") + name(rule, "predicate");
        return component.isEmpty() ? type(rule) + " " + name(rule, "property") : component;
    }

    private static boolean isChoice(JsonObject look) {
        return List.of("range_dispatch", "select", "condition").contains(type(look));
    }

    private static String answerList(JsonObject choice) {
        return switch (type(choice)) {
            case "select" -> "cases";
            case "range_dispatch" -> "entries";
            default -> null;
        };
    }

    /** Whether two choices look at the same value of the item, however their packs spell it. */
    private static boolean sameChoice(JsonObject one, JsonObject other) {
        return isChoice(one) && type(one).equals(type(other)) && parameters(one).equals(parameters(other));
    }

    private static JsonObject parameters(JsonObject choice) {
        JsonObject parameters = new JsonObject();
        for (Map.Entry<String, JsonElement> entry : choice.entrySet())
            if (!List.of("type", "entries", "cases", "fallback", "on_true", "on_false").contains(entry.getKey())
                    // Some packs leave fields in there that the client does not read.
                    && (!isRule(choice) || List.of("property", "index", "component", "predicate", "value", "ignore_default",
                    "transformation").contains(entry.getKey())))
                parameters.add(entry.getKey(), entry.getValue());
        for (String key : List.of("property", "component", "predicate"))
            if (parameters.has(key) && parameters.get(key).isJsonPrimitive()) parameters.addProperty(key, name(parameters, key));
        // The defaults mean the same whether or not a pack writes them out.
        if (new JsonPrimitive(0).equals(parameters.get("index"))) parameters.remove("index");
        if (new JsonPrimitive(1).equals(parameters.get("scale"))) parameters.remove("scale");
        for (Map.Entry<String, Boolean> usual : Map.of("normalize", true, "ignore_default", false).entrySet())
            if (new JsonPrimitive(usual.getValue()).equals(parameters.get(usual.getKey()))) parameters.remove(usual.getKey());
        return parameters;
    }

    private void addCases(Map<String, JsonElement> cases, JsonObject select) {
        for (JsonElement element : list(select, "cases")) {
            JsonObject definition = element.getAsJsonObject();
            Iterable<JsonElement> values = when(definition);
            JsonObject scalarCase = null;
            for (JsonElement value : values) {
                scalarCase = scalarCase == null ? definition : copy(scalarCase);
                scalarCase.add("when", value);
                cases.put(spelled(value, hasIds(select)), scalarCase);
            }
        }
    }

    /** The values of one case, or none for a number. */
    private static Set<String> values(JsonObject choice, JsonElement answer) {
        Set<String> values = new HashSet<>();
        for (JsonElement value : when(answer.getAsJsonObject())) values.add(spelled(value, hasIds(choice)));
        return values;
    }

    /** Whether "quartz" and "minecraft:quartz" are the same answer, and not two texts that somebody chose. */
    private static boolean hasIds(JsonObject select) {
        return !name(select, "property").equals("custom_model_data")
                && !List.of("custom_name", "item_name", "lore", "custom_data").contains(name(select, "component"));
    }

    /**
     * Whether two spellings of one value can be told. A potion is "luck" for one pack and {"potion":"luck"} for
     * another, and other components have more such forms. Those stay in two choices, one after the other.
     */
    private static boolean isComparable(JsonObject choice) {
        for (JsonElement answer : list(choice, "cases"))
            for (JsonElement value : when(answer.getAsJsonObject()))
                if (!value.isJsonPrimitive() && !(value instanceof JsonObject text && text.size() == 1 && text.has("text"))) return false;
        return true;
    }

    /** One spelling for each value. The client refuses a whole file that names the same value twice. */
    private static String spelled(JsonElement value, boolean ids) {
        if (value.isJsonPrimitive()) {
            String text = value.getAsString();
            return ids && text.startsWith("minecraft:") ? text.substring("minecraft:".length()) : text;
        }
        if (value.isJsonArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonElement part : value.getAsJsonArray()) parts.add(spelled(part, ids));
            return parts.toString();
        }
        if (!value.isJsonObject()) return "";
        JsonObject object = value.getAsJsonObject();
        if (object.size() == 1 && object.has("text")) return spelled(object.get("text"), ids);
        Map<String, String> parts = new TreeMap<>();
        for (Map.Entry<String, JsonElement> part : object.entrySet())
            parts.put(ids && part.getKey().startsWith("minecraft:") ? part.getKey().substring("minecraft:".length()) : part.getKey(),
                    spelled(part.getValue(), ids));
        return parts.toString();
    }

    private static Iterable<JsonElement> when(JsonObject answer) {
        JsonElement when = answer.get("when");
        return when == null ? List.of() : when.isJsonArray() ? when.getAsJsonArray() : List.of(when);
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
