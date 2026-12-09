package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.model.Field;
import java.util.Collection;
import java.util.Map;
import java.util.stream.Collectors;

/** JSON-Schema types to Java types, plus literal rendering for schema defaults. */
public final class JavaTypes {

    /** A field without one JSON type: Java's null is "not stated", a JSON null is a node. */
    public static final String UNTYPED = "tools.jackson.databind.JsonNode";

    private JavaTypes() {}

    public static String of(String jsonType) {
        return switch (jsonType) {
            case "string" -> "String";
            case "boolean" -> "Boolean";
            case "number" -> "Double";
            case "integer" -> "Long";
            case "array" -> "java.util.List<Object>";
            case "object" -> "java.util.Map<String, Object>";
            default -> UNTYPED;
        };
    }

    /** Whether the component holds a JSON node, which a FEEL expression reads through {@code Json.value}. */
    public static boolean untyped(String jsonType) {
        return of(jsonType).equals(UNTYPED);
    }

    /** The Java literal for a field's schema default, or a type-appropriate empty value, as the component's type. */
    public static String defaultLiteral(Field field) {
        return untyped(field.jsonType())
                ? field.hasDefault() ? node(plainDefault(field)) : "null"
                : plainDefault(field);
    }

    /** A plain value as the node an untyped component holds. */
    public static String node(String value) {
        return "tools.jackson.databind.json.JsonMapper.shared().<" + UNTYPED + ">valueToTree(" + value + ")";
    }

    /** The same as a plain value. */
    public static String plainDefault(Field field) {
        if (field.hasDefault()) {
            return literal(field.jsonType(), field.defaultValue());
        }
        return switch (field.jsonType()) {
            case "boolean" -> "false";
            case "number" -> "0.0d";
            case "integer" -> "0L";
            case "string" -> "\"\"";
            case "array" -> "java.util.List.of()";
            case "object" -> "java.util.Map.of()";
            default -> "(Object) null";
        };
    }

    /** A literal of the Java type a JSON type has; without one it follows from the value. */
    public static String literal(String jsonType, Object value) {
        return switch (value) {
            case null -> "null";
            case Boolean flag -> String.valueOf(flag);
            case Number number -> jsonType.equals("number") || number.doubleValue() != Math.rint(number.doubleValue())
                    ? number.doubleValue() + "d"
                    : number.longValue() + "L";
            case Map<?, ?> map -> map.isEmpty() ? "java.util.Map.of()" : "java.util.Map.ofEntries(" + map.entrySet().stream()
                    .map(entry -> "java.util.Map.entry(" + Q.string(String.valueOf(entry.getKey())) + ", (Object) "
                            + literal("mixed", entry.getValue()) + ")")
                    .collect(Collectors.joining(", ")) + ")";
            case Collection<?> items -> items.isEmpty() ? "java.util.List.of()" : "java.util.List.of(" + items.stream()
                    .map(item -> "(Object) " + literal("mixed", item)).collect(Collectors.joining(", ")) + ")";
            default -> Q.string(String.valueOf(value));
        };
    }

    public static String nullLiteral(Field field) {
        return field.required() || field.hasDefault() ? defaultLiteral(field) : "null";
    }
}
