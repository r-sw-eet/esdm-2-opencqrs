package io.github.rsweet.esdm2opencqrs.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.adapter.opencqrs.OpenCqrsAdapter;
import io.github.rsweet.esdm2opencqrs.adapter.opencqrs.OpenCqrsPostgresAdapter;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** The runner's compose override merged by Docker Compose onto a two-role app: what each service ends up with. */
class ComposeOverrideTest {

    /** Catches mock wiring given to the api only: the worker's outbound calls never reached the mocks. */
    @Test
    @SuppressWarnings("unchecked")
    void everyBuiltRoleReachesTheMocksAndOnlyTheApiIsPublished(@TempDir Path work) throws Exception {
        Wiring wiring = Wiring.load(Path.of("examples/external-systems/external-systems"));
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            var model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/external-systems/model")));
            Map<String, Object> options = new LinkedHashMap<>();
            options.put("wiring", wiring);
            String compose = adapter.generate(model, options).files().get("compose.yaml");

            ConformanceRunner runner = new ConformanceRunner(adapter, Path.of("."), 18890, false);
            Method override = ConformanceRunner.class.getDeclaredMethod("composeOverride", String.class, Wiring.class);
            override.setAccessible(true);
            Path dir = Files.createDirectories(work.resolve(adapter.name()));
            Files.writeString(dir.resolve("compose.yaml"), compose);
            Files.writeString(dir.resolve("override.yaml"), (String) override.invoke(runner, compose, wiring));

            Process config = new ProcessBuilder("docker", "compose", "-p", "w3x", "-f", "compose.yaml", "-f", "override.yaml",
                    "config", "--format", "json").directory(dir.toFile()).start();
            String out = new String(config.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String err = new String(config.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(config.waitFor()).as(err).isZero();
            Map<String, Map<String, Object>> services = (Map<String, Map<String, Object>>) JsonMapper.builder().build()
                    .readValue(out, Map.class).get("services");

            for (String role : List.of("api", "worker")) {
                Map<String, Object> service = services.get(role);
                assertThat(String.valueOf(service.get("extra_hosts"))).as(adapter.name() + " " + role).contains("host.docker.internal");
                assertThat(String.valueOf(service.get("environment"))).as(adapter.name() + " " + role)
                        .contains("http://host.docker.internal:18899");
            }
            services.forEach((name, service) -> {
                if (!service.containsKey("build")) {
                    assertThat(service).as(name + " gets no mock wiring").doesNotContainKey("extra_hosts");
                }
                List<Map<String, Object>> ports = (List<Map<String, Object>>) service.get("ports");
                if (name.equals("api")) {
                    assertThat(ports).hasSize(1);
                    assertThat(String.valueOf(ports.getFirst().get("published"))).isEqualTo("18890");
                } else {
                    assertThat(ports == null ? List.of() : ports).as(name + " publishes nothing").isEmpty();
                }
            });
        }
    }
}
