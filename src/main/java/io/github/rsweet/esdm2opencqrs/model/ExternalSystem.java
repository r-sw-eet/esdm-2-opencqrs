package io.github.rsweet.esdm2opencqrs.model;

import java.util.List;

/** An ESDM {@code external-system} catalog entry. */
public record ExternalSystem(String name, String direction, String category, List<String> capabilities) {

    public boolean allowsOutbound() {
        return direction.equals("outbound") || direction.equals("bidirectional");
    }

    public boolean allowsInbound() {
        return direction.equals("inbound") || direction.equals("bidirectional");
    }
}
