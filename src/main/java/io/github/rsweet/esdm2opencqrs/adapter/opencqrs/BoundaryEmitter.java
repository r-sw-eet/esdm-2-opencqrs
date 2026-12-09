package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.model.Boundary;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.plan.BoundaryPlan;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Proposal 0007: the dynamic consistency boundaries as data of {@code support/Boundaries}. Every handler whose command is
 * bound to one or publishes an event one consults asks it before the append, which carries the guard the store judges.
 */
final class BoundaryEmitter {

    private BoundaryEmitter() {}

    static void emit(GeneratedProject project, Model model, String basePackage, String guard) {
        List<BoundaryPlan> boundaries = BoundaryPlan.all(model);
        if (boundaries.isEmpty()) {
            return;
        }
        String pkg = basePackage + ".support";
        project.add(Naming.sourcePath(pkg, "Boundaries"), Runtime.source("Boundaries", basePackage)
                .replace("{{definitions}}", boundaries.stream().map(boundary -> definition(boundary, basePackage)).collect(Collectors.joining(",\n"))));
        project.add(Naming.sourcePath(pkg, "BoundaryGuard"), guard);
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

    private static String definition(BoundaryPlan boundary, String basePackage) {
        List<String> keys = boundary.keys().stream().map(Boundary.Key::name).toList();
        FeelDyn rules = new FeelDyn(basePackage, root -> root.equals("events") ? "(Object) events" : keys.contains(root) ? "k.get(" + Q.string(root) + ")" : null);
        String fixed = boundary.keys().stream().filter(key -> key.source().equals("static"))
                .map(key -> "Map.entry(" + Q.string(key.name()) + ", (Object) " + Q.string(key.value()) + ")").collect(Collectors.joining(", "));
        String consults = boundary.consults().stream().map(consult -> "                    new Consult(" + Q.string(consult.event().type()) + ", "
                + Q.string(consult.event().name()) + ", " + list(consult.alternatives().stream()
                        .map(together -> list(together.stream().map(BoundaryEmitter::comparison)))) + ")").collect(Collectors.joining(",\n"));
        String invariants = boundary.invariants().stream().map(invariant -> "                    new Invariant(" + Q.string(invariant.name()) + ", (events, k) -> "
                + rules.test(invariant.node()) + ")").collect(Collectors.joining(",\n"));
        return "            new Definition(" + Q.string(boundary.name()) + ", " + list(keys.stream().map(Q::string)) + ", Map.ofEntries(" + fixed + "),\n"
                + "                    List.of(\n" + consults + "),\n                    List.of(" + (invariants.isEmpty() ? "" : "\n" + invariants) + "))";
    }

    private static String list(Stream<String> items) {
        return "List.of(" + items.collect(Collectors.joining(", ")) + ")";
    }

    private static String comparison(BoundaryPlan.Comparison comparison) {
        return "new Comparison(" + Q.string(comparison.field()) + ", " + (comparison.key() == null ? "null" : Q.string(comparison.key())) + ", "
                + JavaTypes.literal("mixed", comparison.literal()) + ")";
    }

    /** The boundary a command is bound to (section 8), null for a command of an aggregate. */
    static Boundary boundTo(Model model, Command command) {
        return command.boundary() == null ? null : model.boundaries().stream()
                .filter(boundary -> boundary.name().equals(command.boundary()) && boundary.boundedContext().equals(command.boundedContext()))
                .findFirst().orElseThrow(() -> new IllegalStateException("command " + command.name() + " is bound to no boundary: " + command.boundary()));
    }

    /** Every boundary that judges what a command writes: its own, and each that consults an event it publishes. */
    static List<Boundary> judging(Model model, Command command) {
        return model.boundaries().stream().filter(Boundary::feel)
                .filter(boundary -> boundary.equals(boundTo(model, command))
                        || command.publishes().stream().anyMatch(event -> boundary.consults(command.boundedContext(), command.aggregate(), event)))
                .toList();
    }

    /** Per boundary the invariants that do not stop the command while they are broken already (0002). */
    static Map<String, List<String>> allowed(Model model, Command command) {
        Map<String, List<String>> allowed = new TreeMap<>();
        for (Boundary boundary : judging(model, command)) {
            List<String> names = boundary.invariants().stream().map(invariant -> invariant.name()).filter(command.allowedWhileBroken()::contains).toList();
            if (!names.isEmpty()) {
                allowed.put(boundary.name(), names);
            }
        }
        return allowed;
    }
}
