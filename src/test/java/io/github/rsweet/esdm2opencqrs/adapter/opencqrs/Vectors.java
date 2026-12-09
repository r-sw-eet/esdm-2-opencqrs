package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static java.util.Map.entry;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** The runner rules of the shared vectors ({@code blueprint/vectors/README.md}, "The runner"). */
final class Vectors {

    record Case(String id, Map<String, Object> input, Map<String, Object> expect) {}

    record Suite(String name, Map<String, Object> data, List<Case> cases) {}

    interface Answer {
        Object of(Case asked) throws Exception;
    }

    private record Shape(Set<String> input, Set<String> expect) {}

    private static Shape shape(String input, String... expect) {
        return new Shape(Set.of(input.split(" ")), Set.of(expect));
    }

    private static final String[] REFUSAL = {"error", "errorCode", "query", "parameter"};

    private static final Map<String, Shape> SHAPES = Map.ofEntries(
            entry("boundary-check", shape("model stored append bound allowed")),
            entry("boundary-log", shape("model appends")),
            entry("causation-id", shape("reactor eventId index")),
            entry("check-payload", shape("payload", "error", "path")),
            entry("classify", shape("source sqlstate store code labels status body failure errorCode message root links")),
            entry("delay", shape("n")),
            entry("distance-m", shape("lat1 lng1 lat2 lng2", "tolerance")),
            entry("door-value", shape("schema value", "error", "path")),
            entry("open-value", shape("value", "error")),
            entry("arming-id", shape("manager instance timer trigger")),
            entry("error-envelope", shape("errorCode command state guard boundary invariant subject message cause limit")),
            entry("feel", shape("expression fields context", "error")),
            entry("feel-product", shape("expression fields over")),
            entry("hash-chain", shape("id subject type source correlation causation data time")),
            entry("lifecycle", shape("name annotation", "error")),
            entry("list", shape("query rows request", REFUSAL)),
            entry("list-product", shape("query filter")),
            entry("mapping", shape("mapping event", "error")),
            entry("minted-id-v5", shape("causation")),
            entry("model-gates", shape("example edits strict options", "error", "warning", "names")),
            entry("osa-distance", shape("a b max")),
            entry("outbox-id", shape("manager instance trigger index")),
            entry("parse-params", shape("query parameters raw", REFUSAL)),
            entry("pm-commit-guard", shape("stored guard")),
            entry("pm-schedule", shape("seed")),
            entry("pm-sequence", shape("manager triggers")),
            entry("pm-step", shape("manager record trigger")),
            entry("runner-capture", shape("captures step answer")),
            entry("runner-compare", shape("golden got target")),
            entry("runner-normalize", shape("endpoint sorted captures body")),
            entry("safe-id", shape("id", "error")),
            entry("search", shape("query words filter")),
            entry("search-cases", shape("query rows request", REFUSAL)),
            entry("signature", shape("kind secret body header")),
            entry("sort-copy", shape("text")),
            entry("state-machine", shape("model aggregate history command", "error", "message")),
            entry("stem", shape("word")),
            entry("store-time", shape("time")),
            entry("timer-due", shape("from value unit")),
            entry("window", shape("start steps")),
            entry("words", shape("text")));

    private Vectors() {}

    static Set<String> known() {
        return new TreeSet<>(SHAPES.keySet());
    }

    /** A suite whose every field the README names; a field nobody reads would go unchecked. */
    static Suite load(String name) {
        Map<String, Object> file = Family.vector(name);
        Shape shape = SHAPES.get(name);
        List<String> unknown = new ArrayList<>(beyond(file, Set.of("suite", "function", "description", "data", "cases"), name));
        List<Case> cases = new ArrayList<>();
        Set<String> values = new HashSet<>(shape.expect());
        values.add("value");
        for (Object item : (List<?>) file.get("cases")) {
            Map<String, Object> one = object(item);
            String id = String.valueOf(one.get("id"));
            unknown.addAll(beyond(one, Set.of("id", "input", "expect"), id));
            unknown.addAll(beyond(object(one.get("input")), shape.input(), id + ".input"));
            unknown.addAll(beyond(object(one.get("expect")), values, id + ".expect"));
            cases.add(new Case(id, object(one.get("input")), object(one.get("expect"))));
        }
        if (!unknown.isEmpty() || cases.isEmpty() || !name.equals(file.get("suite"))) {
            throw new AssertionError(name + " is not the suite this runner knows: " + unknown + ", " + cases.size() + " cases");
        }
        return new Suite(name, object(file.get("data")), cases);
    }

    private static List<String> beyond(Map<String, Object> fields, Set<String> known, String where) {
        return fields.keySet().stream().filter(field -> !known.contains(field)).map(field -> where + "." + field).toList();
    }

    /** Asks every case and tells each failure; an answer has the form of {@code expect}. */
    static void check(Suite suite, Answer answer) {
        List<String> failures = new ArrayList<>();
        for (Case asked : suite.cases()) {
            Object got;
            try {
                got = answer.of(asked);
            } catch (Exception | AssertionError thrown) {
                got = Map.of("thrown", String.valueOf(thrown));
            }
            if (!near(asked.expect(), got)) {
                Map<String, Object> want = new TreeMap<>(asked.expect());
                want.remove("tolerance");
                differs(failures, suite.name() + "/" + asked.id(), got, want);
            }
        }
        report(suite.name(), failures, suite.cases().size());
    }

    /** The answers of the app to all cases at once, in their order. */
    static void checkAll(Suite suite, Object answers) {
        List<?> all = (List<?>) answers;
        if (all.size() != suite.cases().size()) {
            throw new AssertionError(suite.name() + ": " + all.size() + " answers for " + suite.cases().size() + " cases");
        }
        check(suite, asked -> all.get(suite.cases().indexOf(asked)));
    }

    private static boolean near(Map<String, Object> expect, Object got) {
        return expect.get("tolerance") instanceof Number tolerance && got instanceof Map<?, ?> answer
                && answer.get("value") instanceof Number value
                && Math.abs(value.doubleValue() - ((Number) expect.get("value")).doubleValue()) <= tolerance.doubleValue();
    }

    static void differs(List<String> failures, String where, Object got, Object want) {
        if (!canonical(got).equals(canonical(want))) {
            failures.add(where + ": got " + canonical(got) + ", want " + canonical(want));
        }
    }

    static void report(String suite, List<String> failures, int asked) {
        if (!failures.isEmpty()) {
            throw new AssertionError(failures.size() + " of " + asked + " of " + suite + " failed:\n"
                    + String.join("\n", failures.subList(0, Math.min(60, failures.size()))));
        }
    }

    static List<Map<String, Object>> inputs(Suite suite) {
        return suite.cases().stream().map(Case::input).toList();
    }

    static Map<String, Object> value(Object value) {
        Map<String, Object> answer = new TreeMap<>();
        answer.put("value", value);
        return answer;
    }

    /** One text per JSON value: keys sorted, 1.0 as 1. */
    static String canonical(Object value) {
        return switch (value) {
            case null -> "null";
            case Number number -> plain(number);
            case Map<?, ?> map -> {
                Map<String, String> sorted = new TreeMap<>();
                map.forEach((key, held) -> sorted.put(canonical(String.valueOf(key)), canonical(held)));
                yield "{" + String.join(",", sorted.entrySet().stream().map(one -> one.getKey() + ":" + one.getValue()).toList()) + "}";
            }
            case Collection<?> items -> "[" + String.join(",", items.stream().map(Vectors::canonical).toList()) + "]";
            default -> Family.JSON.writeValueAsString(value);
        };
    }

    private static String plain(Number number) {
        BigDecimal exact = new BigDecimal(String.valueOf(number));
        return exact.signum() == 0 ? "0" : exact.stripTrailingZeros().toPlainString();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) {
        return value == null ? Map.of() : (Map<String, Object>) value;
    }
}
