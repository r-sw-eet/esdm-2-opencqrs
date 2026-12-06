package io.github.rsweet.esdm2opencqrs.model;

import java.util.List;

/**
 * The resolved, framework-agnostic ESDM model: a domain with its bounded contexts and the
 * aggregates/events/commands/read-models/queries inside them, with all cross-references already
 * wired. Adapters consume this; they never touch raw YAML.
 */
public record Model(
        String domain,
        List<BoundedContext> boundedContexts,
        List<Feature> features,
        List<Policy> policies,
        List<Boundary> boundaries,
        List<ProcessManager> processManagers,
        List<EventHandler> eventHandlers,
        List<ExternalSystem> externalSystems) {

    public Model(String domain, List<BoundedContext> boundedContexts, List<Feature> features, List<Policy> policies) {
        this(domain, boundedContexts, features, policies, List.of(), List.of(), List.of(), List.of());
    }

    public Aggregate aggregate(String boundedContext, String name) {
        return boundedContexts.stream()
                .filter(context -> context.name().equals(boundedContext))
                .flatMap(context -> context.aggregates().stream())
                .filter(aggregate -> aggregate.name().equals(name))
                .findFirst()
                .orElse(null);
    }

    public List<Aggregate> aggregates() {
        return boundedContexts.stream()
                .flatMap(context -> context.aggregates().stream())
                .toList();
    }

    public BoundedContext boundedContext(String name) {
        return boundedContexts.stream()
                .filter(context -> context.name().equals(name))
                .findFirst()
                .orElse(null);
    }

    public List<Feature> featuresFor(String boundedContext, String aggregate) {
        return features.stream()
                .filter(f -> f.boundedContext().equals(boundedContext) && f.aggregate().equals(aggregate))
                .toList();
    }

    public ExternalSystem externalSystem(String name) {
        return externalSystems.stream().filter(s -> s.name().equals(name)).findFirst().orElse(null);
    }

    /** The boundaries that check a write appending this event (proposal 0007 section 3). */
    public List<Boundary> boundariesConsulting(String context, String aggregate, String event) {
        return boundaries.stream()
                .filter(Boundary::feel)
                .filter(b -> b.consults(context, aggregate, event))
                .toList();
    }
}
