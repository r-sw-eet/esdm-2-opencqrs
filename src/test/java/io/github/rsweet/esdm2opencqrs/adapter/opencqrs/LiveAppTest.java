package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The tools of the live tests: a generated app answers a driver inside it and runs as a process of its own. */
class LiveAppTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDriverRunsInsideTheAppAndTheAppServesAsAProcess(boolean postgres) {
        GeneratedApp app = GeneratedApp.of("library", postgres);
        try (Stores stores = Stores.fresh(postgres)) {
            assertThat(app.ask(stores.env(), Map.of("n", 2), """
                    append("/x/1", "app.thing.done", Map.of("id", "1"));
                    return map("head", store().head(), "n", input.get("n"));
                    """)).isEqualTo(Map.of("head", postgres ? 1 : 0, "n", 2));
            Map<String, String> env = stores.env();
            env.put("APP_ROLE", "all");
            try (RunningApp running = app.start(env).ready()) {
                assertThat(running.get("/health").status()).isEqualTo(200);
            }
        }
    }
}
