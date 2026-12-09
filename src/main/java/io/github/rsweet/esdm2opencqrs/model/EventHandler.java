package io.github.rsweet.esdm2opencqrs.model;

import java.util.List;

/** An ESDM {@code event-handler} with its side effects (proposal 0010 binds {@code external-call}). */
public record EventHandler(
        String name,
        String deliveryGuarantee,
        List<ProcessManager.EventRef> handles,
        List<SideEffect> sideEffects,
        List<Query.NamedRule> constraints) {

    public record SideEffect(String type, String externalSystem, String rule) {}
}
