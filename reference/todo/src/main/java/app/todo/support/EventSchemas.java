package app.todo.support;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/**
 * Every event type's data schema from the model. A subscription checks each stored payload of a type it
 * handles before decoding it, so a payload that breaks its schema is a counted failure, never applied.
 */
public final class EventSchemas {

    /** One property: its payload key, JSON type, whether it must be there, and what an object or array holds. */
    record F(String name, String type, boolean required, List<F> nested, F element) {}

    /** The payload breaks its event type's schema; no retry changes a stored event. */
    public static final class Mismatch extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public Mismatch(String message) {
            super(message);
        }
    }

    /** A command input that breaks its schema: answered 400 INVALID_INPUT, refused inside the routed command. */
    public static final class InvalidInput extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public InvalidInput(String message) {
            super(message);
        }
    }

    // Fields of the input the schema does not name are left out, as a JSON schema object without them reads.
    private static final tools.jackson.databind.json.JsonMapper INPUT = tools.jackson.databind.json.JsonMapper.builder()
            .disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    private static final Map<String, List<F>> SCHEMAS = Map.ofEntries(
            Map.entry("todo.task.task-added", List.of(new F("id", "string", true, List.of(), null), new F("title", "string", true, List.of(), null))),
            Map.entry("todo.task.task-renamed", List.of(new F("id", "string", true, List.of(), null), new F("title", "string", true, List.of(), null))),
            Map.entry("todo.task.task-completion-changed", List.of(new F("id", "string", true, List.of(), null), new F("completed", "boolean", true, List.of(), null))),
            Map.entry("todo.task.task-deleted", List.of(new F("id", "string", true, List.of(), null), new F("title", "string", true, List.of(), null))));

    private static final Map<String, List<F>> INPUTS = Map.ofEntries(
            Map.entry("todo.task.add-task", List.of(new F("title", "string", true, List.of(), null))),
            Map.entry("todo.task.rename-task", List.of(new F("id", "string", true, List.of(), null), new F("title", "string", true, List.of(), null))),
            Map.entry("todo.task.set-completion", List.of(new F("id", "string", true, List.of(), null), new F("completed", "boolean", true, List.of(), null))),
            Map.entry("todo.task.delete-task", List.of(new F("id", "string", true, List.of(), null))));

    private EventSchemas() {}

    /** Throws {@link Mismatch} when the payload does not fit the schema of its type; unknown types pass. */
    public static void check(String type, Object payload) {
        List<F> fields = SCHEMAS.get(type);
        if (fields == null) {
            return;
        }
        if (!(payload instanceof Map<?, ?> object)) {
            throw new Mismatch(type + ": the payload is not an object");
        }
        object(type, "", fields, object);
    }

    /** A command's HTTP input, checked against the command's data schema, as the controller's input record. */
    public static <T> T input(String type, Object body, Class<T> as) {
        List<F> fields = INPUTS.get(type);
        try {
            if (!(body instanceof Map<?, ?> object)) {
                throw new Mismatch(type + ": the input is not an object");
            }
            object(type, "", fields == null ? List.of() : fields, object);
        } catch (Mismatch refused) {
            throw new InvalidInput(refused.getMessage());
        }
        return INPUT.convertValue(body, as);
    }

    private static void object(String type, String path, List<F> fields, Map<?, ?> object) {
        for (F field : fields) {
            String at = path + field.name();
            Object value = object.get(field.name());
            if (value == null) {
                if (field.required()) {
                    throw new Mismatch(type + ": " + at + " is required");
                }
                continue;
            }
            value(type, at, field, value);
        }
    }

    private static void value(String type, String at, F field, Object value) {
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
            throw new Mismatch(type + ": " + at + " must be " + field.type() + ", is " + value.getClass().getSimpleName());
        }
        if (value instanceof Map<?, ?> nested && !field.nested().isEmpty()) {
            object(type, at + ".", field.nested(), nested);
        }
        if (value instanceof List<?> items && field.element() != null) {
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i) != null) {
                    value(type, at + "[" + i + "]", field.element(), items.get(i));
                }
            }
        }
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
