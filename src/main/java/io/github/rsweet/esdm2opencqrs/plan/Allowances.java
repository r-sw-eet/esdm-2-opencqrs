package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Lifecycle;
import io.github.rsweet.esdm2opencqrs.model.Model;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The rules that do not stop a command while they are broken already (proposal 0002): of its aggregate and per boundary. */
public record Allowances(List<String> invariants, Map<String, List<String>> boundaries) {

    /** A command whose events delete the aggregate ends its rules with it. */
    public static boolean deletes(Aggregate aggregate, Command command) {
        return command.publishes().stream().anyMatch(name -> {
            Event event = aggregate.event(name);
            return event != null && event.lifecycle() == Lifecycle.DELETE;
        });
    }

    public static Allowances of(Aggregate aggregate, Command command, List<BoundaryPlan> plans) {
        Map<String, List<String>> boundaries = new LinkedHashMap<>();
        plans.stream().filter(plan -> plan.judges(aggregate, command)).forEach(plan -> {
            List<String> names = named(command, plan.invariants());
            if (!names.isEmpty()) {
                boundaries.put(plan.name(), names);
            }
        });
        // A create has no state before it that could be broken.
        boolean judged = command.lifecycle() != Lifecycle.CREATE && !deletes(aggregate, command);
        return new Allowances(judged ? named(command, AggregateRules.invariants(aggregate)) : List.of(), boundaries);
    }

    private static List<String> named(Command command, List<CompiledRule> rules) {
        return rules.stream().map(CompiledRule::name).filter(command.allowedWhileBroken()::contains).toList();
    }

    static Findings findings(Model model) {
        Findings findings = new Findings();
        List<BoundaryPlan> plans = BoundaryPlan.all(model);
        for (Aggregate aggregate : model.aggregates()) {
            for (Command command : aggregate.commands()) {
                Allowances allowed = of(aggregate, command, plans);
                command.allowedWhileBroken().stream()
                        .filter(name -> !allowed.invariants().contains(name) && allowed.boundaries().values().stream().noneMatch(names -> names.contains(name)))
                        .forEach(name -> findings.error("0002 E8: command \"" + command.name() + "\": allowed-while-broken names \"" + name
                                + "\", which is no invariant that judges it"));
            }
        }
        return findings;
    }
}
