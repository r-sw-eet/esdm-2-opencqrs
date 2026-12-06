package io.github.rsweet.esdm2opencqrs.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.adapter.opencqrs.OpenCqrsAdapter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MissingGoldenTest {

    private static final List<Map<String, Object>> OBSERVED = List.of(Map.of(
            "step", "add-task", "endpoint", "POST tasks/add-task", "status", 200, "body", Map.of("id", "«T1»")));

    @TempDir
    Path conformance;

    private int verdict(String app) throws IOException {
        return new ConformanceRunner(new OpenCqrsAdapter(), Path.of("."), 0, false)
                .verdict(conformance, app, "opencqrs", OBSERVED);
    }

    /** Catches a run that reports success for an app nobody compared: without a golden file it passed. */
    @Test
    void anAppWithoutAGoldenFileFails() throws IOException {
        assertThat(verdict("no-golden-yet")).isPositive();

        assertThat(Path.of("build", "c4", "no-golden-yet.opencqrs.observations.json"))
                .as("what it observed is still written, for a check by hand")
                .exists();
    }

    /** Catches a verdict that fails every app, golden file or not. */
    @Test
    void anAppThatMatchesItsGoldenFilePasses() throws IOException {
        Files.createDirectories(conformance.resolve("golden"));
        Files.writeString(conformance.resolve("golden/with-golden.observations.json"), """
                {"steps": [{"step": "add-task", "endpoint": "POST tasks/add-task", "status": 200, "body": {"id": "«T1»"}}],
                 "checkpoints": []}
                """);
        Files.writeString(conformance.resolve("registry.yaml"), "divergences: []\n");

        assertThat(verdict("with-golden")).isZero();
    }
}
