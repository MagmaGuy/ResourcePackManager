package com.magmaguy.resourcepackmanager.mixer.engine.internal;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/**
 * How deep the lists and objects of a JSON file go into each other. Newer clients refuse a file above the limit,
 * and whatever walks through a much deeper one runs out of stack, which would end the merge of all packs.
 */
public final class JsonDepth {
    /** The same as in the JSON library of the client. */
    public static final int LIMIT = 255;

    private int depth;
    private int deepest;
    private boolean inText;
    private boolean escaped;

    /** Whether a pack file with this name is JSON. */
    public static boolean applies(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".json") || lower.endsWith(".mcmeta");
    }

    /** Takes the next bytes of a file. */
    public void read(byte[] bytes, int length) {
        for (int i = 0; i < length; i++) {
            byte next = bytes[i];
            if (inText) {
                if (escaped) escaped = false;
                else if (next == '\\') escaped = true;
                else if (next == '"') inText = false;
            } else if (next == '"') {
                inText = true;
            } else if (next == '{' || next == '[') {
                deepest = Math.max(deepest, ++depth);
            } else if (next == '}' || next == ']') {
                depth--;
            }
        }
    }

    public boolean isTooDeep() {
        return deepest > LIMIT;
    }

    /** Goes through one level after the other, so that it does not run out of stack itself. */
    public static boolean isTooDeep(JsonElement root) {
        List<JsonElement> level = root == null ? List.of() : List.of(root);
        for (int depth = 0; !level.isEmpty(); depth++) {
            if (depth >= LIMIT) return true;
            List<JsonElement> next = new ArrayList<>();
            for (JsonElement element : level) {
                if (element.isJsonArray()) element.getAsJsonArray().forEach(next::add);
                else if (element instanceof JsonObject object) object.entrySet().forEach(entry -> next.add(entry.getValue()));
            }
            next.removeIf(element -> !element.isJsonArray() && !element.isJsonObject());
            level = next;
        }
        return false;
    }
}
