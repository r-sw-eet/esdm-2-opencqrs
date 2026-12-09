package io.github.rsweet.esdm2opencqrs.feel;

import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Raw;
import io.github.rsweet.esdm2opencqrs.model.Schema;
import io.github.rsweet.esdm2opencqrs.support.Values;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a FEEL expression gives, as far as the schemas of the model tell.
 *
 * @param whole false for a quotient or a literal fraction, null when it is not known
 * @param time {@code date} or {@code date-time}, by the format of the schema or as the result of a date function
 * @param values the declared values ({@code enum}, {@code const}), or the one of a literal
 * @param item the items of a list
 * @param of the properties of an object, null when it declares none
 */
public record FeelType(Is is, Boolean whole, String time, List<Object> values, boolean literal, FeelType item, Map<String, FeelType> of) {

    public enum Is {
        ANY,
        NULL,
        BOOLEAN,
        NUMBER,
        STRING,
        LIST,
        OBJECT,
        DURATION;

        @Override
        public String toString() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    public static final FeelType ANY = of(Is.ANY);
    public static final FeelType NULL = of(Is.NULL);
    public static final FeelType BOOLEAN = of(Is.BOOLEAN);
    public static final FeelType STRING = of(Is.STRING);
    public static final FeelType NUMBER = of(Is.NUMBER);

    /** The place takes any value but a duration. */
    public static final FeelType ANY_VALUE = new FeelType(Is.ANY, null, "value", null, false, null, null);

    /** The place asks for true or false. */
    public static final FeelType PREDICATE = new FeelType(Is.BOOLEAN, null, "predicate", null, false, null, null);

    /** Stands for every other name in a scope where no schema is known. */
    public static final String EVERY_NAME = "*";

    static FeelType of(Is is) {
        return new FeelType(is, null, null, null, false, null, null);
    }

    static FeelType number(Boolean whole, List<Object> values, boolean literal) {
        return new FeelType(Is.NUMBER, whole, null, values, literal, null, null);
    }

    static FeelType text(String time, List<Object> values, boolean literal) {
        return new FeelType(Is.STRING, null, time, values, literal, null, null);
    }

    public static FeelType text(List<String> values) {
        return text(null, List.copyOf(values), false);
    }

    public static FeelType list(FeelType item) {
        return new FeelType(Is.LIST, null, null, null, false, item, null);
    }

    public static FeelType object(Map<String, FeelType> of) {
        return new FeelType(Is.OBJECT, null, null, null, false, null, of);
    }

    boolean open() {
        return is == Is.ANY || is == Is.NULL;
    }

    boolean timed() {
        return is == Is.STRING && time != null;
    }

    String article() {
        return (is == Is.OBJECT ? "an " : "a ") + is;
    }

    /** The type a JSON Schema declares; what it leaves open is any. */
    public static FeelType ofSchema(Object raw) {
        Map<String, Object> schema = Raw.record(raw);
        List<Object> words = Raw.list(schema.get("type")).stream().filter(type -> !"null".equals(type)).toList();
        List<Object> values = schema.get("enum") instanceof Collection<?> known ? new ArrayList<>(known)
                : schema.containsKey("const") ? new ArrayList<>(java.util.Collections.singletonList(schema.get("const"))) : null;
        String format = Raw.stringOrNull(schema.get("format"));
        return switch (words.size() == 1 ? String.valueOf(words.getFirst()) : "") {
            case "string" -> text("date".equals(format) || "date-time".equals(format) ? format : null, values, false);
            case "integer" -> number(true, values, false);
            case "number" -> number(null, values, false);
            case "boolean" -> BOOLEAN;
            case "array" -> list(ofSchema(schema.get("items")));
            case "object" -> {
                if (!schema.containsKey("properties")) {
                    yield object(null);
                }
                Map<String, FeelType> of = new LinkedHashMap<>();
                Raw.record(schema.get("properties")).forEach((name, inner) -> of.put(name, ofSchema(inner)));
                yield object(of);
            }
            default -> ANY;
        };
    }

    /** The names of a schema with their types. */
    public static Map<String, FeelType> scope(Schema schema) {
        Map<String, FeelType> scope = new LinkedHashMap<>();
        for (Field field : schema.fields()) {
            scope.put(field.name(), ofSchema(field.schema()));
        }
        return scope;
    }

    private static List<Object> both(FeelType a, FeelType b) {
        if (a.values == null || b.values == null) {
            return null;
        }
        List<Object> both = new ArrayList<>(a.values);
        both.addAll(b.values);
        return both;
    }

    static FeelType merged(FeelType a, FeelType b) {
        if (a.is == Is.NULL) {
            return b;
        }
        if (b.is == Is.NULL) {
            return a;
        }
        if (a.is != b.is) {
            return ANY;
        }
        return switch (a.is) {
            case NUMBER -> number(Boolean.FALSE.equals(a.whole) || Boolean.FALSE.equals(b.whole) ? Boolean.FALSE
                    : Boolean.TRUE.equals(a.whole) && Boolean.TRUE.equals(b.whole) ? Boolean.TRUE : null, both(a, b), false);
            case STRING -> text(Objects.equals(a.time, b.time) ? a.time : a.time != null && b.time != null ? "date-time" : null, both(a, b), false);
            case BOOLEAN -> BOOLEAN;
            case LIST -> list(merged(a.item, b.item));
            case OBJECT -> object(a.of == null || b.of == null ? null : common(List.of(a.of, b.of)));
            default -> ANY;
        };
    }

    /** The common type of one name in several scopes; a name that one of them lacks is left out. */
    public static Map<String, FeelType> common(List<Map<String, FeelType>> scopes) {
        Map<String, FeelType> common = new LinkedHashMap<>();
        if (!scopes.isEmpty()) {
            scopes.getFirst().keySet().stream().filter(name -> scopes.stream().allMatch(scope -> scope.containsKey(name)))
                    .forEach(name -> common.put(name, scopes.stream().map(scope -> scope.get(name)).reduce(FeelType::merged).orElseThrow()));
        }
        return common;
    }

    /** Every name of several scopes, with the common type where two of them have it. */
    public static Map<String, FeelType> union(List<Map<String, FeelType>> scopes) {
        Map<String, FeelType> union = new LinkedHashMap<>();
        scopes.forEach(scope -> scope.forEach((name, type) -> union.merge(name, type, FeelType::merged)));
        return union;
    }

    /** Why a value of this type can never be one of the other, at any depth; null when it can. */
    public String mismatch(FeelType to) {
        if (open() || to.open()) {
            return null;
        }
        if (is != to.is) {
            return "is " + article() + ", not " + to.article();
        }
        if (is == Is.LIST) {
            String each = item.mismatch(to.item);
            return each == null ? null : "has items of which each " + each;
        }
        if (is == Is.OBJECT && of != null && to.of != null) {
            for (Map.Entry<String, FeelType> property : to.of.entrySet()) {
                FeelType given = of.get(property.getKey());
                String inner = given == null ? null : given.mismatch(property.getValue());
                if (inner != null) {
                    return "has a \"" + property.getKey() + "\" that " + inner;
                }
            }
        }
        return null;
    }

    /** Null when the value of one field can go to the other without a conversion. */
    public static String mismatch(Field from, Field to) {
        return ofSchema(from.schema()).mismatch(ofSchema(to.schema()));
    }

    boolean declares(Object value) {
        return values.stream().anyMatch(known -> Values.same(known, value));
    }

    String declared() {
        return String.join(", ", values.stream().map(String::valueOf).toList());
    }
}
