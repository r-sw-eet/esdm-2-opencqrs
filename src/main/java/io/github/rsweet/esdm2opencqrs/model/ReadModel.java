package io.github.rsweet.esdm2opencqrs.model;

import java.util.List;
import java.util.Map;

public record ReadModel(
        String name,
        String domain,
        String boundedContext,
        String paradigm,
        Schema columns,
        List<Projection> projections,
        Map<String, String> annotations) {

    /** One entry of a read model's {@code projections}: which event feeds the read model. */
    public record Projection(String boundedContext, String aggregate, String event, String rule) {}

    /** The column that addresses a row: the identity, else the first one. */
    public String key() {
        return columns.fields().stream().filter(Field::identity).findFirst().or(() -> columns.fields().stream().findFirst())
                .map(Field::name).orElse("id");
    }

    public String annotation(String key) {
        return annotations.get(key);
    }
}
