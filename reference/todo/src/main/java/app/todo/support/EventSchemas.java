package app.todo.support;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The data schema of every event and command type: a payload that breaks it is neither stored nor applied. */
public final class EventSchemas {

    /** One property: its key, JSON type (null for none), whether it must be there, and what an object or array holds. */
    record F(String name, String type, boolean required, List<F> nested, F element) {}

    /** One thing wrong with a payload, by its path from the root. */
    public record Issue(List<Object> path, String message) {}

    /** The payload breaks its event type's schema; no retry changes a stored event. */
    public static final class Mismatch extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final transient List<Object> path;

        Mismatch(String type, Issue issue) {
            super(type + ": " + (issue.path().isEmpty() ? "the payload" : text(issue.path())) + " " + issue.message());
            this.path = issue.path();
        }

        public List<Object> path() {
            return path;
        }
    }

    /** A command input that breaks its schema: answered 400 INVALID_INPUT, refused inside the routed command. */
    public static final class InvalidInput extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final transient List<Issue> issues;

        InvalidInput(String message) {
            this(message, List.of());
        }

        InvalidInput(String message, List<Issue> issues) {
            super(message);
            this.issues = issues;
        }

        /** The fields at fault in the order of the schema; empty when no field is. */
        public List<Issue> issues() {
            return issues;
        }
    }

    private static final Map<String, List<F>> SCHEMAS = Map.ofEntries(
            Map.entry("todo.task.task-added", List.of(new F("id", "string", true, List.of(), null), new F("title", "string", true, List.of(), null))),
            Map.entry("todo.task.task-renamed", List.of(new F("id", "string", true, List.of(), null), new F("title", "string", true, List.of(), null))),
            Map.entry("todo.task.task-completion-changed", List.of(new F("id", "string", true, List.of(), null), new F("completed", "boolean", true, List.of(), null))),
            Map.entry("todo.task.task-deleted", List.of(new F("id", "string", true, List.of(), null), new F("title", "string", true, List.of(), null))));

    private static final Map<String, List<F>> INPUTS = Map.ofEntries(
            Map.entry("todo.task.add-task", List.of(new F("title", "string", true, List.of(), null))),
            Map.entry("todo.task.rename-task", List.of(new F("id", null, true, List.of(), null), new F("title", "string", true, List.of(), null))),
            Map.entry("todo.task.set-completion", List.of(new F("id", null, true, List.of(), null), new F("completed", "boolean", true, List.of(), null))),
            Map.entry("todo.task.delete-task", List.of(new F("id", null, true, List.of(), null))));

    /** What a command from outside must hold beyond its types: the value words of its schema, and the fields that take any value. */
    private record Door(Map<String, Object> rule, List<String> open) {

        @SuppressWarnings("unchecked")
        Door(String rule, List<String> open) {
            this(tools.jackson.databind.json.JsonMapper.shared().readValue(rule, Map.class), open);
        }
    }

    private static final Map<String, Door> DOORS = Map.ofEntries(
            Map.entry("todo.task.add-task", new Door("{\"properties\": {\"title\": {\"type\": \"string\"}}}", List.of())),
            Map.entry("todo.task.rename-task", new Door("{\"properties\": {\"title\": {\"type\": \"string\"}}}", List.of())),
            Map.entry("todo.task.set-completion", new Door("{\"properties\": {\"completed\": {\"type\": \"boolean\"}}}", List.of())));

    private EventSchemas() {}

    /** Throws {@link Mismatch} when the payload does not fit the schema of its type; unknown types pass. */
    public static void check(String type, Object payload) {
        List<F> fields = SCHEMAS.get(type);
        if (fields != null) {
            List<Issue> issues = issues(fields, payload, List.of());
            if (!issues.isEmpty()) {
                throw new Mismatch(type, issues.getFirst());
            }
        }
    }

    /** The data of a command, checked against its schema; from outside its values are judged too and its date-times turned into UTC. */
    public static Map<String, Object> input(String type, Object data) {
        Object plain = Numbers.plain(data instanceof Write.Outside outside ? outside.data() : data);
        List<Issue> issues = issues(INPUTS.getOrDefault(type, List.of()), plain, List.of("data"));
        refuse(type, issues);
        Door door = data instanceof Write.Outside ? DOORS.get(type) : null;
        if (door != null) {
            List<Values.Issue> broken = new ArrayList<>();
            for (String name : door.open()) {
                String unkept = Values.unkept(((Map<?, ?>) plain).get(name));
                if (unkept != null) {
                    broken.add(new Values.Issue(List.of("data", name), unkept));
                }
            }
            plain = Values.judge(door.rule(), plain, List.of("data"), broken);
            refuse(type, broken.stream().map(issue -> new Issue(issue.path(), issue.message())).toList());
        }
        Map<String, Object> given = new LinkedHashMap<>();
        ((Map<?, ?>) plain).forEach((key, value) -> given.put(String.valueOf(key), value));
        return given;
    }

    private static void refuse(String type, List<Issue> issues) {
        if (!issues.isEmpty()) {
            throw new InvalidInput(type + ": " + issues.stream().map(issue -> text(issue.path()) + " " + issue.message())
                    .collect(java.util.stream.Collectors.joining(", ")), issues);
        }
    }

    /** What a mapping gives a command: null for an optional field with a type means "not stated". */
    public static Map<String, Object> mapped(String type, Map<String, Object> data) {
        for (F field : INPUTS.getOrDefault(type, List.of())) {
            if (!field.required() && field.type() != null && data.get(field.name()) == null) {
                data.remove(field.name());
            }
        }
        return data;
    }

    /** A payload an earlier release stored, which wrote null for every optional field that was not stated. */
    public static Map<String, Object> stated(String type, Map<String, Object> payload) {
        List<F> fields = SCHEMAS.getOrDefault(type, List.of());
        if (fields.stream().noneMatch(field -> unstated(field, payload))) {
            return payload;
        }
        Map<String, Object> stated = new LinkedHashMap<>(payload);
        fields.stream().filter(field -> unstated(field, payload)).forEach(field -> stated.remove(field.name()));
        return stated;
    }

    private static boolean unstated(F field, Map<String, Object> payload) {
        return !field.required() && field.type() != null && payload.containsKey(field.name()) && payload.get(field.name()) == null;
    }

    private static List<Issue> issues(List<F> fields, Object payload, List<Object> root) {
        List<Issue> found = new ArrayList<>();
        if (payload instanceof Map<?, ?> object) {
            object(root, fields, object, found);
        } else {
            found.add(new Issue(root, "must be object, is " + kind(payload)));
        }
        return found;
    }

    private static void object(List<Object> path, List<F> fields, Map<?, ?> object, List<Issue> found) {
        for (F field : fields) {
            List<Object> at = at(path, field.name());
            if (object.containsKey(field.name())) {
                value(at, field, object.get(field.name()), found);
            } else if (field.required()) {
                found.add(new Issue(at, "is required"));
            }
        }
    }

    private static void value(List<Object> at, F field, Object value, List<Issue> found) {
        if (field.type() == null) {
            return;
        }
        boolean fits = switch (field.type()) {
            case "string" -> value instanceof String;
            case "boolean" -> value instanceof Boolean;
            case "integer" -> integral(value);
            case "number" -> value instanceof Number;
            case "object" -> value instanceof Map<?, ?>;
            case "array" -> value instanceof List<?>;
            default -> true;
        };
        if (!fits) {
            found.add(new Issue(at, "must be " + field.type() + ", is " + kind(value)));
            return;
        }
        if (value instanceof Map<?, ?> nested) {
            object(at, field.nested(), nested, found);
        }
        if (value instanceof List<?> items && field.element() != null) {
            for (int i = 0; i < items.size(); i++) {
                value(at(at, i), field.element(), items.get(i), found);
            }
        }
    }

    private static List<Object> at(List<Object> path, Object step) {
        List<Object> at = new ArrayList<>(path);
        at.add(step);
        return List.copyOf(at);
    }

    private static String text(List<Object> path) {
        StringBuilder out = new StringBuilder();
        for (Object step : path) {
            out.append(step instanceof Integer ? "[" + step + "]" : (out.isEmpty() ? "" : ".") + step);
        }
        return out.toString();
    }

    private static String kind(Object value) {
        return switch (value) {
            case null -> "null";
            case String ignored -> "string";
            case Boolean ignored -> "boolean";
            case Number ignored -> "number";
            case Map<?, ?> ignored -> "object";
            case List<?> ignored -> "array";
            default -> value.getClass().getSimpleName();
        };
    }

    private static boolean integral(Object value) {
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof BigInteger) {
            return true;
        }
        if (value instanceof Double number) {
            return !number.isInfinite() && number == Math.rint(number);
        }
        return value instanceof BigDecimal decimal && decimal.stripTrailingZeros().scale() <= 0;
    }
}
