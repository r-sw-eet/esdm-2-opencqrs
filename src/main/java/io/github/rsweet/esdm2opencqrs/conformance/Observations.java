package io.github.rsweet.esdm2opencqrs.conformance;

import io.github.rsweet.esdm2opencqrs.model.Raw;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The C4 normalization and comparison rules (conformance README steps 6 and 7). Golden files are
 * byte-comparisons after normalization, so every rule here has to match the other runners exactly.
 */
public final class Observations {

    private Observations() {}

    /** Replaces every captured value with its {@code «NAME»} placeholder, wherever it appears as a string. */
    public static Object mask(Object value, Map<String, String> captures) {
        return switch (value) {
            case String string -> {
                for (Map.Entry<String, String> capture : captures.entrySet()) {
                    if (string.equals(capture.getValue())) {
                        yield "«" + capture.getKey() + "»";
                    }
                }
                yield string;
            }
            case Map<?, ?> map -> {
                Map<String, Object> out = new LinkedHashMap<>();
                map.forEach((key, entry) -> out.put(String.valueOf(key), mask(entry, captures)));
                yield out;
            }
            case List<?> list -> list.stream().map(item -> mask(item, captures)).toList();
            case null, default -> value;
        };
    }

    /** snake_case object keys to camelCase ({@code _x} to {@code X}); keys without underscores are untouched. */
    public static Object camelizeKeys(Object value) {
        return switch (value) {
            case Map<?, ?> map -> {
                Map<String, Object> out = new LinkedHashMap<>();
                map.forEach((key, entry) -> out.put(camelize(String.valueOf(key)), camelizeKeys(entry)));
                yield out;
            }
            case List<?> list -> list.stream().map(Observations::camelizeKeys).toList();
            case null, default -> value;
        };
    }

    static String camelize(String key) {
        if (key.indexOf('_') < 0) {
            return key;
        }
        StringBuilder out = new StringBuilder();
        boolean upper = false;
        for (char c : key.toCharArray()) {
            if (c == '_') {
                upper = true;
            } else {
                out.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return out.toString();
    }

    /** List bodies are order-insensitive; they sort by their canonical JSON. */
    public static Object sortIfList(Object value) {
        if (value instanceof List<?> list) {
            List<Object> sorted = new ArrayList<>(list);
            sorted.sort(Comparator.comparing(Observations::canonical));
            return sorted;
        }
        return value;
    }

    /**
     * A query answer {@code { items, total }} (proposal 0008): {@code items} compare as a set unless
     * the query declares {@code sort}, where the order is the answer.
     */
    @SuppressWarnings("unchecked")
    public static Object sortItems(Object value, boolean asSet) {
        if (asSet && value instanceof Map<?, ?> map && map.get("items") instanceof List<?> && !map.containsKey("hits")) {
            Map<String, Object> out = new java.util.LinkedHashMap<>((Map<String, Object>) map);
            out.put("items", sortIfList(map.get("items")));
            return out;
        }
        return value;
    }

    /** Canonical JSON: keys sorted lexicographically, no whitespace. */
    public static String canonical(Object value) {
        StringBuilder out = new StringBuilder();
        writeCanonical(value, out);
        return out.toString();
    }

    private static void writeCanonical(Object value, StringBuilder out) {
        switch (value) {
            case null -> out.append("null");
            case Map<?, ?> map -> {
                Map<String, Object> sorted = new TreeMap<>();
                map.forEach((key, entry) -> sorted.put(String.valueOf(key), entry));
                out.append('{');
                boolean first = true;
                for (Map.Entry<String, Object> entry : sorted.entrySet()) {
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    out.append(quote(entry.getKey())).append(':');
                    writeCanonical(entry.getValue(), out);
                }
                out.append('}');
            }
            case List<?> list -> {
                out.append('[');
                for (int i = 0; i < list.size(); i++) {
                    if (i > 0) {
                        out.append(',');
                    }
                    writeCanonical(list.get(i), out);
                }
                out.append(']');
            }
            case String string -> out.append(quote(string));
            case Boolean bool -> out.append(bool);
            case Double number when number == Math.rint(number) && Math.abs(number) < 1e15 -> out.append(number.longValue());
            case Number number -> out.append(number);
            default -> out.append(quote(String.valueOf(value)));
        }
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c);
            }
        }
        return out.append('"').toString();
    }

    /**
     * The {@code events} checkpoint row shape. The store event id and timestamp are dropped (they
     * are per-stack), window order (newest first) is preserved.
     */
    public static List<Object> normalizeEventRows(Object body, Map<String, String> captures) {
        if (!(body instanceof List<?> rows)) {
            return List.of();
        }
        List<Object> out = new ArrayList<>();
        for (Object raw : rows) {
            if (!(raw instanceof Map<?, ?> map)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            map.forEach((key, value) -> row.put(String.valueOf(key), value));

            Map<String, Object> normalized = new LinkedHashMap<>();
            normalized.put("aggregate", String.valueOf(row.get("aggregate")).toLowerCase());
            normalized.put("aggregateId", mask(row.get("aggregate_id"), captures));
            normalized.put("event", eventLabel(String.valueOf(row.get("event"))));
            normalized.put("playhead", row.get("playhead"));
            normalized.put("payload", camelizeKeys(mask(row.get("payload"), captures)));
            out.add(normalized);
        }
        return out;
    }

    /** The stack's event identifier reduced to its last dot-segment, underscores to dashes, lowercased. */
    static String eventLabel(String type) {
        String last = type.substring(type.lastIndexOf('.') + 1);
        return last.replace('_', '-').toLowerCase();
    }

    /** The normalized body of an answer; the rows of a query with an order of its own keep it. */
    public static Object normalize(String endpoint, boolean sorted, Object body, Map<String, String> captures) {
        return "GET _dev/events".equals(endpoint)
                ? normalizeEventRows(body, captures)
                : sortItems(sortIfList(camelizeKeys(mask(body, captures))), !sorted);
    }

    /** Keeps what a step captures from its answer. */
    public static void capture(Map<String, Object> step, Object answer, Map<String, String> captures) {
        String name = Raw.string(step.get("capture"), "");
        if (step.containsKey("post")) {
            // A step without `capture` still mints an id of its own, which is masked under the name of the step.
            if (answer instanceof Map<?, ?> map && map.get("id") instanceof String id) {
                if (step.containsKey("capture")) {
                    captures.put(name, id);
                } else if (!captures.containsValue(id)) {
                    captures.put(Raw.string(step.get("name"), ""), id);
                }
            }
            return;
        }
        if (step.containsKey("capture") && rows(answer) instanceof List<?> rows) {
            String field = Raw.string(step.get("capture_field"), "id");
            rows.stream().sorted(Comparator.comparing(Observations::canonical)).map(row -> Raw.record(row).get(field))
                    .filter(value -> value instanceof String && !captures.containsValue(value))
                    .findFirst().ifPresent(value -> captures.put(name, (String) value));
        }
    }

    /** The rows of a list answer: a bare array, or the {@code items} of the 0008 envelope. */
    static Object rows(Object answer) {
        return answer instanceof Map<?, ?> envelope && envelope.get("items") instanceof List<?> items ? items : answer;
    }

    /** Whether a polled answer has its {@code min_rows}, and one row with every value of {@code row_has}. */
    static boolean hasRows(Map<String, Object> step, Object answer) {
        List<?> rows = rows(answer) instanceof List<?> list ? list : List.of();
        Map<String, Object> wanted = Raw.record(step.get("row_has"));
        return rows.size() >= Long.parseLong(Raw.string(step.get("min_rows"), "1"))
                && (wanted.isEmpty() || rows.stream().map(Raw::record).anyMatch(row -> wanted.entrySet().stream()
                        .allMatch(value -> canonical(row.get(value.getKey())).equals(canonical(value.getValue())))));
    }

    /** The leaves of a body as JSON text under their paths; an empty list or object is a leaf. */
    static Map<String, String> flatten(String prefix, Object value) {
        Map<String, String> out = new LinkedHashMap<>();
        switch (value) {
            case Map<?, ?> map when !map.isEmpty() -> map.forEach((key, entry) -> out.putAll(flatten(prefix + "." + key, entry)));
            case List<?> list when !list.isEmpty() -> {
                for (int i = 0; i < list.size(); i++) {
                    out.putAll(flatten(prefix + "[" + i + "]", list.get(i)));
                }
            }
            case null, default -> out.put(prefix, canonical(value));
        }
        return out;
    }
}
