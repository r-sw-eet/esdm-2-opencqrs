package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.BoundedContext;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.plan.ValueRules;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Emits {@code support/EventSchemas}: each event type's data schema, checked on every stored payload a subscription takes. */
final class EventSchemaEmitter {

    private EventSchemaEmitter() {}

    static void emit(GeneratedProject project, Model model, String basePackage) {
        List<String> entries = new ArrayList<>();
        List<String> inputs = new ArrayList<>();
        List<String> doors = new ArrayList<>();
        for (BoundedContext context : model.boundedContexts()) {
            for (Aggregate aggregate : context.aggregates()) {
                for (Event event : aggregate.events()) {
                    List<Field> fields = event.data() == null ? List.of() : event.data().fields();
                    entries.add("            Map.entry(" + Q.string(event.type()) + ", " + list(fields) + ")");
                }
                // Of the identity only its presence is checked: which value fits is the rule of the create or mutate.
                for (Command command : aggregate.commands()) {
                    List<Field> fields = command.data() == null ? List.of() : command.data().fields().stream()
                            .map(f -> OpenCqrsAdapter.isIdentity(aggregate, f)
                                    ? new Field(f.name(), "mixed", f.required(), null, false, true) : f)
                            .toList();
                    // What a field is given when it is left out is not asked of the sender.
                    List<Field> asked = fields.stream()
                            .map(f -> new Field(f.name(), f.jsonType(), f.required() && !f.hasDefault(), f.defaultValue(), f.hasDefault(), f.identity(), f.nested(), f.element(), f.schema()))
                            .toList();
                    inputs.add("            Map.entry(" + Q.string(OpenCqrsAdapter.commandType(command)) + ", " + list(asked) + ")");
                    doors(doors, aggregate, command);
                }
            }
        }
        project.add(Naming.sourcePath(basePackage + ".support", "EventSchemas"),
                Runtime.source("EventSchemas", basePackage).replace("{{schemas}}", String.join(",\n", entries))
                        .replace("{{inputs}}", String.join(",\n", inputs)).replace("{{doors}}", String.join(",\n", doors)));
    }

    /** The value words of a command's fields, and the fields that take any value (R10-3, R9-12); the identity has a rule of its own. */
    private static void doors(List<String> doors, Aggregate aggregate, Command command) {
        Map<String, Object> rules = new LinkedHashMap<>();
        List<String> open = new ArrayList<>();
        ValueRules.of(aggregate, command).forEach((name, rule) -> rules.put(Naming.memberName(name), rule));
        for (Field field : command.data().fields()) {
            if (OpenCqrsAdapter.isIdentity(aggregate, field)) {
                continue;
            }
            if (open(field)) {
                open.add(Naming.memberName(field.name()));
            }
        }
        if (!rules.isEmpty() || !open.isEmpty()) {
            doors.add("            Map.entry(" + Q.string(OpenCqrsAdapter.commandType(command)) + ", new Door("
                    + Q.string(Json.line(Map.of("properties", rules))) + ", List.of("
                    + open.stream().map(Q::string).collect(java.util.stream.Collectors.joining(", ")) + ")))");
        }
    }

    private static boolean open(Field field) {
        return field.isCollection() ? field.element() == null || open(field.element())
                : !List.of("string", "boolean", "integer", "number").contains(field.jsonType());
    }

    private static String list(List<Field> fields) {
        List<String> out = new ArrayList<>();
        for (Field field : fields) {
            out.add(field(field, Naming.memberName(field.name())));
        }
        return "List.of(" + String.join(", ", out) + ")";
    }

    private static String field(Field field, String name) {
        String nested = field.nested() == null || field.nested().isEmpty() ? "List.of()" : list(field.nested());
        String element = field.element() == null ? "null" : field(field.element(), "");
        return "new F(" + Q.string(name) + ", " + (JavaTypes.untyped(field.jsonType()) ? "null" : Q.string(field.jsonType())) + ", " + field.required()
                + ", " + nested + ", " + element + ")";
    }
}
