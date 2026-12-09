package app.todo.support;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.DoubleBinaryOperator;
import java.util.function.UnaryOperator;

/** FEEL at run time over plain values: null goes through, two types do not compare, and only true is true. */
public final class Dyn {

    private Dyn() {}

    /** The result of a guard, an invariant or a condition: null is not true. */
    public static boolean truthy(Object value) {
        return Boolean.TRUE.equals(value);
    }

    public static Object and(Object left, Object right) {
        if (Boolean.FALSE.equals(left) || Boolean.FALSE.equals(right)) {
            return false;
        }
        return truthy(left) && truthy(right) ? true : null;
    }

    public static Object or(Object left, Object right) {
        if (truthy(left) || truthy(right)) {
            return true;
        }
        return Boolean.FALSE.equals(left) && Boolean.FALSE.equals(right) ? false : null;
    }

    public static Object not(Object value) {
        return value instanceof Boolean flag ? (Object) !flag : null;
    }

    public static Object get(Object target, String property) {
        return target instanceof Map<?, ?> map ? map.get(property) : null;
    }

    private static Class<?> kind(Object value) {
        return switch (value) {
            case Number ignored -> Number.class;
            case String ignored -> String.class;
            case Boolean ignored -> Boolean.class;
            case Collection<?> ignored -> Collection.class;
            case Map<?, ?> ignored -> Map.class;
            default -> value.getClass();
        };
    }

    /** Null equals null and nothing else; between two types the answer is null. */
    public static Object eq(Object left, Object right) {
        if (left == null || right == null) {
            return left == right;
        }
        return kind(left) == kind(right) ? (Object) same(left, right) : null;
    }

    public static Object ne(Object left, Object right) {
        return not(eq(left, right));
    }

    private static boolean same(Object left, Object right) {
        if (left instanceof Number a && right instanceof Number b) {
            return a.doubleValue() == b.doubleValue();
        }
        if (left instanceof Collection<?> a && right instanceof Collection<?> b) {
            Iterator<?> other = b.iterator();
            return a.size() == b.size() && a.stream().allMatch(item -> same(item, other.next()));
        }
        if (left instanceof Map<?, ?> a && right instanceof Map<?, ?> b) {
            return a.size() == b.size()
                    && a.entrySet().stream().allMatch(entry -> b.containsKey(entry.getKey()) && same(entry.getValue(), b.get(entry.getKey())));
        }
        return left == null ? right == null : left.equals(right);
    }

    // Numbers by value and texts by their characters have an order, nothing else.
    private static Integer order(Object left, Object right) {
        if (left instanceof Number a && right instanceof Number b) {
            return Double.compare(a.doubleValue() + 0.0, b.doubleValue() + 0.0);
        }
        return left instanceof String a && right instanceof String b ? (Integer) Values.compare(a, b) : null;
    }

    public static Object lt(Object left, Object right) {
        Integer order = order(left, right);
        return order == null ? null : (Object) (order < 0);
    }

    public static Object le(Object left, Object right) {
        Integer order = order(left, right);
        return order == null ? null : (Object) (order <= 0);
    }

    public static Object gt(Object left, Object right) {
        return lt(right, left);
    }

    public static Object ge(Object left, Object right) {
        return le(right, left);
    }

    /** {@code x in [p, q]}: true or false, never null; a null matches a null item only. */
    public static Object in(Object value, Object... items) {
        for (Object item : items) {
            if (truthy(eq(value, item))) {
                return true;
            }
        }
        return false;
    }

    public static Object listContains(Object list, Object value) {
        return list instanceof Collection<?> items ? in(value, items.toArray()) : null;
    }

    /** True when every item holds, false when one does not, else null. */
    public static Object every(Object list, UnaryOperator<Object> test) {
        if (!(list instanceof Collection<?> items)) {
            return null;
        }
        Object all = true;
        for (Object item : items) {
            all = and(all, test.apply(item));
        }
        return all;
    }

    public static Object some(Object list, UnaryOperator<Object> test) {
        if (!(list instanceof Collection<?> items)) {
            return null;
        }
        Object any = false;
        for (Object item : items) {
            any = or(any, test.apply(item));
        }
        return any;
    }

    public static Object filter(Object list, UnaryOperator<Object> test) {
        if (!(list instanceof Collection<?> items)) {
            return null;
        }
        List<Object> kept = new ArrayList<>();
        for (Object item : items) {
            if (truthy(test.apply(item))) {
                kept.add(item);
            }
        }
        return kept;
    }

    public static Object count(Object list) {
        return list instanceof Collection<?> items ? (Object) (long) items.size() : null;
    }

    /** In list order as binary64; the sum of nothing is 0. */
    public static Object sum(Object list) {
        if (!(list instanceof Collection<?> items)) {
            return null;
        }
        Object total = 0L;
        for (Object item : items) {
            total = add(total, item);
        }
        return total;
    }

    public static Object add(Object left, Object right) {
        return numeric(left, right, (a, b) -> a + b);
    }

    public static Object subtract(Object left, Object right) {
        return numeric(left, right, (a, b) -> a - b);
    }

    public static Object multiply(Object left, Object right) {
        return numeric(left, right, (a, b) -> a * b);
    }

    /** A zero divisor gives null. */
    public static Object divide(Object left, Object right) {
        return numeric(left, right, (a, b) -> a / b);
    }

    public static Object negate(Object value) {
        return value instanceof Number ? subtract(0L, value) : null;
    }

    private static Object numeric(Object left, Object right, DoubleBinaryOperator compute) {
        if (!(left instanceof Number a) || !(right instanceof Number b)) {
            return null;
        }
        double result = compute.applyAsDouble(a.doubleValue(), b.doubleValue());
        if (!Double.isFinite(result)) {
            return null;
        }
        return Numbers.plain(result);
    }

    private static Object texts(Object left, Object right, BiPredicate<String, String> test) {
        return left instanceof String a && right instanceof String b ? (Object) test.test(a, b) : null;
    }

    public static Object startsWith(Object text, Object part) {
        return texts(text, part, String::startsWith);
    }

    public static Object endsWith(Object text, Object part) {
        return texts(text, part, String::endsWith);
    }

    public static Object contains(Object text, Object part) {
        return texts(text, part, String::contains);
    }

    private static Values.Moment moment(Object value) {
        return value instanceof String text ? Values.moment(text) : null;
    }

    /** The day of a date or date-time text, in UTC. */
    public static Object date(Object value) {
        Values.Moment at = moment(value);
        return at == null ? null : at.day();
    }

    /** A date stays a date; a date-time keeps its time of day, in UTC with milliseconds. */
    public static Object shift(Object value, long days) {
        Values.Moment at = moment(value);
        Values.Moment moved = at == null ? null : at.plusDays(days);
        return moved == null ? null : moved.text();
    }

    // Two texts of which one is declared as a date or a date-time compare as instants; a date is its midnight in UTC.
    private static Integer apart(Object left, Object right) {
        Values.Moment a = moment(left);
        Values.Moment b = moment(right);
        return a == null || b == null ? null : (Integer) a.utc().compareTo(b.utc());
    }

    /** A text that is no date equals the same text only, and has no order. */
    public static Object eqTime(Object left, Object right) {
        Integer apart = apart(left, right);
        return apart == null ? eq(left, right) : (Object) (apart == 0);
    }

    public static Object neTime(Object left, Object right) {
        return not(eqTime(left, right));
    }

    public static Object ltTime(Object left, Object right) {
        Integer apart = apart(left, right);
        return apart == null ? null : (Object) (apart < 0);
    }

    public static Object leTime(Object left, Object right) {
        Integer apart = apart(left, right);
        return apart == null ? null : (Object) (apart <= 0);
    }

    public static Object gtTime(Object left, Object right) {
        return ltTime(right, left);
    }

    public static Object geTime(Object left, Object right) {
        return leTime(right, left);
    }

    public static Object inTime(Object value, Object... items) {
        return java.util.Arrays.stream(items).anyMatch(item -> truthy(eqTime(value, item)));
    }

    public static Object listContainsTime(Object list, Object value) {
        return list instanceof Collection<?> items ? inTime(value, items.toArray()) : null;
    }

    public static Object today() {
        return Times.now().substring(0, 10);
    }

    public static Object now() {
        return Times.now();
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

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }
}
