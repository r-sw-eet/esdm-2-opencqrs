package io.github.rsweet.esdm2opencqrs.feel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A FEEL context literal whose values may be contexts again, with name or string keys:
 * {@code { set: { outcome: "expired" }, emit: { "move-to-free-plan": { id: state.id } } }}
 * (proposal 0006 section 1). A value is a {@link FeelNode} or a nested {@code Map}.
 */
public final class ContextLiteral {

    private ContextLiteral() {}

    public static Map<String, Object> parse(String source) {
        String body = source.trim();
        if (!body.startsWith("{") || !body.endsWith("}")) {
            throw new FeelException("Expected a FEEL context literal: { key: expression, ... }");
        }
        Map<String, Object> entries = new LinkedHashMap<>();
        for (String entry : split(body.substring(1, body.length() - 1))) {
            if (entry.isBlank()) {
                continue;
            }
            int colon = colonAt(entry);
            if (colon < 0) {
                throw new FeelException("Context entry is not \"key: value\": \"" + entry.trim() + "\"");
            }
            String key = key(entry.substring(0, colon).trim());
            if (entries.containsKey(key)) {
                throw new FeelException("Context assigns \"" + key + "\" twice");
            }
            String value = entry.substring(colon + 1).trim();
            entries.put(key, value.startsWith("{") ? parse(value) : Feel.parse(value));
        }
        return entries;
    }

    private static String key(String raw) {
        if (raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
            return raw.substring(1, raw.length() - 1);
        }
        if (!raw.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new FeelException("Context key is neither a name nor a string: \"" + raw + "\"");
        }
        return raw;
    }

    private static List<String> split(String body) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        boolean inString = false;
        int start = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '"') {
                inString = !inString;
            } else if (!inString && (c == '(' || c == '[' || c == '{')) {
                depth++;
            } else if (!inString && (c == ')' || c == ']' || c == '}')) {
                depth--;
            } else if (!inString && depth == 0 && c == ',') {
                parts.add(body.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(body.substring(start));
        return parts;
    }

    private static int colonAt(String entry) {
        int depth = 0;
        boolean inString = false;
        for (int i = 0; i < entry.length(); i++) {
            char c = entry.charAt(i);
            if (c == '"') {
                inString = !inString;
            } else if (!inString && (c == '(' || c == '[' || c == '{')) {
                depth++;
            } else if (!inString && (c == ')' || c == ']' || c == '}')) {
                depth--;
            } else if (!inString && depth == 0 && c == ':') {
                return i;
            }
        }
        return -1;
    }
}
