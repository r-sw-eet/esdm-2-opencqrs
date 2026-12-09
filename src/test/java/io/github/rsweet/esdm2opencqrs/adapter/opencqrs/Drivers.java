package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

/** Asks drivers in a generated app and compares their answers with JSON. */
final class Drivers {

    private Drivers() {}

    /** Single quotes in the expected JSON stand for double ones. */
    static void answers(GeneratedApp app, Map<String, String> env, Map<String, ?> input, String expected, String body, String... kits) {
        assertThat(Vectors.canonical(app.ask(env, input, body, kits))).as(app.postgres ? "postgres" : "eventsourcingdb")
                .isEqualTo(json(expected));
    }

    static String json(String expected) {
        return Vectors.canonical(Family.JSON.readValue(expected.replace('\'', '"'), Object.class));
    }

    /** Asks on both targets, each with fresh stores. */
    static void fresh(String example, String expected, String body, String... kits) {
        for (boolean postgres : VectorsTest.TARGETS) {
            fresh(GeneratedApp.of(example, postgres), expected, body, kits);
        }
    }

    static void fresh(GeneratedApp app, String expected, String body, String... kits) {
        try (Stores stores = Stores.fresh(app.postgres)) {
            answers(app, stores.env(), Map.of(), expected, body, kits);
        }
    }
}
