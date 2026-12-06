package io.github.rsweet.esdm2opencqrs.model;

import java.util.List;

/** An ESDM {@code process-manager}; {@code feel} says the rule strings are FEEL (proposal 0006). */
public record ProcessManager(
        String name,
        boolean feel,
        String deliveryGuarantee,
        String idempotencyOwner,
        String correlationField,
        Schema state,
        List<EventRef> startsWhen,
        List<Query.NamedRule> endsWhen,
        List<Timer> timers,
        List<Reaction> reactions) {

    public record EventRef(String boundedContext, String aggregate, String event) {}

    public record CommandRef(String boundedContext, String aggregate, String command) {}

    /** {@code after} as a value and unit, or {@code at} naming a state property. */
    public record Timer(String name, long afterValue, String afterUnit, String at) {}

    /** {@code when} is an event, or {@code timer} names a timer. */
    public record Reaction(
            EventRef when,
            String timer,
            String rule,
            List<String> setTimers,
            List<String> cancelTimers,
            List<CommandRef> emits) {}

    /** Every event the process manager reads, in model order, each once. */
    public List<EventRef> feed() {
        java.util.LinkedHashSet<EventRef> events = new java.util.LinkedHashSet<>(startsWhen);
        reactions.stream().map(Reaction::when).filter(java.util.Objects::nonNull).forEach(events::add);
        return List.copyOf(events);
    }

    public boolean startsOn(EventRef event) {
        return startsWhen.contains(event);
    }
}
