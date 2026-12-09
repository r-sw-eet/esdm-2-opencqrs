package io.github.rsweet.esdm2opencqrs.feel;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The scope of an expression in a test: names with a JSON type, {@code any}, or a JSON Schema. */
public final class FeelScope {

    private FeelScope() {}

    public static Map<String, FeelType> of(Map<String, ?> fields) {
        Map<String, FeelType> scope = new LinkedHashMap<>();
        fields.forEach((name, type) -> scope.put(name, "any".equals(type) ? FeelType.ANY
                : FeelType.ofSchema(type instanceof String word ? Map.of("type", word) : type)));
        return scope;
    }

    static List<String> errors(String expression, Map<String, ?> fields) {
        return Feel.read(expression, of(fields), FeelType.ANY_VALUE).errors();
    }
}
