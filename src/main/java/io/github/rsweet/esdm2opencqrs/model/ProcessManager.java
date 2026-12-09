package io.github.rsweet.esdm2opencqrs.model;

import java.util.List;

/** An ESDM {@code process-manager}; {@code feel} says the rule strings are FEEL (proposal 0006). */
public record ProcessManager(
        String name,
        boolean feel,
        String deliveryGuarantee,
        String idempotencyOwner,
        String correlationSource,
        String correlationField,
        Schema state,
        List<EventRef> startsWhen,
        List<Query.NamedRule> endsWhen,
        List<Timer> timers,
        List<Reaction> reactions) {

    public record EventRef(String boundedContext, String aggregate, String event) {}

    /** {@code boundary} is the one the command is bound to, null for a command of an aggregate. */
    public record CommandRef(String boundedContext, String aggregate, String command, String boundary) {

        public CommandRef(String boundedContext, String aggregate, String command) {
            this(boundedContext, aggregate, command, null);
        }
    }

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
}
