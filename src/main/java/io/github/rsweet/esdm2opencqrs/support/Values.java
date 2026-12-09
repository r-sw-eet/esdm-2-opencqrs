package io.github.rsweet.esdm2opencqrs.support;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The value words of JSON Schema over plain JSON values, the same in every language of the family. */
public final class Values {

    private static final Pattern DAY = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Pattern TIME = Pattern.compile(
            "([0-9]{4}-[0-9]{2}-[0-9]{2})T((?:[01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9])(?:\\.([0-9]+))?(Z|[+-](?:[01][0-9]|2[0-3]):[0-5][0-9])");
    private static final Pattern LOOSE = Pattern.compile(
            "([0-9-]{10}T[0-9]{2}:[0-9]{2})(:[0-9]{2}(?:\\.[0-9]+)?)?(Z|[+-][0-9]{2}:[0-9]{2})?");
    private static final DateTimeFormatter MILLIS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final BigDecimal LARGEST_SAFE = new BigDecimal("9007199254740991");

    private Values() {}

    /** What is wrong with a value, and the way to it: names and list positions from 0. */
    public record Issue(List<Object> path, String message) {}

    // ---- equality -----------------------------------------------------------------------------------------

    /** Whether two JSON values are equal: 1 and 1.0 are one number, the order of keys does not count. */
    public static boolean same(Object left, Object right) {
        return canonical(left).equals(canonical(right));
    }

    private static Object canonical(Object value) {
        return switch (value) {
            case null -> List.of();
            case Number number -> {
                BigDecimal exact = exact(number);
                yield exact.signum() == 0 ? BigDecimal.ZERO : exact.stripTrailingZeros();
            }
            case Map<?, ?> map -> {
                Map<String, Object> sorted = new TreeMap<>();
                map.forEach((key, held) -> sorted.put(String.valueOf(key), canonical(held)));
                yield sorted;
            }
            // Wrapped, so that a list is never equal to the mark of null.
            case Collection<?> items -> List.of(items.stream().map(Values::canonical).toList());
            default -> value;
        };
    }

    private static BigDecimal exact(Number number) {
        return number instanceof BigDecimal decimal ? decimal : new BigDecimal(String.valueOf(number));
    }

    // ---- days and moments ---------------------------------------------------------------------------------

    /** A day that exists, in the years 0001 to 9999. */
    public static boolean isDay(String text) {
        if (!DAY.matcher(text).matches() || text.startsWith("0000")) {
            return false;
        }
        try {
            LocalDate.parse(text);
            return true;
        } catch (DateTimeException none) {
            return false;
        }
    }

    /** A date-time in UTC with milliseconds, the rest cut off; null when the text is none. */
    public static String inUtc(String text) {
        Matcher match = TIME.matcher(text);
        if (!match.matches() || !isDay(match.group(1))) {
            return null;
        }
        String fraction = match.group(3) == null ? "" : match.group(3);
        LocalDateTime local = LocalDateTime.parse(match.group(1) + "T" + match.group(2) + "." + (fraction + "000").substring(0, 3));
        String zone = match.group(4);
        int minutes = zone.equals("Z") ? 0
                : (zone.charAt(0) == '-' ? -1 : 1) * (Integer.parseInt(zone.substring(1, 3)) * 60 + Integer.parseInt(zone.substring(4)));
        LocalDateTime utc = local.minusMinutes(minutes);
        return utc.getYear() < 1 || utc.getYear() > 9999 ? null : MILLIS.format(utc);
    }

    /** The instant of a date or a date-time text, and whether it has a time of day. */
    public record Moment(LocalDateTime utc, boolean timed) {

        /** A day stays a day; a date-time is in UTC with milliseconds. */
        public String text() {
            return timed ? MILLIS.format(utc) : day();
        }

        public String day() {
            return utc.toLocalDate().toString();
        }

        /** Null when the result leaves the years 0001 to 9999. */
        public Moment plusDays(long days) {
            LocalDateTime moved = Math.abs(days) > 4_000_000 ? null : utc.plusDays(days);
            return moved == null || moved.getYear() < 1 || moved.getYear() > 9999 ? null : new Moment(moved, timed);
        }
    }

    /** More lenient than {@link #inUtc}, for texts of stored events: no zone is UTC, the seconds may miss; a day is its midnight. */
    public static Moment moment(String text) {
        if (isDay(text)) {
            return new Moment(LocalDate.parse(text).atStartOfDay(), false);
        }
        Matcher match = LOOSE.matcher(text);
        String full = match.matches() ? match.group(1) + (match.group(2) == null ? ":00" : match.group(2)) + (match.group(3) == null ? "Z" : match.group(3)) : text;
        String utc = inUtc(full);
        return utc == null ? null : new Moment(LocalDateTime.parse(utc.substring(0, utc.length() - 1)), true);
    }

    // ---- order --------------------------------------------------------------------------------------------

    /** Texts in the order of their code points, as the read store has them; {@code compareTo} orders UTF-16 units. */
    public static int compare(String left, String right) {
        int length = Math.min(left.length(), right.length());
        for (int i = 0; i < length; i++) {
            char a = left.charAt(i);
            char b = right.charAt(i);
            if (a != b) {
                return rank(a) - rank(b);
            }
        }
        return left.length() - right.length();
    }

    // Halves of a pair stand for the highest code points.
    private static int rank(char unit) {
        return unit < 0xd800 ? unit : unit < 0xe000 ? unit + 0x2000 : unit - 0x800;
    }

    // ---- the words ----------------------------------------------------------------------------------------

    private static boolean isType(Object value, String type) {
        return switch (type) {
            case "null" -> value == null;
            case "array" -> value instanceof Collection<?>;
            case "object" -> value instanceof Map<?, ?>;
            case "integer" -> value instanceof Number number && exact(number).stripTrailingZeros().scale() <= 0;
            case "number" -> value instanceof Number;
            case "string" -> value instanceof String;
            default -> value instanceof Boolean;
        };
    }

    private static boolean atLeast(Object limit, BigDecimal value, int least) {
        return !(limit instanceof Number number) || value.compareTo(exact(number)) >= least;
    }

    private static boolean atMost(Object limit, BigDecimal value, int most) {
        return !(limit instanceof Number number) || value.compareTo(exact(number)) <= most;
    }

    // The first word of the rule that the value breaks, else null.
    private static String broken(Map<String, ?> rule, Object value) {
        Object types = rule.get("type");
        if (types != null && (types instanceof Collection<?> any ? any : List.of(types)).stream().noneMatch(type -> isType(value, String.valueOf(type)))) {
            return "type";
        }
        if (rule.get("enum") instanceof Collection<?> known && known.stream().noneMatch(one -> same(one, value))) {
            return "enum";
        }
        if (rule.containsKey("const") && !same(rule.get("const"), value)) {
            return "const";
        }
        return switch (value) {
            case Number number -> {
                BigDecimal exact = exact(number);
                yield !atLeast(rule.get("minimum"), exact, 0) ? "minimum"
                        : !atMost(rule.get("maximum"), exact, 0) ? "maximum"
                        : !atLeast(rule.get("exclusiveMinimum"), exact, 1) ? "exclusiveMinimum"
                        : !atMost(rule.get("exclusiveMaximum"), exact, -1) ? "exclusiveMaximum"
                        : rule.get("multipleOf") instanceof Number of && exact.remainder(exact(of)).signum() != 0 ? "multipleOf"
                        : null;
            }
            case String text -> {
                BigDecimal length = BigDecimal.valueOf(text.codePointCount(0, text.length()));
                yield !atLeast(rule.get("minLength"), length, 0) ? "minLength"
                        : !atMost(rule.get("maxLength"), length, 0) ? "maxLength"
                        : "date".equals(rule.get("format")) && !isDay(text) || "date-time".equals(rule.get("format")) && inUtc(text) == null ? "format"
                        : null;
            }
            case Collection<?> items -> {
                BigDecimal size = BigDecimal.valueOf(items.size());
                yield !atLeast(rule.get("minItems"), size, 0) ? "minItems"
                        : !atMost(rule.get("maxItems"), size, 0) ? "maxItems"
                        : Boolean.TRUE.equals(rule.get("uniqueItems")) && new HashSet<>(items.stream().map(Values::canonical).toList()).size() < items.size()
                                ? "uniqueItems" : null;
            }
            case null, default -> null;
        };
    }

    /** The value with its date-times in UTC; what breaks the rule goes to {@code issues}. */
    @SuppressWarnings("unchecked")
    public static Object judge(Map<String, ?> rule, Object value, List<Object> path, List<Issue> issues) {
        String word = broken(rule, value);
        if (word != null) {
            issues.add(new Issue(path, "breaks " + word + ": " + text(rule.get(word))));
            return value;
        }
        if (value instanceof String text) {
            return "date-time".equals(rule.get("format")) ? inUtc(text) : text;
        }
        if (value instanceof Collection<?> items) {
            if (!(rule.get("items") instanceof Map<?, ?> item)) {
                return value;
            }
            List<Object> judged = new ArrayList<>();
            for (Object each : items) {
                judged.add(judge((Map<String, ?>) item, each, longer(path, judged.size()), issues));
            }
            return judged;
        }
        if (!(value instanceof Map<?, ?> given)) {
            return value;
        }
        if (rule.get("required") instanceof Collection<?> required) {
            required.stream().filter(name -> !given.containsKey(name)).forEach(name -> issues.add(new Issue(longer(path, name), "is required")));
        }
        Map<String, Object> judged = new LinkedHashMap<>((Map<String, ?>) given);
        if (rule.get("properties") instanceof Map<?, ?> properties) {
            properties.forEach((name, inner) -> {
                if (judged.containsKey(name)) {
                    judged.put((String) name, judge((Map<String, ?>) inner, judged.get(name), longer(path, name), issues));
                }
            });
        }
        return judged;
    }

    /** A JSON value as text, for messages. */
    public static String text(Object value) {
        return switch (value) {
            case String text -> '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
            case Collection<?> items -> "[" + String.join(",", items.stream().map(Values::text).toList()) + "]";
            case Map<?, ?> map -> "{" + String.join(",", map.entrySet().stream().map(one -> text(String.valueOf(one.getKey())) + ":" + text(one.getValue())).toList()) + "}";
            case null, default -> String.valueOf(value);
        };
    }

    private static List<Object> longer(List<Object> path, Object step) {
        List<Object> longer = new ArrayList<>(path);
        longer.add(step);
        return longer;
    }

    // ---- open values --------------------------------------------------------------------------------------

    /** Why an open value would not come back from the stores as it was sent, or null. No recursion. */
    public static String unkept(Object value) {
        ArrayDeque<Object[]> open = new ArrayDeque<>(List.<Object[]>of(new Object[] {value}));
        while (!open.isEmpty()) {
            Object next = open.pop()[0];
            if (next instanceof Number number && exact(number).abs().compareTo(LARGEST_SAFE) > 0) {
                return "a number beyond 2^53 is not kept";
            }
            if (next instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    String key = String.valueOf(entry.getKey());
                    if (key.startsWith("$") || key.equals("__proto__") || key.equals("_bsontype")) {
                        return "the key \"" + key + "\" is not kept";
                    }
                    open.push(new Object[] {entry.getValue()});
                }
            } else if (next instanceof Collection<?> items) {
                items.forEach(item -> open.push(new Object[] {item}));
            }
        }
        return null;
    }
}
