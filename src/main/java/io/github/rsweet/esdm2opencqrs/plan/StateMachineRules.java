package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Lifecycle;
import io.github.rsweet.esdm2opencqrs.model.StateMachine;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** The rules of proposal 0001 over a resolved aggregate; the model factory has those of the document itself (E1, E7, E9, E10). */
final class StateMachineRules {

    private StateMachineRules() {}

    private static Set<String> duplicates(List<String> names) {
        Set<String> seen = new LinkedHashSet<>();
        Set<String> twice = new LinkedHashSet<>();
        names.stream().filter(name -> !seen.add(name)).forEach(twice::add);
        return twice;
    }

    static Findings findings(Aggregate aggregate) {
        Findings findings = new Findings();
        StateMachine machine = aggregate.stateMachine();
        if (machine == null) {
            return findings;
        }
        String at = ": state machine \"" + machine.name() + "\": ";
        List<String> states = machine.stateNames();
        List<String> moves = machine.transitions().stream().map(StateMachine.Transition::event).toList();
        List<String> named = new ArrayList<>(moves);
        named.addAll(machine.neutral());

        named.stream().filter(event -> aggregate.event(event) == null)
                .forEach(event -> findings.error("0001 E2" + at + "\"" + event + "\" is not an event of \"" + aggregate.name() + "\""));
        if (!states.contains(machine.initial())) {
            findings.error("0001 E4" + at + "the initial state \"" + machine.initial() + "\" is not declared");
        }
        machine.transitions().stream().filter(transition -> !states.contains(transition.to())).forEach(transition -> findings.error(
                "0001 E4" + at + "the transition on \"" + transition.event() + "\" leads to the undeclared state \"" + transition.to() + "\""));
        for (StateMachine.Admit admit : machine.admits()) {
            Command command = aggregate.command(admit.command());
            if (command == null) {
                findings.error("0001 E3" + at + "\"" + admit.command() + "\" is not a command of \"" + aggregate.name() + "\"");
            }
            for (String from : admit.from()) {
                if (!states.contains(from)) {
                    findings.error("0001 E4" + at + "\"" + admit.command() + "\" starts from the undeclared state \"" + from + "\"");
                }
                if (machine.finalStates().contains(from) && (command == null || command.lifecycle() != Lifecycle.CREATE)) {
                    findings.error("0001 E5" + at + "\"" + admit.command() + "\" starts from the final state \"" + from + "\"");
                }
            }
        }
        states.stream().filter(state -> !state.equals(machine.initial()) && machine.transitions().stream().noneMatch(move -> move.to().equals(state)))
                .forEach(state -> findings.error("0001 E6" + at + "no transition leads to the state \"" + state + "\""));
        duplicates(moves).forEach(event -> findings.error("0001 E8" + at + "\"" + event + "\" has more than one transition"));
        machine.neutral().stream().distinct().filter(moves::contains)
                .forEach(event -> findings.error("0001 E8" + at + "\"" + event + "\" is neutral and has a transition"));
        duplicates(machine.admits().stream().map(StateMachine.Admit::command).toList())
                .forEach(command -> findings.error("0001 E9" + at + "\"" + command + "\" stands under admits more than once"));
        duplicates(states).forEach(state -> findings.error("0001 E9" + at + "the state \"" + state + "\" is declared more than once"));
        // A creating event without a transition leads to the initial state.
        aggregate.events().stream().filter(event -> event.lifecycle() != Lifecycle.CREATE).map(Event::name).filter(event -> !named.contains(event))
                .forEach(event -> findings.warn("0001 W1" + at + "\"" + event + "\" has no transition and is not neutral"));
        return findings;
    }
}
