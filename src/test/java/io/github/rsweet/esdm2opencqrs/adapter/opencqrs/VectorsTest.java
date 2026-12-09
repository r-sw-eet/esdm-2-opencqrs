package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.check;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.checkAll;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.inputs;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.load;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.object;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.value;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelException;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.feel.FeelScope;
import io.github.rsweet.esdm2opencqrs.feel.FeelType;
import io.github.rsweet.esdm2opencqrs.feel.Mapping;
import io.github.rsweet.esdm2opencqrs.model.Lifecycle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The shared vectors whose functions need no store: what the generator computes and what the generated app does. */
class VectorsTest {

    static final boolean[] TARGETS = {false, true};

    private static GeneratedApp library(boolean postgres) {
        return GeneratedApp.of("library", postgres);
    }

    @Test
    void everyVectorFileHasItsSuiteAndEverySuiteItsFile() {
        Set<String> files = new TreeSet<>();
        Family.vectorFiles().forEach(file -> files.add(file.getFileName().toString().replace(".json", "")));
        assertEquals(Vectors.known(), files);
    }

    // ---- FEEL ---------------------------------------------------------------------------------------------

    private static String errorClass(String text) {
        return has("takes a literal of the form", text) ? "FEEL_DURATION"
                : has("is no existing day", text) ? "FEEL_DATE"
                : has("arguments?, got", text) ? "FEEL_ARITY"
                : has("unknown field", text) ? "FEEL_UNKNOWN_FIELD"
                : has("arithmetic on", text) ? "FEEL_ARITHMETIC_TYPE"
                : has("literal zero", text) ? "FEEL_ZERO_DIVISOR"
                : has("has no order|do not compare|compared with a date|none of the declared|not a boolean|needs a", text) ? "FEEL_TYPE"
                : "no class for \"" + text + "\"";
    }

    private static boolean has(String pattern, String text) {
        return Pattern.compile(pattern).matcher(text).find();
    }

    private static boolean predicate(FeelNode node) {
        return switch (node) {
            case FeelNode.Or ignored -> true;
            case FeelNode.And ignored -> true;
            case FeelNode.Not ignored -> true;
            case FeelNode.In ignored -> true;
            case FeelNode.Quantified ignored -> true;
            case FeelNode.Binary binary -> Set.of("=", "!=", "<", "<=", ">", ">=").contains(binary.operator());
            default -> false;
        };
    }

    /** Expressions compiled into one class of the app: the value and the predicate form of each, over a context. */
    private static final class Compiled {

        private final StringBuilder code = new StringBuilder("List<java.util.function.Function<Map<String, Object>, Object>> f = new ArrayList<>();\n");
        private final FeelDyn scope = new FeelDyn("app.library", name -> "c.get(" + Q.string(name) + ")");
        private final List<Map<String, Object>> asked = new ArrayList<>();
        private final Map<String, Integer> places = new LinkedHashMap<>();

        int add(String expression, FeelNode node) {
            return places.computeIfAbsent(expression, missing -> {
                code.append("f.add(c -> ").append(scope.value(node)).append(");\n");
                code.append("f.add(c -> ").append(scope.test(node)).append(");\n");
                return places.size();
            });
        }

        void ask(int place, Object context) {
            asked.add(Map.of("place", place, "context", context));
        }

        List<?> answers(boolean postgres) {
            return (List<?>) library(postgres).ask(Map.of(), Map.of("asked", asked), code + """
                    List<Object> out = new ArrayList<>();
                    for (Object one : (List<?>) input.get("asked")) {
                        Map<String, Object> ask = (Map<String, Object>) one;
                        int place = ((Number) ask.get("place")).intValue() * 2;
                        Map<String, Object> context = (Map<String, Object>) ask.get("context");
                        Object value = f.get(place).apply(context);
                        if (!f.get(place + 1).apply(context).equals(Boolean.TRUE.equals(value))) {
                            throw new AssertionError("a predicate and a value disagree: " + one);
                        }
                        out.add(value);
                    }
                    return out;""");
        }
    }

    private static Feel.Read read(Vectors.Case one) {
        return Feel.read((String) one.input().get("expression"), FeelScope.of(object(one.input().get("fields"))), FeelType.ANY_VALUE);
    }

    /** The error class of an expression the generator refuses, else null. */
    private static String refused(Feel.Read read) {
        return read.node() == null ? "FEEL_SYNTAX" : read.errors().isEmpty() ? null : errorClass(read.errors().getFirst());
    }

    private static Object shown(String expression, Object got) {
        return got == null && predicate(Feel.parse(expression)) ? (Object) false : got;
    }

    // blueprint-test: V.door-value
    @Test
    void doorValue() {
        Vectors.Suite suite = load("door-value");
        checkAll(suite, library(false).ask(Map.of(), Map.of("cases", inputs(suite)), """
                List<Object> out = new ArrayList<>();
                for (Object one : (List<?>) input.get("cases")) {
                    Map<String, Object> asked = (Map<String, Object>) one;
                    List<Values.Issue> issues = new ArrayList<>();
                    Object value = Values.judge((Map<String, Object>) asked.get("schema"), asked.get("value"), List.of(), issues);
                    Map<String, Object> answer = new HashMap<>();
                    if (issues.isEmpty()) {
                        answer.put("value", value);
                    } else {
                        answer.put("error", "INVALID_INPUT");
                        answer.put("path", issues.get(0).path());
                    }
                    out.add(answer);
                }
                return out;"""));
    }

    // blueprint-test: V.open-value
    @Test
    void openValue() {
        Vectors.Suite suite = load("open-value");
        checkAll(suite, library(false).ask(Map.of(), Map.of("cases", inputs(suite)), """
                List<Object> out = new ArrayList<>();
                for (Object one : (List<?>) input.get("cases")) {
                    out.add(Values.unkept(((Map<String, Object>) one).get("value")) == null ? Map.of("value", "kept") : Map.of("error", "INVALID_INPUT"));
                }
                return out;"""));
    }

    // blueprint-test: V.feel
    @Test
    void feel() {
        Vectors.Suite suite = load("feel");
        Compiled compiled = new Compiled();
        Map<String, Integer> answered = new LinkedHashMap<>();
        for (Vectors.Case one : suite.cases()) {
            Feel.Read read = read(one);
            if (refused(read) == null) {
                answered.put(one.id(), compiled.asked.size());
                compiled.ask(compiled.add(one.input().get("expression") + " " + one.input().get("fields"), read.node()), one.input().get("context"));
            }
        }
        List<?> answers = compiled.answers(false);
        check(suite, one -> {
            String expression = (String) one.input().get("expression");
            String refused = refused(read(one));
            return refused != null ? Map.of("error", refused) : value(shown(expression, answers.get(answered.get(one.id()))));
        });
    }

    private static void feelProduct(boolean all) {
        Vectors.Suite suite = load("feel-product");
        Map<String, Object> values = object(suite.data().get("values"));
        List<?> sample = (List<?>) suite.data().get("sample");
        Compiled compiled = new Compiled();
        List<String> where = new ArrayList<>();
        List<String> expressions = new ArrayList<>();
        List<Object> want = new ArrayList<>();
        for (Vectors.Case one : suite.cases()) {
            String expression = (String) one.input().get("expression");
            Feel.Read read = read(one);
            assertEquals(null, refused(read), one.id());
            List<Map<String, Object>> contexts = List.of(Map.of());
            for (Map.Entry<String, Object> name : object(one.input().get("over")).entrySet()) {
                List<Map<String, Object>> longer = new ArrayList<>();
                for (Map<String, Object> context : contexts) {
                    for (Object value : (List<?>) values.get((String) name.getValue())) {
                        Map<String, Object> next = new LinkedHashMap<>(context);
                        next.put(name.getKey(), value);
                        longer.add(next);
                    }
                }
                contexts = longer;
            }
            List<?> results = (List<?>) one.expect().get("value");
            assertEquals(contexts.size(), results.size(), one.id());
            for (int place = 0; place < contexts.size(); place++) {
                if (all || sample.contains(Map.of("case", one.id(), "place", place))) {
                    compiled.ask(compiled.add(expression + " " + one.input().get("fields"), read.node()), contexts.get(place));
                    where.add("feel-product/" + one.id() + " at " + place);
                    expressions.add(expression);
                    want.add(results.get(place));
                }
            }
        }
        assertEquals(all ? suite.cases().stream().mapToInt(one -> ((List<?>) one.expect().get("value")).size()).sum() : sample.size(),
                want.size());
        List<?> answers = compiled.answers(true);
        List<String> failures = new ArrayList<>();
        for (int i = 0; i < want.size(); i++) {
            Vectors.differs(failures, where.get(i), shown(expressions.get(i), answers.get(i)), want.get(i));
        }
        Vectors.report("feel-product", failures, want.size());
    }

    // blueprint-test: V.feel-product-sample
    @Test
    void feelProductSample() {
        feelProduct(false);
    }

    // blueprint-test: V.feel-product
    @Tag("full")
    @Test
    void feelProductInFull() {
        feelProduct(true);
    }

    // blueprint-test: V.mapping
    @Test
    void mapping() {
        Vectors.Suite suite = load("mapping");
        Map<String, FeelType> fields = FeelScope.of(object(suite.data().get("fields")));
        Compiled compiled = new Compiled();
        Map<String, Object> results = new LinkedHashMap<>();
        Map<String, Map<String, Integer>> places = new LinkedHashMap<>();
        for (Vectors.Case one : suite.cases()) {
            Map<String, FeelNode> mapping;
            try {
                mapping = Mapping.parse((String) one.input().get("mapping"));
            } catch (FeelException syntax) {
                results.put(one.id(), Map.of("error", "MAPPING_SYNTAX"));
                continue;
            }
            List<String> errors = Feel.checkMapping(mapping, fields, Map.of());
            if (!errors.isEmpty()) {
                results.put(one.id(), Map.of("error", errorClass(errors.getFirst())));
                continue;
            }
            Map<String, Integer> entries = new LinkedHashMap<>();
            mapping.forEach((key, node) -> {
                entries.put(key, compiled.asked.size());
                compiled.ask(compiled.add(String.valueOf(node), node), one.input().get("event"));
            });
            places.put(one.id(), entries);
        }
        List<?> answers = compiled.answers(false);
        places.forEach((id, entries) -> {
            List<Object> pairs = new ArrayList<>();
            entries.forEach((key, place) -> pairs.add(java.util.Arrays.asList(key, answers.get(place))));
            results.put(id, value(pairs));
        });
        check(suite, one -> results.get(one.id()));
    }

    // ---- pure functions of the app ------------------------------------------------------------------------

    /** The body sees {@code i}, the input of one case, and gives its value. */
    private static void pure(String name, String body) {
        Vectors.Suite suite = load(name);
        for (boolean postgres : TARGETS) {
            checkAll(suite, library(postgres).ask(Map.of(), Map.of("cases", inputs(suite)), """
                    java.util.function.Function<Map<String, Object>, Object> f = i -> {
                        %s
                    };
                    List<Object> out = new ArrayList<>();
                    for (Object one : (List<?>) input.get("cases")) {
                        Map<String, Object> answer = new HashMap<>();
                        try {
                            answer.put("value", f.apply((Map<String, Object>) one));
                        } catch (RuntimeException thrown) {
                            answer.put("thrown", String.valueOf(thrown));
                        }
                        out.add(answer);
                    }
                    return out;""".formatted(body)));
        }
    }

    // blueprint-test: V.causation-id
    @Test
    void causationId() {
        pure("causation-id", """
                return Reaction.causationId((String) i.get("reactor"), (String) i.get("eventId"), ((Number) i.get("index")).intValue());""");
    }

    // blueprint-test: V.minted-id-v5
    @Test
    void mintedId() {
        pure("minted-id-v5", "return Reaction.mintedId((String) i.get(\"causation\"));");
    }

    // blueprint-test: V.delay
    @Test
    void delay() {
        pure("delay", "return Failure.delay(((Number) i.get(\"n\")).longValue());");
    }

    // blueprint-test: V.sort-copy
    @Test
    void sortCopy() {
        pure("sort-copy", "return Text.sortCopy((String) i.get(\"text\"));");
    }

    // blueprint-test: V.words
    @Test
    void words() {
        pure("words", "return Text.words((String) i.get(\"text\"));");
    }

    // blueprint-test: V.stem
    @Test
    void stem() {
        pure("stem", "return Text.stem((String) i.get(\"word\"));");
    }

    // blueprint-test: V.osa-distance
    @Test
    void osaDistance() {
        pure("osa-distance", """
                int distance = Text.osaDistance((String) i.get("a"), (String) i.get("b"));
                return distance > ((Number) i.get("max")).intValue() ? null : distance;""");
    }

    // blueprint-test: V.distance-m
    @Test
    void distanceM() {
        pure("distance-m", """
                return Text.distanceM(((Number) i.get("lat1")).doubleValue(), ((Number) i.get("lng1")).doubleValue(),
                        ((Number) i.get("lat2")).doubleValue(), ((Number) i.get("lng2")).doubleValue());""");
    }

    // blueprint-test: V.window
    @Test
    void window() {
        pure("window", """
                Number start = (Number) i.get("start");
                Subscription.Window window = new Subscription.Window(start == null ? null : start.longValue(), null, new Failure.Attempts());
                List<Object> out = new ArrayList<>();
                for (Object one : (List<?>) i.get("steps")) {
                    Map<String, Object> step = (Map<String, Object>) one;
                    if (step.get("admit") instanceof Number position) {
                        window.admit(position.longValue(), new Cursor.Last(String.valueOf(position), "h"), 1);
                    } else {
                        window.done(((Number) step.get("done")).longValue());
                    }
                    out.add(window.savable());
                }
                return out;""");
    }

    // blueprint-test: V.safe-id
    @Test
    void safeId() {
        Vectors.Suite suite = load("safe-id");
        for (boolean postgres : TARGETS) {
            checkAll(suite, library(postgres).ask(Map.of(), Map.of("cases", inputs(suite)), """
                    List<Object> out = new ArrayList<>();
                    for (Object one : (List<?>) input.get("cases")) {
                        try {
                            Write.assertSafeId(((Map<String, Object>) one).get("id"));
                            out.add(Map.of("value", true));
                        } catch (Write.InvalidIdException refused) {
                            out.add(Map.of("error", "INVALID_ID"));
                        }
                    }
                    return out;"""));
        }
    }

    // blueprint-test: V.signature
    @Test
    void signature() {
        Vectors.Suite suite = load("signature");
        for (boolean postgres : TARGETS) {
            checkAll(suite, GeneratedApp.of("external-systems", postgres).ask(Map.of(), Map.of("cases", inputs(suite)), """
                    List<Object> out = new ArrayList<>();
                    for (Object one : (List<?>) input.get("cases")) {
                        Map<String, Object> i = (Map<String, Object>) one;
                        out.add(Map.of("value", External.signatureMatches((String) i.get("kind"), (String) i.get("secret"),
                                (String) i.get("header"), ((String) i.get("body")).getBytes(java.nio.charset.StandardCharsets.UTF_8))));
                    }
                    return out;"""));
        }
    }

    // blueprint-test: V.lifecycle
    @Test
    void lifecycle() {
        check(load("lifecycle"), one -> {
            try {
                return value(Lifecycle.fromName((String) one.input().get("name"), (String) one.input().get("annotation")).name().toLowerCase());
            } catch (IllegalArgumentException refused) {
                return Map.of("error", "LIFECYCLE");
            }
        });
    }
}
