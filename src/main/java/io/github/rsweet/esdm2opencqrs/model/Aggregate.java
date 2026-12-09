package io.github.rsweet.esdm2opencqrs.model;

import java.util.ArrayList;
import java.util.List;

public final class Aggregate {

    private final String name;
    private final String domain;
    private final String boundedContext;
    private final String identityField;
    private final Schema state;
    private final List<Event> events = new ArrayList<>();
    private final List<Command> commands = new ArrayList<>();
    private final List<Query.NamedRule> invariants;
    private final boolean free;
    private StateMachine stateMachine;

    public Aggregate(
            String name,
            String domain,
            String boundedContext,
            String identityField,
            Schema state,
            List<Query.NamedRule> invariants,
            boolean free) {
        this.name = name;
        this.domain = domain;
        this.boundedContext = boundedContext;
        this.identityField = identityField;
        this.state = state;
        this.invariants = invariants;
        this.free = free;
    }

    public String name() {
        return name;
    }

    public String domain() {
        return domain;
    }

    public String boundedContext() {
        return boundedContext;
    }

    public String identityField() {
        return identityField;
    }

    public Schema state() {
        return state;
    }

    public List<Event> events() {
        return events;
    }

    public List<Command> commands() {
        return commands;
    }

    public List<Query.NamedRule> invariants() {
        return invariants;
    }

    /** Holds the free-standing events of a context and the commands bound to its boundaries (proposal 0007 section 8). */
    public boolean free() {
        return free;
    }

    public StateMachine stateMachine() {
        return stateMachine;
    }

    public void stateMachine(StateMachine machine) {
        this.stateMachine = machine;
    }

    /** State fields excluding the identity field. */
    public List<Field> nonIdentityState() {
        return state.fields().stream()
                .filter(f -> !f.name().equals(identityField))
                .toList();
    }

    public Event event(String eventName) {
        return events.stream()
                .filter(e -> e.name().equals(eventName))
                .findFirst()
                .orElse(null);
    }

    public Command command(String commandName) {
        return commands.stream()
                .filter(c -> c.name().equals(commandName))
                .findFirst()
                .orElse(null);
    }
}
