package app.todo.support;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Runtime of FEEL compiled over untyped values: maps, lists, strings, numbers, booleans. */
public final class Dyn {

    private Dyn() {}

    /** Only {@code true} is true; FEEL's null and every other value fail a test. */
    public static boolean truthy(Object value) {
        return Boolean.TRUE.equals(value);
    }

    public static Object get(Object target, String property) {
        return target instanceof Map<?, ?> map ? map.get(property) : null;
    }

    /** A bare name inside a list filter: the current item's property, else the outer binding. */
    public static Object member(Object item, String property, Object outer) {
        if (item instanceof Map<?, ?> map && map.containsKey(property)) {
            return map.get(property);
        }
        return outer;
    }

    public static List<Object> list(Object value) {
        if (value instanceof Collection<?> collection) {
            return new ArrayList<>(collection);
        }
        return value == null ? List.of() : List.of(value);
    }

    public static List<Object> filter(Object value, Predicate<Object> condition) {
        List<Object> out = new ArrayList<>();
        for (Object item : list(value)) {
            if (condition.test(item)) {
                out.add(item);
            }
        }
        return out;
    }

    public static boolean equal(Object left, Object right) {
        if (left instanceof Number a && right instanceof Number b) {
            return Double.compare(a.doubleValue(), b.doubleValue()) == 0;
        }
        return java.util.Objects.equals(left, right);
    }

    public static boolean in(Object value, List<Object> candidates) {
        return candidates.stream().anyMatch(candidate -> equal(value, candidate));
    }

    public static boolean listContains(Object list, Object element) {
        return list instanceof Collection<?> collection && collection.stream().anyMatch(item -> equal(item, element));
    }

    /** Numbers by value, strings by their characters; anything else (null included) is not ordered. */
    @SuppressWarnings("unchecked")
    public static Object ordered(String operator, Object left, Object right) {
        int comparison;
        if (left instanceof Number a && right instanceof Number b) {
            comparison = Double.compare(a.doubleValue(), b.doubleValue());
        } else if (left instanceof String a && right instanceof String b) {
            comparison = a.compareTo(b);
        } else {
            return null;
        }
        return switch (operator) {
            case "<" -> comparison < 0;
            case "<=" -> comparison <= 0;
            case ">" -> comparison > 0;
            default -> comparison >= 0;
        };
    }

    public static Object count(Object value) {
        return value instanceof Collection<?> collection ? (long) collection.size() : null;
    }

    public static Object sum(Object value) {
        double total = 0;
        for (Object item : list(value)) {
            if (!(item instanceof Number number)) {
                return null;
            }
            total += number.doubleValue();
        }
        return total;
    }

    public static Object add(Object left, Object right) {
        if (left instanceof String a && right instanceof String b) {
            return a + b;
        }
        return arithmetic(left, right, '+');
    }

    public static Object subtract(Object left, Object right) {
        return arithmetic(left, right, '-');
    }

    public static Object multiply(Object left, Object right) {
        return arithmetic(left, right, '*');
    }

    public static Object divide(Object left, Object right) {
        return arithmetic(left, right, '/');
    }

    public static Object negate(Object value) {
        return value instanceof Number number ? -number.doubleValue() : null;
    }

    // ---- into typed command fields --------------------------------------------

    public static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    public static Long asLong(Object value) {
        return value instanceof Number number ? (Long) number.longValue() : null;
    }

    public static Double asDouble(Object value) {
        return value instanceof Number number ? (Double) number.doubleValue() : null;
    }

    public static Boolean asBoolean(Object value) {
        return value instanceof Boolean flag ? flag : null;
    }

    @SuppressWarnings("unchecked")
    public static <T> List<T> asList(Object value) {
        return value instanceof List<?> list ? (List<T>) list : null;
    }

    /** A FEEL context literal: alternating keys and values, in source order. */
    public static Map<String, Object> context(Object... entries) {
        Map<String, Object> context = new java.util.LinkedHashMap<>();
        for (int i = 0; i + 1 < entries.length; i += 2) {
            context.put((String) entries[i], entries[i + 1]);
        }
        return context;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    private static Object arithmetic(Object left, Object right, char operator) {
        if (!(left instanceof Number a) || !(right instanceof Number b)) {
            return null;
        }
        double x = a.doubleValue();
        double y = b.doubleValue();
        double result = switch (operator) {
            case '+' -> x + y;
            case '-' -> x - y;
            case '*' -> x * y;
            default -> y == 0 ? Double.NaN : x / y;
        };
        if (Double.isNaN(result)) {
            return null;
        }
        // Whole results stay integers, so a mapped integer field gets an integer.
        return result == Math.rint(result) && Math.abs(result) < 9.0e15 ? (Object) (long) result : (Object) result;
    }
}
