package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelException;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.feel.FeelType;
import io.github.rsweet.esdm2opencqrs.feel.Mapping;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.Policy;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager.CommandRef;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager.EventRef;
import io.github.rsweet.esdm2opencqrs.support.Str;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A policy (proposal 0005) resolved for code generation: every handled event sends every command, in the order of {@code emits}.
 *
 * @param mapping the fields of the one command, empty when the default convention fills them
 */
public record PolicyPlan(String name, List<Handled> handles, List<Sent> emits, Map<String, FeelNode> mapping, List<CompiledRule> constraints) {

    public record Handled(Aggregate aggregate, Event event) {}

    public record Sent(Aggregate aggregate, Command command) {}

    public static PolicyPlan of(Policy policy, Model model) {
        return of(policy, model, new Findings());
    }

    /** The command field that takes the identity of the handled aggregate when no mapping says otherwise; null for a free-standing event. */
    public static String referenceField(Aggregate aggregate) {
        return aggregate.free() ? null : Str.camel(aggregate.name()) + "Id";
    }

    /** The event field the default convention gives a command field, or null. */
    public static Field conventional(Handled handled, String name) {
        Event event = handled.event();
        return event.data().field(name.equals(referenceField(handled.aggregate())) ? handled.aggregate().identityField() : name);
    }

    private static boolean isFilled(Field field) {
        return !field.required() || field.hasDefault();
    }

    static PolicyPlan of(Policy policy, Model model, Findings findings) {
        String at = ": policy \"" + policy.name() + "\": ";
        List<Handled> handles = new ArrayList<>();
        for (EventRef ref : policy.handles()) {
            Event event = model.event(ref);
            if (event == null) {
                findings.error("0005 E7" + at + "the event \"" + ref.event() + "\" of \"" + ref.boundedContext() + "\" does not exist");
            } else {
                handles.add(new Handled(model.aggregate(ref.boundedContext(), ref.aggregate()), event));
            }
        }
        List<Sent> emits = new ArrayList<>();
        for (CommandRef ref : policy.emits()) {
            Command command = model.command(ref);
            if (command == null) {
                findings.error("0005 E7" + at + "the command \"" + ref.command() + "\" of \"" + ref.boundedContext() + "\" does not exist");
            } else {
                emits.add(new Sent(model.aggregate(ref.boundedContext(), ref.aggregate()), command));
            }
        }

        List<Map<String, FeelType>> scopes = handles.stream().map(handled -> FeelType.scope(handled.event().data())).toList();
        Map<String, FeelNode> mapping = Map.of();
        if (policy.mapping().isEmpty()) {
            handles.forEach(handled -> emits.forEach(sent -> convention(handled, sent.command(), at, findings)));
        } else if (policy.emits().size() > 1) {
            findings.error("0005 E5" + at + "a mapping fits one command, the policy sends " + policy.emits().size());
        } else if (emits.size() == 1) {
            mapping = mapping(policy.mapping(), scopes, emits.getFirst().command(), at, findings);
        }
        List<CompiledRule> constraints =
                CompiledRule.all("policy \"" + policy.name() + "\"", "constraint", policy.constraints(), scopes, findings);
        return new PolicyPlan(policy.name(), handles, emits, mapping, constraints);
    }

    private static Map<String, FeelNode> mapping(String source, List<Map<String, FeelType>> scopes, Command command, String at, Findings findings) {
        Map<String, FeelNode> mapping;
        try {
            mapping = Mapping.parse(source);
        } catch (FeelException syntax) {
            findings.error("0005 E4" + at + syntax.getMessage());
            return Map.of();
        }
        mapping.keySet().stream().filter(key -> !command.data().has(key))
                .forEach(key -> findings.error("0005 E1" + at + "\"" + key + "\" is not a field of the command \"" + command.name() + "\""));
        // Each event on its own, then the common scope: that last check tells the filters their names.
        List<Map<String, FeelType>> all = new ArrayList<>(scopes);
        all.add(FeelType.common(scopes));
        Set<String> errors = new LinkedHashSet<>();
        all.forEach(scope -> errors.addAll(Feel.checkMapping(mapping, scope, FeelType.scope(command.data()))));
        errors.forEach(error -> findings.error("0005 E3" + at + error));
        command.data().fields().stream().filter(field -> !isFilled(field) && !mapping.containsKey(field.name()))
                .forEach(field -> findings.error("0005 E2" + at + "the mapping does not fill \"" + field.name() + "\", which \"" + command.name() + "\" requires"));
        return mapping;
    }

    private static void convention(Handled handled, Command command, String at, Findings findings) {
        for (Field field : command.data().fields()) {
            Field given = conventional(handled, field.name());
            if (given == null) {
                if (!isFilled(field)) {
                    findings.error("0005 E2" + at + "nothing fills \"" + field.name() + "\" of \"" + command.name() + "\" when \"" + handled.event().name() + "\" happens");
                }
                continue;
            }
            String other = FeelType.mismatch(given, field);
            if (other != null) {
                findings.error("0005 E3" + at + "\"" + given.name() + "\" of \"" + handled.event().name() + "\" " + other + ", as \"" + field.name()
                        + "\" of \"" + command.name() + "\" is");
            }
        }
    }
}
