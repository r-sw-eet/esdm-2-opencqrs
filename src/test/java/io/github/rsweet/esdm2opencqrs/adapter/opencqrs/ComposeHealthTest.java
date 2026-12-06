package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.yaml.snakeyaml.Yaml;

/** Catches a plain depends_on list: the api booted while a store still refused connections. */
class ComposeHealthTest {

    static List<Arguments> stacks() {
        return Stream.of("todo", "external-systems")
                .flatMap(app -> Stream.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())
                        .map(adapter -> Arguments.of(app, Named.of(adapter.name(), adapter))))
                .toList();
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("stacks")
    void everyAppServiceWaitsForHealthyStores(String app, OpenCqrsAdapter adapter) {
        var model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", app, "model")));
        assertStoresHealthyBeforeApp(adapter.generate(model, new LinkedHashMap<>()).files().get("compose.yaml"));
    }

    @Test
    void theReferenceAppWaitsTheSameWay() throws IOException {
        assertStoresHealthyBeforeApp(Files.readString(Path.of("reference/todo/compose.yaml")));
    }

    /** Catches an api that stays down for good after it exits: a store out of reach at its boot ends the process. */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("stacks")
    void everyAppServiceComesBackAfterItExits(String app, OpenCqrsAdapter adapter) {
        var model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", app, "model")));
        assertAppServicesRestart(adapter.generate(model, new LinkedHashMap<>()).files().get("compose.yaml"));
    }

    @Test
    void theReferenceAppComesBackTheSameWay() throws IOException {
        assertAppServicesRestart(Files.readString(Path.of("reference/todo/compose.yaml")));
    }

    /** Catches app containers without the family limit or an api nobody probes: every app gets 2 CPUs and 1 GiB. */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("stacks")
    @SuppressWarnings("unchecked")
    void everyAppContainerHasTheFamilyLimitAndAHealthcheck(String app, OpenCqrsAdapter adapter) {
        var model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", app, "model")));
        Map<String, Object> files = new LinkedHashMap<>(adapter.generate(model, new LinkedHashMap<>()).files());
        Map<String, Object> compose = new Yaml().load((String) files.get("compose.yaml"));
        Map<String, Object> services = (Map<String, Object>) compose.get("services");
        for (String role : List.of("api", "worker")) {
            Map<String, Object> service = (Map<String, Object>) services.get(role);
            assertThat(service).as(role).containsEntry("cpus", "2").containsEntry("mem_limit", "1g");
            Map<String, Object> check = (Map<String, Object>) service.get("healthcheck");
            assertThat(check).as(role + " healthcheck").isNotNull().containsEntry("interval", "30s").containsEntry("timeout", "5s")
                    .containsEntry("retries", 3).containsEntry("start_period", "120s").containsEntry("start_interval", "1s");
        }
        assertThat(((Map<String, Object>) ((Map<String, Object>) services.get("api")).get("healthcheck")).get("test"))
                .asString().contains("/health");
        String readStore = files.entrySet().stream().filter(file -> file.getKey().endsWith("/config/ReadStoreConfiguration.java"))
                .map(file -> (String) file.getValue()).findFirst().orElse("");
        assertThat(readStore).as("the read-store pool, named").contains("MONGO_POOL = 100").contains("maxSize(MONGO_POOL)");
        assertThat(readStore).as("the read-store pool, bounded: a socket killed mid-call must not park its caller "
                + "for the driver's two-minute pool wait (the r4 kill-window stall)")
                .contains("maxWaitTime(5, java.util.concurrent.TimeUnit.SECONDS)")
                .contains("minSize(10)")
                .contains("maxConnecting(50)")
                .contains("maxConnectionLifeTime(5, java.util.concurrent.TimeUnit.SECONDS)")
                .contains("maintenanceFrequency(1, java.util.concurrent.TimeUnit.SECONDS)")
                .contains("readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)")
                .contains("connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)");
    }

    /** Catches two roles built as two images: the api and the worker could run different code after a rebuild of one. */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("stacks")
    @SuppressWarnings("unchecked")
    void everyRoleRunsTheSameImage(String app, OpenCqrsAdapter adapter, @org.junit.jupiter.api.io.TempDir Path work)
            throws IOException, InterruptedException {
        var model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", app, "model")));
        String compose = adapter.generate(model, new LinkedHashMap<>()).files().get("compose.yaml");
        Map<String, Map<String, Object>> services = (Map<String, Map<String, Object>>) new Yaml().<Map<String, Object>>load(compose)
                .get("services");
        List<String> built = services.entrySet().stream().filter(e -> e.getValue().containsKey("build")).map(Map.Entry::getKey).toList();
        assertThat(built).containsExactlyInAnyOrder("api", "worker");
        for (String role : built) {
            assertThat(services.get(role)).as(role).containsEntry("build", ".");
            assertThat(String.valueOf(services.get(role).get("image"))).as(role).matches("\\$\\{COMPOSE_PROJECT_NAME:-[a-z0-9-]+}-app");
        }
        assertThat(services.get("worker").get("image")).as("one tag for both roles").isEqualTo(services.get("api").get("image"));

        Files.writeString(work.resolve("compose.yaml"), compose);
        Process config = new ProcessBuilder("docker", "compose", "-p", "w3x", "-f", work.resolve("compose.yaml").toString(),
                "config", "--images").directory(work.toFile()).redirectErrorStream(true).start();
        String images = new String(config.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(config.waitFor()).as(images).isZero();
        assertThat(images.lines().filter(line -> line.endsWith("-app")).distinct().toList()).as(images).containsExactly("w3x-app");
    }

    /** Catches a store that stays down after it exits, taking the app's writes and reads with it. */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("stacks")
    void everyLongRunningServiceComesBackAndKeepsItsData(String app, OpenCqrsAdapter adapter) {
        var model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", app, "model")));
        assertServicesRestartOnKeptData(adapter.generate(model, new LinkedHashMap<>()).files().get("compose.yaml"));
    }

    @Test
    void theReferenceAppKeepsItsDataTheSameWay() throws IOException {
        assertServicesRestartOnKeptData(Files.readString(Path.of("reference/todo/compose.yaml")));
    }

    /**
     * Every service restarts, every store keeps its data in a named volume (an event store that forgot its
     * events on a restart would leave every cursor ahead of it), and every probe has the family's cadence.
     */
    @SuppressWarnings("unchecked")
    private static void assertServicesRestartOnKeptData(String compose) {
        Map<String, Object> stack = new Yaml().<Map<String, Object>>load(compose);
        Map<String, Map<String, Object>> services = (Map<String, Map<String, Object>>) stack.get("services");
        Map<String, Object> volumes = (Map<String, Object>) stack.get("volumes");
        services.forEach((name, service) -> {
            assertThat(service).as(name).containsEntry("restart", "unless-stopped");
            // The app's own services are built here and keep nothing; the stores run published images.
            if (!service.containsKey("image") || service.containsKey("build")) {
                return;
            }
            List<String> mounts = (List<String>) service.get("volumes");
            assertThat(mounts).as(name + " keeps its data in a volume").isNotNull().hasSize(1);
            assertThat(volumes).as(name + " mounts a named volume").containsKey(mounts.getFirst().split(":")[0]);
            assertThat(String.valueOf(service.get("command"))).as(name).doesNotContain("temporary");
            assertThat((Map<String, Object>) service.get("healthcheck")).as(name + " probe cadence")
                    .containsEntry("interval", "30s").containsEntry("timeout", "5s").containsEntry("retries", 3)
                    .containsEntry("start_period", "120s").containsEntry("start_interval", "1s");
        });
        String esdb = services.entrySet().stream()
                .filter(e -> String.valueOf(e.getValue().get("image")).startsWith("thenativeweb/eventsourcingdb"))
                .map(Map.Entry::getKey).findFirst().orElse(null);
        if (esdb != null) {
            // EventSourcingDB refuses a shorter token once its data directory is kept.
            String token = ((List<String>) services.get(esdb).get("command")).stream()
                    .filter(argument -> argument.startsWith("--api-token=")).findFirst().orElseThrow().substring("--api-token=".length());
            assertThat(token.length()).as("api token length").isGreaterThanOrEqualTo(32);
            assertThat(((Map<String, Object>) services.get("api").get("environment"))).containsEntry("ESDB_API_TOKEN", token);
            assertThat(((List<String>) ((Map<String, Object>) services.get(esdb).get("healthcheck")).get("test"))).contains(token);
        }
    }

    @SuppressWarnings("unchecked")
    private static void assertAppServicesRestart(String compose) {
        Map<String, Map<String, Object>> services = (Map<String, Map<String, Object>>) new Yaml().<Map<String, Object>>load(compose).get("services");
        List<String> apps = services.entrySet().stream().filter(e -> e.getValue().containsKey("build")).map(Map.Entry::getKey).toList();
        assertThat(apps).isNotEmpty();
        for (String app : apps) {
            assertThat(services.get(app)).as(app).containsEntry("restart", "unless-stopped");
        }
    }

    @SuppressWarnings("unchecked")
    private static void assertStoresHealthyBeforeApp(String compose) {
        Map<String, Map<String, Object>> services = (Map<String, Map<String, Object>>) new Yaml().<Map<String, Object>>load(compose).get("services");
        List<String> stores = services.entrySet().stream()
                .filter(e -> e.getValue().containsKey("image") && !e.getValue().containsKey("build")).map(Map.Entry::getKey).toList();
        assertThat(stores).isNotEmpty();
        for (String store : stores) {
            Map<String, Object> healthcheck = (Map<String, Object>) services.get(store).get("healthcheck");
            assertThat(healthcheck).as(store + " healthcheck").isNotNull().containsKey("test");
        }
        services.forEach((name, service) -> {
            if (!service.containsKey("build")) {
                return;
            }
            assertThat(service.get("depends_on")).as(name + " depends_on carries conditions").isInstanceOf(Map.class);
            Map<String, Map<String, Object>> depends = (Map<String, Map<String, Object>>) service.get("depends_on");
            for (String store : stores) {
                assertThat(depends).as(name + " waits for " + store).containsKey(store);
                assertThat(depends.get(store)).as(name + " waits for " + store).containsEntry("condition", "service_healthy");
            }
        });
    }
}
