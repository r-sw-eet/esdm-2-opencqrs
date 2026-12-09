package io.github.rsweet.esdm2opencqrs.model;

import java.util.List;

/**
 * An ESDM {@code command}.
 *
 * @param boundary the boundary it is bound to (proposal 0007 section 8), null for a command of an aggregate
 * @param allowedWhileBroken the invariants that do not stop it while they are broken already (proposal 0002)
 */
public record Command(
        String name,
        String domain,
        String boundedContext,
        String aggregate,
        Schema data,
        List<String> publishes,
        Lifecycle lifecycle,
        String boundary,
        List<String> allowedWhileBroken) {

    public String primaryEvent() {
        return publishes.isEmpty() ? null : publishes.get(0);
    }
}
