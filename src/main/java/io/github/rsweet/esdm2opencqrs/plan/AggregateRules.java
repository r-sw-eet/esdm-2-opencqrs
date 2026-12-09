package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelType;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Lifecycle;
import io.github.rsweet.esdm2opencqrs.model.Query.NamedRule;
import io.github.rsweet.esdm2opencqrs.model.StateMachine;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** The guards and invariants of an aggregate (proposal 0002), and what fills the fields of its events. */
public final class AggregateRules {

    private AggregateRules() {}

    /** What a guard and an invariant can name: the state, and the state of the machine as {@code status}. */
    public static Map<String, FeelType> scope(Aggregate aggregate) {
        Map<String, FeelType> scope = FeelType.scope(aggregate.state());
        if (aggregate.stateMachine() != null) {
            scope.put("status", FeelType.text(aggregate.stateMachine().stateNames()));
        }
        return scope;
    }

    /** The invariants that are FEEL, in the order of the model. */
    public static List<CompiledRule> invariants(Aggregate aggregate) {
        return invariants(aggregate, new Findings());
    }

    static Findings findings(Aggregate aggregate) {
        Findings findings = new Findings();
        guards(aggregate, findings);
        if (!aggregate.free()) {
            events(aggregate, findings);
        }
        invariants(aggregate, findings);
        return findings;
    }

    private static List<CompiledRule> invariants(Aggregate aggregate, Findings findings) {
        String where = "aggregate \"" + aggregate.name() + "\"";
        List<CompiledRule> rules = CompiledRule.all(where, "invariant", aggregate.invariants(), List.of(scope(aggregate)), findings);
        for (NamedRule rule : aggregate.invariants()) {
            if (rule.feel()) {
                neverSet(aggregate, rule.rule()).forEach(field -> findings.error(
                        "0002 E7: " + where + ": invariant \"" + rule.name() + "\": no event sets \"" + field + "\" and it has no default"));
            }
        }
        rules.stream().filter(rule -> Feel.readsClock(rule.node())).forEach(rule -> findings.warn(
                "0002 W4: " + where + ": invariant \"" + rule.name() + "\" reads the clock, so time alone can break it"));
        return rules;
    }

    private static void guards(Aggregate aggregate, Findings findings) {
        if (aggregate.stateMachine() == null) {
            return;
        }
        for (StateMachine.Admit admit : aggregate.stateMachine().admits()) {
            if (admit.when() != null) {
                String at = ": state machine \"" + aggregate.stateMachine().name() + "\": when of \"" + admit.command() + "\": ";
                Feel.Read read = Feel.read(admit.when(), scope(aggregate), FeelType.PREDICATE);
                read.errors().forEach(error -> findings.error(CompiledRule.code(read.node(), error) + at + error));
                neverSet(aggregate, admit.when()).forEach(field ->
                        findings.error("0002 E7" + at + "no event sets \"" + field + "\" and it has no default"));
            }
        }
    }

    /** The state fields a rule reads that nothing ever sets: such a rule would judge null for ever. */
    private static List<String> neverSet(Aggregate aggregate, String rule) {
        Map<String, FeelType> scope = scope(aggregate);
        Set<String> set = aggregate.events().stream().filter(event -> event.lifecycle() != Lifecycle.DELETE)
                .flatMap(event -> event.data().fields().stream()).map(Field::name).collect(Collectors.toSet());
        return aggregate.nonIdentityState().stream()
                .filter(field -> !field.hasDefault() && !set.contains(field.name()) && !isStatus(aggregate, field.name()))
                .map(Field::name)
                .filter(name -> Feel.needs(rule, scope, null, name))
                .toList();
    }

    private static boolean isStatus(Aggregate aggregate, String field) {
        return field.equals("status") && aggregate.stateMachine() != null;
    }

    private static boolean isGiven(Field field) {
        return field != null && (field.required() || field.hasDefault());
    }

    /** Whether the state has a field from the first event on: by its default, or every event that creates carries it. */
    private static boolean isSetByCreate(Aggregate aggregate, String name) {
        Field field = aggregate.state().field(name);
        return field != null && (field.hasDefault() || isStatus(aggregate, name) || aggregate.events().stream()
                .filter(event -> event.lifecycle() == Lifecycle.CREATE).allMatch(event -> isGiven(event.data().field(name))));
    }

    /**
     * A required event field takes a value of the command, of the state or its default; nothing else may stand in for it.
     * Whatever gives the value has the type of the field, and so has the state field that takes it.
     */
    private static void events(Aggregate aggregate, Findings findings) {
        for (Command command : aggregate.commands()) {
            boolean creates = command.lifecycle() == Lifecycle.CREATE;
            String at = "core: command \"" + command.name() + "\": ";
            for (String name : command.publishes()) {
                Event event = aggregate.event(name);
                for (Field field : event == null ? List.<Field>of() : event.data().fields()) {
                    if (field.name().equals(aggregate.identityField())) {
                        continue;
                    }
                    Field given = command.data().field(field.name());
                    Field source = given != null ? given : creates ? null : aggregate.state().field(field.name());
                    String other = source == null ? null : FeelType.mismatch(source, field);
                    if (other != null) {
                        findings.error(at + "\"" + field.name() + "\" " + other + ", as \"" + name + "\" has it");
                    }
                    boolean filled = isGiven(given) || given == null && !creates && isSetByCreate(aggregate, field.name());
                    if (field.required() && !field.hasDefault() && !filled) {
                        findings.error(at + "nothing fills the required \"" + field.name() + "\" of \"" + name + "\"");
                    }
                }
            }
        }
        for (Event event : aggregate.events()) {
            for (Field field : event.data().fields()) {
                Field target = field.name().equals(aggregate.identityField()) ? null : aggregate.state().field(field.name());
                String other = target == null ? null : FeelType.mismatch(field, target);
                if (other != null) {
                    findings.error("core: event \"" + event.name() + "\": \"" + field.name() + "\" " + other + ", as the state of \""
                            + aggregate.name() + "\" has it");
                }
            }
        }
    }
}
