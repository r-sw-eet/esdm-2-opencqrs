package io.github.rsweet.esdm2opencqrs.lint;

import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.StateMachine;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The 0001 lint rules over a resolved aggregate state machine; the core lint sees raw files only. */
public final class StateMachineRules {

    private StateMachineRules() {}

    /** One finding per violation: {@code 0001 error ...} or {@code 0001 warning ...}, errors first. */
    public static List<String> findings(Aggregate aggregate, StateMachine machine) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        String prefix = machine.aggregate() + "." + aggregate.name() + ": ";
        String where = "default".equals(machine.boundedContext()) ? "" : " in " + machine.boundedContext();

        List<String> stateNames = machine.stateNames();
        List<String> eventNames = aggregate.events().stream().map(Event::name).toList();
        List<String> commandNames = aggregate.commands().stream().map(Command::name).toList();

        if (!stateNames.contains(machine.initial())) {
            errors.add("0001 error " + prefix + "initial state \"" + machine.initial() + "\" is not declared" + where);
        }
        for (StateMachine.Transition transition : machine.transitions()) {
            if (!eventNames.contains(transition.event())) {
                errors.add("0001 error " + prefix + "transition \"on: " + transition.event()
                        + "\" names an event the aggregate does not emit");
            }
            if (!stateNames.contains(transition.to())) {
                errors.add("0001 error " + prefix + "transition \"on: " + transition.event() + "\" targets undeclared state \""
                        + transition.to() + "\"");
            }
        }

        List<String> finalStates = machine.states().stream().filter(StateMachine.State::isFinal).map(StateMachine.State::name).toList();
        for (StateMachine.Admit admit : machine.admits()) {
            if (!commandNames.contains(admit.command())) {
                errors.add("0001 error " + prefix + "admit \"" + admit.command() + "\" names a command the aggregate does not have");
            }
            for (String from : admit.from()) {
                if (!stateNames.contains(from)) {
                    errors.add("0001 error " + prefix + "admit \"" + admit.command() + "\" starts from undeclared state \"" + from + "\"");
                }
                if (finalStates.contains(from)) {
                    errors.add("0001 error " + prefix + "admit \"" + admit.command() + "\" starts from final state \"" + from + "\"");
                }
            }
        }

        Set<String> reachable = new LinkedHashSet<>();
        reachable.add(machine.initial());
        machine.transitions().forEach(transition -> reachable.add(transition.to()));
        for (StateMachine.State state : machine.states()) {
            if (!reachable.contains(state.name())) {
                errors.add("0001 error " + prefix + "state \"" + state.name() + "\" is unreachable from \"" + machine.initial() + "\"");
            }
        }

        Set<String> emitted = new LinkedHashSet<>();
        aggregate.commands().forEach(command -> emitted.addAll(command.publishes()));
        for (Event event : aggregate.events()) {
            if (emitted.contains(event.name())
                    && machine.transitions().stream().noneMatch(transition -> transition.event().equals(event.name()))) {
                warnings.add("0001 warning " + prefix + "event \"" + event.name()
                        + "\" appears in no transition and is not declared state-neutral");
            }
        }

        Map<String, Integer> seen = new LinkedHashMap<>();
        machine.transitions().forEach(transition -> seen.merge(transition.to(), 1, Integer::sum));
        seen.forEach((to, count) -> {
            if (count > 1) {
                warnings.add("0001 warning " + prefix + count + " unconditional transitions target \"" + to + "\"");
            }
        });

        List<String> all = new ArrayList<>(errors);
        all.addAll(warnings);
        return all;
    }
}
