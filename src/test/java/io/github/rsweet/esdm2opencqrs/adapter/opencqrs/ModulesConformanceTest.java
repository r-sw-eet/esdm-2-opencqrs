package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The emitted modules.json against the shared module map's own checker, in enforce mode, on both targets. */
class ModulesConformanceTest {

    private static final Path CHECKER = Path.of(System.getProperty("user.home"),
            "PhpstormProjects/esdm-extensions/conformance/modules.py");

    /** Catches a module map the checker refuses: a missing module, a function it does not name, or a model section that drifted. */
    @ParameterizedTest
    @CsvSource({"library, false", "library, true", "search, false", "search, true", "external-systems, false",
            "external-systems, true"})
    void theModuleMapPassesTheCheckerInEnforceMode(String app, boolean postgres, @TempDir Path work)
            throws IOException, InterruptedException {
        assertThat(CHECKER).as("the conformance checker").exists();
        OpenCqrsAdapter adapter = postgres ? new OpenCqrsPostgresAdapter() : new OpenCqrsAdapter();
        Map<String, String> files = RuntimeHarness.generate(adapter, app);
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path target = work.resolve(file.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, file.getValue());
        }

        Process check = new ProcessBuilder(List.of("python3", CHECKER.toString(), "check", work.toString(), "--mode", "enforce",
                "--model", Path.of("examples", app, "model").toAbsolutePath().toString()))
                .redirectErrorStream(true).start();
        String out = new String(check.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(check.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(check.exitValue()).as(app + (postgres ? " on postgres" : " on eventsourcingdb") + ":\n" + out).isZero();
        assertThat(out).contains("0 errors");
    }
}
