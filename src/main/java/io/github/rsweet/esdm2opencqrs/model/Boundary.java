package io.github.rsweet.esdm2opencqrs.model;

import java.util.List;

/** An ESDM {@code dynamic-consistency-boundary}; {@code feel} says the rule strings are FEEL (proposal 0007). */
public record Boundary(
        String name,
        String boundedContext,
        boolean feel,
        List<Key> keys,
        List<Consult> consults,
        List<Query.NamedRule> invariants) {

    /** One {@code identifiedBy} entry. */
    public record Key(String name, String source, String field, String value, String generator) {}

    /** One {@code consults} entry: an event and the selector that ties it to an instance. */
    public record Consult(String boundedContext, String aggregate, String event, String criteria) {}

    public boolean consults(String context, String aggregate, String event) {
        return consults.stream()
                .anyMatch(c -> c.boundedContext().equals(context)
                        && c.aggregate().equals(aggregate)
                        && c.event().equals(event));
    }
}
