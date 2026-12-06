package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Boundary;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.Query;
import java.util.ArrayList;
import java.util.List;

/**
 * Proposal 0007: a dynamic consistency boundary becomes a check every handler runs before it
 * publishes an event the boundary consults. The check reads the instance's events from the store,
 * adds the new ones and evaluates the invariants; a broken one refuses the write with 409.
 *
 * <p>The append carries a guard the store judges: it fails when an event of the instance arrived
 * after the read, so the check holds across processes (0007 section 5).
 */
final class BoundaryEmitter {

    private BoundaryEmitter() {}

    /** One {@code event.<field> = <key>} comparison of a criteria. */
    record KeyComparison(String field, String key) {}

    static List<KeyComparison> comparisons(FeelNode criteria, Boundary boundary) {
        List<KeyComparison> out = new ArrayList<>();
        collect(criteria, boundary, out);
        return out;
    }

    private static void collect(FeelNode node, Boundary boundary, List<KeyComparison> out) {
        if (node instanceof FeelNode.Binary binary && binary.operator().equals("=")) {
            KeyComparison comparison = comparison(binary.left(), binary.right(), boundary);
            if (comparison == null) {
                comparison = comparison(binary.right(), binary.left(), boundary);
            }
            if (comparison != null) {
                out.add(comparison);
            }
            return;
        }
        FeelDyn.children(node).forEach(child -> collect(child, boundary, out));
    }

    private static KeyComparison comparison(FeelNode side, FeelNode other, Boundary boundary) {
        if (side instanceof FeelNode.Path path
                && path.target() instanceof FeelNode.Id root
                && root.name().equals("event")
                && other instanceof FeelNode.Id key
                && boundary.keys().stream().anyMatch(k -> k.name().equals(key.name()))) {
            return new KeyComparison(path.property(), key.name());
        }
        return null;
    }

    static void emit(GeneratedProject project, Model model, String basePackage, String guard) {
        List<Boundary> boundaries = model.boundaries().stream().filter(Boundary::feel).toList();
        if (boundaries.isEmpty()) {
            return;
        }
        OpenCqrsAdapter.emitRuntime(project, basePackage, "Dyn");
        String pkg = basePackage + ".support";

        List<String> lines = new ArrayList<>();
        lines.add("package " + pkg + ";");
        lines.add("");
        lines.add("import com.opencqrs.esdb.client.Precondition;");
        lines.add("import java.util.ArrayList;");
        lines.add("import java.util.LinkedHashMap;");
        lines.add("import java.util.LinkedHashSet;");
        lines.add("import java.util.List;");
        lines.add("import java.util.Map;");
        lines.add("import java.util.Set;");
        lines.add("");
        lines.add("/**");
        lines.add(" * The dynamic consistency boundaries of the model (proposal 0007): the planner finds the instances new");
        lines.add(" * events touch, the check reads each from the store and judges its invariants, and the guard makes the");
        lines.add(" * store refuse the append when an event of the instance arrived after that read.");
        lines.add(" */");
        lines.add("public final class Boundaries {");
        lines.add("");
        lines.add("    /** One stored or new event: where it belongs, its name and its payload. */");
        lines.add("    public record Item(String context, String aggregate, String name, Map<String, Object> data) {");
        lines.add("");
        lines.add("        boolean is(String context, String aggregate, String name) {");
        lines.add("            return this.context.equals(context) && this.aggregate.equals(aggregate) && this.name.equals(name);");
        lines.add("        }");
        lines.add("");
        lines.add("        /** The shape a rule sees: {@code { type, data }}. */");
        lines.add("        Map<String, Object> feel() {");
        lines.add("            Map<String, Object> item = new LinkedHashMap<>();");
        lines.add("            item.put(\"type\", name);");
        lines.add("            item.put(\"data\", data);");
        lines.add("            return item;");
        lines.add("        }");
        lines.add("    }");
        lines.add("");
        lines.add("    /** One instance of a boundary: its keys and the selector of its events in the store. */");
        lines.add("    public record Instance(String boundary, Map<String, Object> keys, List<Store.Clause> clauses) {}");
        lines.add("");
        lines.add("    /** Store event type -&gt; { context, aggregate, name } of every event a boundary consults. */");
        lines.add("    static final Map<String, String[]> TYPES = new LinkedHashMap<>();");
        lines.add("");
        lines.add("    static {");
        for (Boundary boundary : boundaries) {
            for (Boundary.Consult consult : boundary.consults()) {
                lines.add("        TYPES.put(" + Q.string(consultedEvent(model, boundary, consult).type()) + ", new String[] {"
                        + Q.string(consult.boundedContext()) + ", " + Q.string(consult.aggregate()) + ", "
                        + Q.string(consult.event()) + "});");
            }
        }
        lines.add("    }");
        lines.add("");
        lines.add("    private static volatile Store store;");
        lines.add("");
        lines.add("    private Boundaries() {}");
        lines.add("");
        lines.add("    /** The event store the checks read; unset in an in-memory test, where no boundary is checked. */");
        lines.add("    public static void register(Store eventStore) {");
        lines.add("        store = eventStore;");
        lines.add("    }");
        lines.add("");
        lines.add("    public static Item item(String context, String aggregate, String name, Object... fields) {");
        lines.add("        Map<String, Object> data = new LinkedHashMap<>();");
        lines.add("        for (int i = 0; i + 1 < fields.length; i += 2) {");
        lines.add("            data.put(String.valueOf(fields[i]), fields[i + 1]);");
        lines.add("        }");
        lines.add("        return new Item(context, aggregate, name, data);");
        lines.add("    }");
        lines.add("");
        lines.add("    @SuppressWarnings(\"unchecked\")");
        lines.add("    static Item stored(Subscription.Event event) {");
        lines.add("        String[] where = TYPES.get(event.type());");
        lines.add("        if (where == null || event.data() == null || !(event.data().get(\"payload\") instanceof Map<?, ?> payload)) {");
        lines.add("            return null;");
        lines.add("        }");
        lines.add("        return new Item(where[0], where[1], where[2], (Map<String, Object>) payload);");
        lines.add("    }");
        lines.add("");
        lines.add("    /** 0007 section 4: the instances the new events touch, each once. */");
        lines.add("    public static List<Instance> plan(List<Item> appended) {");
        lines.add("        List<Instance> instances = new ArrayList<>();");
        for (Boundary boundary : boundaries) {
            lines.add("        " + method(boundary) + "Plan(appended, instances);");
        }
        lines.add("        return instances;");
        lines.add("    }");
        lines.add("");
        lines.add("    /**");
        lines.add("     * Judges every touched instance on what the store holds now plus the new events, and returns the");
        lines.add("     * guards the append carries: no event of an instance may arrive between this read and the append.");
        lines.add("     */");
        lines.add("    public static List<Precondition> check(String command, List<Item> appended) {");
        lines.add("        Store eventStore = store;");
        lines.add("        if (eventStore == null) {");
        lines.add("            return List.of();");
        lines.add("        }");
        lines.add("        List<Precondition> guards = new ArrayList<>();");
        lines.add("        for (Instance instance : plan(appended)) {");
        lines.add("            List<Subscription.Event> read = eventStore.query(instance.clauses());");
        lines.add("            Long position = read.isEmpty() ? null : read.getLast().position();");
        lines.add("            List<Item> stored = new ArrayList<>();");
        lines.add("            for (Subscription.Event event : read) {");
        lines.add("                Item item = stored(event);");
        lines.add("                if (item != null) {");
        lines.add("                    stored.add(item);");
        lines.add("                }");
        lines.add("            }");
        lines.add("            String broken = judge(instance, stored, appended);");
        lines.add("            if (broken != null) {");
        lines.add("                throw refuse(command, instance.boundary(), broken);");
        lines.add("            }");
        lines.add("            guards.add(BoundaryGuard.guard(position, instance.clauses()));");
        lines.add("        }");
        lines.add("        return guards;");
        lines.add("    }");
        lines.add("");
        lines.add("    /** 0007 section 6: a broken invariant, or a write that lost every race on the boundary. */");
        lines.add("    public static RuntimeException refuse(String command, String boundary, String invariant) {");
        lines.add("        return invariant == null");
        lines.add("                ? Errors.concurrentWrite(command, boundary, null)");
        lines.add("                : invariantViolation(command, boundary, invariant);");
        lines.add("    }");
        lines.add("");
        lines.add("    /** The error of a broken invariant: a 409 that never carries a key's value. */");
        lines.add("    public static RuntimeException invariantViolation(String command, String boundary, String invariant) {");
        lines.add("        return new BoundaryViolationException(command, boundary, invariant);");
        lines.add("    }");
        lines.add("");
        lines.add("    // The first invariant the instance breaks, or null.");
        lines.add("    static String judge(Instance instance, List<Item> stored, List<Item> appended) {");
        lines.add("        return switch (instance.boundary()) {");
        for (Boundary boundary : boundaries) {
            lines.add("            case " + Q.string(boundary.name()) + " -> " + method(boundary)
                    + "(instance.keys(), stored, appended);");
        }
        lines.add("            default -> null;");
        lines.add("        };");
        lines.add("    }");
        lines.add("");
        lines.add("    private static Map<String, Object> single(String key, Object value) {");
        lines.add("        Map<String, Object> k = new LinkedHashMap<>();");
        lines.add("        k.put(key, value);");
        lines.add("        return k;");
        lines.add("    }");
        lines.add("");

        for (Boundary boundary : boundaries) {
            emitBoundary(lines, model, boundary, basePackage);
        }
        lines.add("}");
        project.add(Naming.sourcePath(pkg, "Boundaries"), String.join("\n", lines) + "\n");

        project.add(Naming.sourcePath(pkg, "BoundaryViolationException"), """
                package {{pkg}}.support;

                /** A write that breaks a boundary's invariant (proposal 0007 section 6). */
                public class BoundaryViolationException extends RuntimeException {
                    private static final long serialVersionUID = 1L;

                    private final String command;
                    private final String boundary;
                    private final String invariant;

                    public BoundaryViolationException(String command, String boundary, String invariant) {
                        super(command + " breaks " + invariant + " of " + boundary);
                        this.command = command;
                        this.boundary = boundary;
                        this.invariant = invariant;
                    }

                    public String command() {
                        return command;
                    }

                    public String boundary() {
                        return boundary;
                    }

                    public String invariant() {
                        return invariant;
                    }
                }
                """.replace("{{pkg}}", basePackage));

        project.add(Naming.sourcePath(basePackage + ".config", "BoundaryExceptionHandler"), """
                package {{pkg}}.config;

                import {{pkg}}.support.ApiError;
                import {{pkg}}.support.BoundaryViolationException;
                import java.util.LinkedHashMap;
                import java.util.Map;
                import org.springframework.core.Ordered;
                import org.springframework.core.annotation.Order;
                import org.springframework.http.HttpStatus;
                import org.springframework.http.ResponseEntity;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.RestControllerAdvice;

                /** A refused boundary is a 409 that never carries a key's value (0007 section 6). */
                @RestControllerAdvice
                @Order(Ordered.HIGHEST_PRECEDENCE)
                public class BoundaryExceptionHandler {

                    @ExceptionHandler(BoundaryViolationException.class)
                    public ResponseEntity<ApiError> onViolation(BoundaryViolationException exception) {
                        Map<String, Object> details = new LinkedHashMap<>();
                        details.put("errorCode", "INVARIANT_VIOLATION");
                        details.put("command", exception.command());
                        details.put("boundary", exception.boundary());
                        details.put("invariant", exception.invariant());
                        return ResponseEntity.status(HttpStatus.CONFLICT)
                                .body(new ApiError("CONFLICT", exception.getMessage(), details));
                    }
                }
                """.replace("{{pkg}}", basePackage));

        project.add(Naming.sourcePath(pkg, "BoundaryGuard"), guard.replace("{{pkg}}", basePackage));
        project.add(Naming.sourcePath(basePackage + ".config", "BoundaryConfiguration"), """
                package {{pkg}}.config;

                import {{pkg}}.support.Boundaries;
                import {{pkg}}.support.Store;
                import org.springframework.context.annotation.Configuration;

                /** Hands the boundary checks the event store they read the instances from. */
                @Configuration
                public class BoundaryConfiguration {

                    public BoundaryConfiguration(Store store) {
                        Boundaries.register(store);
                    }
                }
                """.replace("{{pkg}}", basePackage));
    }

    static Event consultedEvent(Model model, Boundary boundary, Boundary.Consult consult) {
        Aggregate aggregate = model.aggregate(consult.boundedContext(), consult.aggregate());
        Event event = aggregate == null ? null : aggregate.event(consult.event());
        if (event == null) {
            throw new IllegalStateException("boundary " + boundary.name() + " consults an unknown event " + consult.event());
        }
        return event;
    }

    static String method(Boundary boundary) {
        return "check" + Naming.typeName(boundary.name());
    }

    private static void emitBoundary(List<String> lines, Model model, Boundary boundary, String basePackage) {
        String name = method(boundary);
        lines.add("    /** " + boundary.name() + ": the instances the new events touch. */");
        lines.add("    private static void " + name + "Plan(List<Item> appended, List<Instance> instances) {");
        lines.add("        Set<Map<String, Object>> touched = new LinkedHashSet<>();");
        lines.add("        for (Item e : appended) {");
        for (Boundary.Consult consult : boundary.consults()) {
            List<KeyComparison> comparisons = comparisons(Feel.parse(consult.criteria()), boundary);
            lines.add("            if (e.is(" + Q.string(consult.boundedContext()) + ", " + Q.string(consult.aggregate()) + ", "
                    + Q.string(consult.event()) + ")) {");
            if (boundary.keys().size() == 1) {
                for (KeyComparison comparison : comparisons) {
                    lines.add("                touched.add(single(" + Q.string(comparison.key()) + ", e.data().get("
                            + Q.string(comparison.field()) + ")));");
                }
            } else {
                lines.add("                Map<String, Object> k = new LinkedHashMap<>();");
                for (KeyComparison comparison : comparisons) {
                    lines.add("                k.put(" + Q.string(comparison.key()) + ", e.data().get(" + Q.string(comparison.field())
                            + "));");
                }
                lines.add("                touched.add(k);");
            }
            lines.add("            }");
        }
        lines.add("        }");
        lines.add("        for (Map<String, Object> k : touched) {");
        lines.add("            List<Store.Clause> clauses = new ArrayList<>();");
        for (Boundary.Consult consult : boundary.consults()) {
            lines.add("            Map<String, Object> " + clauseVariable(consult) + " = new LinkedHashMap<>();");
            for (KeyComparison comparison : conjunctive(Feel.parse(consult.criteria()), boundary)) {
                lines.add("            " + clauseVariable(consult) + ".put(" + Q.string(comparison.field()) + ", k.get("
                        + Q.string(comparison.key()) + "));");
            }
            lines.add("            clauses.add(new Store.Clause(" + Q.string(consultedEvent(model, boundary, consult).type()) + ", "
                    + clauseVariable(consult) + "));");
        }
        lines.add("            instances.add(new Instance(" + Q.string(boundary.name()) + ", k, clauses));");
        lines.add("        }");
        lines.add("    }");
        lines.add("");
        lines.add("    /** " + boundary.name() + ": the first invariant the instance breaks, or null. */");
        lines.add("    private static String " + name + "(Map<String, Object> k, List<Item> stored, List<Item> appended) {");
        lines.add("        List<Object> events = new ArrayList<>();");
        lines.add("        for (Item e : stored) {");
        lines.add("            if (" + name + "Belongs(e, k)) {");
        lines.add("                events.add(e.feel());");
        lines.add("            }");
        lines.add("        }");
        lines.add("        for (Item e : appended) {");
        lines.add("            if (" + name + "Belongs(e, k)) {");
        lines.add("                events.add(e.feel());");
        lines.add("            }");
        lines.add("        }");
        FeelDyn rules = new FeelDyn(basePackage, root -> root.equals("events")
                ? "(Object) events"
                : boundary.keys().stream().anyMatch(key -> key.name().equals(root)) ? "k.get(" + Q.string(root) + ")" : null);
        for (Query.NamedRule invariant : boundary.invariants()) {
            lines.add("        if (!" + rules.test(Feel.parse(invariant.rule())) + ") {");
            lines.add("            return " + Q.string(invariant.name()) + ";");
            lines.add("        }");
        }
        lines.add("        return null;");
        lines.add("    }");
        lines.add("");
        lines.add("    private static boolean " + name + "Belongs(Item e, Map<String, Object> k) {");
        FeelDyn criteria = new FeelDyn(basePackage, root -> root.equals("event")
                ? "(Object) e.data()"
                : boundary.keys().stream().anyMatch(key -> key.name().equals(root)) ? "k.get(" + Q.string(root) + ")" : null);
        for (Boundary.Consult consult : boundary.consults()) {
            lines.add("        if (e.is(" + Q.string(consult.boundedContext()) + ", " + Q.string(consult.aggregate()) + ", "
                    + Q.string(consult.event()) + ")) {");
            lines.add("            return " + criteria.test(Feel.parse(consult.criteria())) + ";");
            lines.add("        }");
        }
        lines.add("        return false;");
        lines.add("    }");
        lines.add("");
    }

    private static String clauseVariable(Boundary.Consult consult) {
        return Naming.memberName(consult.event()) + "Fields";
    }

    /** The key comparisons every event of the criteria must meet: only those joined by {@code and}, so the store query never narrows it. */
    static List<KeyComparison> conjunctive(FeelNode criteria, Boundary boundary) {
        List<KeyComparison> out = new ArrayList<>();
        conjoin(criteria, boundary, out);
        return out;
    }

    private static void conjoin(FeelNode node, Boundary boundary, List<KeyComparison> out) {
        if (node instanceof FeelNode.And and) {
            conjoin(and.left(), boundary, out);
            conjoin(and.right(), boundary, out);
        } else if (node instanceof FeelNode.Binary binary && binary.operator().equals("=")) {
            KeyComparison comparison = comparison(binary.left(), binary.right(), boundary);
            if (comparison == null) {
                comparison = comparison(binary.right(), binary.left(), boundary);
            }
            if (comparison != null) {
                out.add(comparison);
            }
        }
    }

    /** The decide loop of a command a reaction sends, routed as one {@code router.route} (blueprint R3-5). */
    static String routed(String basePackage, Model model, Aggregate aggregate, Command command, String dispatch) {
        return basePackage + ".support.Telemetry.route(" + Q.string(OpenCqrsAdapter.commandType(command)) + ", meta, () -> "
                + decided(basePackage, model, aggregate, command, dispatch) + ")";
    }

    /** The decide loop around one dispatch; a checked write names its boundary when it loses every attempt (0007 section 6). */
    static String decided(String basePackage, Model model, Aggregate aggregate, Command command, String dispatch) {
        for (String eventName : command.publishes()) {
            Event event = model == null ? null : aggregate.event(eventName);
            List<Boundary> boundaries = event == null
                    ? List.of()
                    : model.boundariesConsulting(event.boundedContext(), event.aggregate(), event.name());
            if (!boundaries.isEmpty()) {
                return "Write.mutateChecked(" + Q.string(command.name()) + ", " + Q.string(boundaries.getFirst().name())
                        + ", () -> " + dispatch + ")";
            }
        }
        return "Write.mutate(" + Q.string(command.name()) + ", () -> " + dispatch + ")";
    }
}
