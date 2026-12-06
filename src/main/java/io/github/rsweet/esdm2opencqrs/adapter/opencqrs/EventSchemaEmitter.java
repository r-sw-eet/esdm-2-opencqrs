package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.BoundedContext;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Model;
import java.util.ArrayList;
import java.util.List;

/** Emits {@code support/EventSchemas}: each event type's data schema, checked on every stored payload a subscription takes. */
final class EventSchemaEmitter {

    private EventSchemaEmitter() {}

    static void emit(GeneratedProject project, Model model, String basePackage) {
        List<String> entries = new ArrayList<>();
        List<String> inputs = new ArrayList<>();
        for (BoundedContext context : model.boundedContexts()) {
            for (Aggregate aggregate : context.aggregates()) {
                for (Event event : aggregate.events()) {
                    List<Field> fields = event.data() == null ? List.of() : event.data().fields();
                    entries.add("            Map.entry(" + Q.string(event.type()) + ", " + list(fields) + ")");
                }
                // A command's input is checked against its data schema inside the routed command.
                for (Command command : aggregate.commands()) {
                    List<Field> fields = command.data() == null ? List.of() : command.data().fields();
                    inputs.add("            Map.entry(" + Q.string(OpenCqrsAdapter.commandType(command)) + ", " + list(fields) + ")");
                }
            }
        }
        project.add(Naming.sourcePath(basePackage + ".support", "EventSchemas"),
                Runtime.source("EventSchemas", basePackage).replace("{{schemas}}", String.join(",\n", entries))
                        .replace("{{inputs}}", String.join(",\n", inputs)));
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
        return "new F(" + Q.string(name) + ", " + Q.string(String.valueOf(field.jsonType())) + ", " + field.required()
                + ", " + nested + ", " + element + ")";
    }
}
