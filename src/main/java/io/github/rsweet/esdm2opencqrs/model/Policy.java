package io.github.rsweet.esdm2opencqrs.model;

import io.github.rsweet.esdm2opencqrs.model.ProcessManager.CommandRef;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager.EventRef;
import java.util.List;

/**
 * An ESDM {@code policy}: a stateless reaction that sends its commands for each event it handles (proposal 0005).
 *
 * @param mapping the text of the mapping, from the config or the annotation; empty is the default convention
 */
public record Policy(
        String name, String domain, List<EventRef> handles, List<CommandRef> emits, String mapping, List<Query.NamedRule> constraints) {}
