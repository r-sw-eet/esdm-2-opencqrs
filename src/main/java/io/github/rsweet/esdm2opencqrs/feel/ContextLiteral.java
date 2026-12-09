package io.github.rsweet.esdm2opencqrs.feel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A FEEL context literal such as <code>{ requestId: id, "move-to-free-plan": null }</code>, cut into the texts of its entries. */
public final class ContextLiteral {

    private ContextLiteral() {}

    /** The entries in the order of the author; a key is a name or a text. */
    public static Map<String, String> entries(String source) {
        return entries(source, true);
    }

    static Map<String, String> entries(String source, boolean quotedKeys) {
        String body = source.trim();
        if (!body.startsWith("{") || !body.endsWith("}") || body.length() < 2) {
            throw new FeelException("not a FEEL context literal: { key: expression, ... }");
        }
        Map<String, String> entries = new LinkedHashMap<>();
        for (String entry : parts(body.substring(1, body.length() - 1), ',', Integer.MAX_VALUE)) {
            if (entry.isBlank()) {
                continue;
            }
            List<String> sides = parts(entry, ':', 2);
            if (sides.size() < 2) {
                throw new FeelException("entry is not \"key: value\": \"" + entry.trim() + "\"");
            }
            String key = sides.getFirst().trim();
            if (quotedKeys && key.matches("\"[^\"]*\"")) {
                key = key.substring(1, key.length() - 1);
            } else if (!key.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new FeelException("\"" + key + "\" is not a key");
            }
            if (entries.putIfAbsent(key, sides.getLast().trim()) != null) {
                throw new FeelException("\"" + key + "\" appears twice");
            }
        }
        return entries;
    }

    /** The entries with their expressions. */
    public static Map<String, FeelNode> expressions(String source) {
        return parsed(entries(source));
    }

    static Map<String, FeelNode> parsed(Map<String, String> entries) {
        Map<String, FeelNode> expressions = new LinkedHashMap<>();
        entries.forEach((key, value) -> expressions.put(key, Feel.parse(value)));
        return expressions;
    }

    // A separator inside of brackets or of a text belongs to the part.
    private static List<String> parts(String body, char separator, int most) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        boolean inText = false;
        int start = 0;
        for (int i = 0; i < body.length() && parts.size() < most - 1; i++) {
            char c = body.charAt(i);
            if (c == '"') {
                inText = !inText;
            } else if (inText) {
                continue;
            } else if ("([{".indexOf(c) >= 0) {
                depth++;
            } else if (")]}".indexOf(c) >= 0) {
                depth--;
            } else if (depth == 0 && c == separator) {
                parts.add(body.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(body.substring(start));
        return parts;
    }
}
