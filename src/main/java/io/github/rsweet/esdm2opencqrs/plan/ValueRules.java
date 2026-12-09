package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Raw;
import io.github.rsweet.esdm2opencqrs.support.Values;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** The value words of a command's JSON Schema: those nobody checks, those with a value they cannot have, and defaults that break them. */
public final class ValueRules {

    private static final Set<String> TYPES = Set.of("string", "integer", "number", "boolean", "array", "object", "null");

    private static final Predicate<Object> COUNT = value -> isNumber(value) && ((Number) value).doubleValue() >= 0
            && ((Number) value).doubleValue() == Math.rint(((Number) value).doubleValue());

    /** The checked words and the values they may have. */
    private static final Map<String, Predicate<Object>> WORDS = Map.ofEntries(
            Map.entry("type", value -> !Raw.list(value).isEmpty() && Raw.list(value).stream().allMatch(type -> TYPES.contains(String.valueOf(type)))),
            Map.entry("enum", value -> value instanceof Collection<?> values && !values.isEmpty()),
            Map.entry("const", value -> true),
            Map.entry("minimum", ValueRules::isNumber),
            Map.entry("maximum", ValueRules::isNumber),
            Map.entry("exclusiveMinimum", ValueRules::isNumber),
            Map.entry("exclusiveMaximum", ValueRules::isNumber),
            Map.entry("multipleOf", value -> isNumber(value) && ((Number) value).doubleValue() > 0),
            Map.entry("minLength", COUNT),
            Map.entry("maxLength", COUNT),
            Map.entry("format", String.class::isInstance),
            Map.entry("minItems", COUNT),
            Map.entry("maxItems", COUNT),
            Map.entry("uniqueItems", Boolean.class::isInstance),
            Map.entry("required", value -> value instanceof Collection<?> names && names.stream().allMatch(String.class::isInstance)),
            Map.entry("properties", Map.class::isInstance),
            Map.entry("items", value -> true));

    /** Words that narrow a value and that no generator checks. */
    private static final Set<String> UNCHECKED = Set.of(
            "pattern", "allOf", "anyOf", "oneOf", "not", "if", "then", "else", "$ref", "$dynamicRef", "contains", "minContains",
            "maxContains", "prefixItems", "additionalItems", "unevaluatedItems", "additionalProperties", "unevaluatedProperties",
            "patternProperties", "propertyNames", "minProperties", "maxProperties", "dependencies", "dependentRequired",
            "dependentSchemas");

    private ValueRules() {}

    private static boolean isNumber(Object value) {
        return value instanceof Number number && Double.isFinite(number.doubleValue());
    }

    private static boolean admitsAll(Object schema) {
        return Boolean.TRUE.equals(schema) || schema instanceof Map<?, ?> map && map.isEmpty();
    }

    private static boolean isUnchecked(String word, Object value) {
        return UNCHECKED.contains(word) && !admitsAll(value);
    }

    /** What a command from outside is judged by, per field; the identity has a rule of its own. */
    public static Map<String, Map<String, Object>> of(Aggregate aggregate, Command command) {
        Map<String, Map<String, Object>> rules = new LinkedHashMap<>();
        command.data().fields().stream().filter(field -> aggregate.free() || !field.name().equals(aggregate.identityField()))
                .forEach(field -> rules.put(field.name(), rule(field.schema(), "", new Findings())));
        return rules;
    }

    static Findings findings(Aggregate aggregate) {
        Findings all = new Findings();
        for (Command command : aggregate.commands()) {
            Findings findings = new Findings();
            check(aggregate, command, findings);
            String at = "core: command \"" + command.name() + "\": ";
            findings.errors().forEach(error -> all.error(at + error));
            findings.warnings().forEach(warning -> all.warn(at + warning));
        }
        return all;
    }

    private static void check(Aggregate aggregate, Command command, Findings findings) {
        command.data().raw().forEach((word, value) -> {
            if (!Set.of("type", "properties", "required").contains(word) && (WORDS.containsKey(word) || isUnchecked(word, value))) {
                findings.warn("its data has \"" + word + "\", which is not checked");
            }
        });
        for (Field field : command.data().fields()) {
            // The identity is judged by its own rule (1002), so the words of its schema are not asked.
            if (!aggregate.free() && field.name().equals(aggregate.identityField())) {
                field.schema().keySet().stream().filter(word -> !word.equals("type") && (WORDS.containsKey(word) || UNCHECKED.contains(word)))
                        .forEach(word -> findings.warn("the identity \"" + field.name() + "\" has \"" + word + "\", which is not checked"));
                continue;
            }
            int errors = findings.errors().size();
            Map<String, Object> rule = rule(field.schema(), "\"" + field.name() + "\"", findings);
            if (field.hasDefault() && findings.errors().size() == errors) {
                List<Values.Issue> issues = new ArrayList<>();
                Values.judge(rule, field.defaultValue(), List.of(field.name()), issues);
                if (!issues.isEmpty()) {
                    findings.error("the default " + Values.text(field.defaultValue()) + " of \"" + field.name() + "\" " + issues.getFirst().message());
                }
            }
        }
    }

    /** The rule of a schema, with a finding per word that is not checked or has a value it cannot have. */
    private static Map<String, Object> rule(Object raw, String at, Findings findings) {
        Map<String, Object> rule = new LinkedHashMap<>();
        if (admitsAll(raw)) {
            return rule;
        }
        if (!(raw instanceof Map<?, ?>)) {
            findings.error(at + " has the schema " + Values.text(raw) + ", which is none a value can have");
            return rule;
        }
        Raw.record(raw).forEach((word, value) -> {
            if (isUnchecked(word, value)) {
                findings.warn(at + " has \"" + word + "\", which is not checked");
            } else if (word.equals("format") && !"date".equals(value) && !"date-time".equals(value)) {
                findings.warn(at + " has the format \"" + value + "\", which is not checked");
            } else if (WORDS.containsKey(word) && !WORDS.get(word).test(value)) {
                findings.error(at + " has \"" + word + "\" with the value " + Values.text(value));
            } else if (word.equals("items")) {
                rule.put(word, rule(value, "an item of " + at, findings));
            } else if (word.equals("properties")) {
                Map<String, Object> properties = new LinkedHashMap<>();
                Raw.record(value).forEach((name, schema) -> properties.put(name, rule(schema, "\"" + name + "\" of " + at, findings)));
                rule.put(word, properties);
            } else if (WORDS.containsKey(word)) {
                rule.put(word, value);
            }
        });
        return rule;
    }
}
