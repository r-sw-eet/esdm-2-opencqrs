package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

/** Running an app in production: its secrets, its start, its stop, a worker that is gone, a store that is away. */
class OperationsTest {

    @TempDir
    private Path folder;

    /** Everything a worker prepares before an api may answer. */
    private static void prepare(GeneratedApp app, Stores stores) {
        app.ask(stores.env(), Map.of(), "beans(); positions(); return 1;");
    }

    private static Map<String, String> env(Stores stores, String... more) {
        Map<String, String> env = stores.env();
        for (int i = 0; i < more.length; i += 2) {
            env.put(more[i], more[i + 1]);
        }
        return env;
    }

    private static String eventStoreName(boolean postgres) {
        return postgres ? "POSTGRES_URL" : "ESDB_URL";
    }

    /** The URL of a store with the port of a proxy in place of its own. */
    private static String through(BrokenWire wire, String url) {
        return url.replaceFirst(":\\d+(?=/|$)", ":" + wire.port());
    }

    private static Map<String, Object> company(String id) {
        return Map.of("id", id, "name", "Firma", "email", "a@example.org");
    }

    // ---- the compose files --------------------------------------------------------------------------------------

    private record Run(int code, String out, String all) {}

    private static Run docker(Path directory, Map<String, String> env, List<String> arguments) {
        try {
            List<String> command = new ArrayList<>(List.of("docker", "compose"));
            command.addAll(arguments);
            Path out = Files.createTempFile(directory, "out", ".txt");
            Path err = Files.createTempFile(directory, "err", ".txt");
            ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile()).redirectOutput(out.toFile()).redirectError(err.toFile());
            builder.environment().keySet().removeAll(Set.of("ESDB_API_TOKEN", "POSTGRES_PASSWORD"));
            builder.environment().putAll(env);
            int code = builder.start().waitFor();
            return new Run(code, Files.readString(out), Files.readString(out) + Files.readString(err));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Map<String, Object>> services(Path directory, Map<String, String> env, String... arguments) {
        List<String> all = new ArrayList<>(List.of(arguments));
        all.addAll(List.of("config", "--format", "json"));
        Run config = docker(directory, env, all);
        assertThat(config.code()).as(config.all()).isZero();
        return (Map<String, Map<String, Object>>) Family.JSON.readValue(config.out(), Map.class).get("services");
    }

    private static Map<String, Object> ports(Map<String, Map<String, Object>> services) {
        Map<String, Object> out = new LinkedHashMap<>();
        services.forEach((name, service) -> out.put(name, service.get("ports") instanceof List<?> ports
                ? ports.stream().map(Vectors::object).map(port -> port.getOrDefault("host_ip", "*") + ":" + port.get("target")).toList() : List.of()));
        return out;
    }

    // blueprint-test: R11-23.compose-needs-its-secret
    @Test
    void composeNeedsItsSecret() {
        for (boolean postgres : VectorsTest.TARGETS) {
            Path app = GeneratedApp.of("library", postgres).directory.resolve("app");
            String name = postgres ? "POSTGRES_PASSWORD" : "ESDB_API_TOKEN";
            String secret = UUID.randomUUID() + "-" + UUID.randomUUID();
            String project = (Containers.PREFIX + "c" + UUID.randomUUID().toString().substring(0, 8)).toLowerCase(java.util.Locale.ROOT);
            List<String> deployed = List.of("-p", project, "-f", "compose.yaml");
            java.util.function.BiFunction<Map<String, String>, List<String>, Run> up = (env, more) -> {
                List<String> arguments = new ArrayList<>(deployed);
                arguments.addAll(List.of("up", "-d", "--wait"));
                arguments.addAll(more);
                arguments.add("eventstore");
                return docker(app, env, arguments);
            };
            try {
                Run none = up.apply(Map.of(), List.of());
                assertThat(none.code()).as("it started").isNotZero();
                assertThat(none.all()).contains(name);
                assertThat(up.apply(Map.of(name, ""), List.of("--wait-timeout", "10")).code()).as("it started with an empty secret").isNotZero();
                Run given = up.apply(Map.of(name, secret), List.of());
                assertThat(given.code()).as(given.all()).isZero();

                var production = services(app, Map.of(name, secret), deployed.toArray(String[]::new));
                assertThat(ports(production)).isEqualTo(Map.of("eventstore", List.of(), "readstore", List.of(), "api", List.of("*:8080"), "worker", List.of()));
                var local = services(app, Map.of(), "-p", project);
                assertThat(ports(local)).isEqualTo(Map.of("eventstore", List.of(postgres ? "127.0.0.1:5432" : "127.0.0.1:3000"), "readstore", List.of("127.0.0.1:27017"),
                        "api", List.of("127.0.0.1:8080"), "worker", List.of()));
                for (String role : List.of("api", "worker")) {
                    assertThat(Vectors.object(production.get(role).get("environment"))).containsEntry(name, secret);
                    assertThat(String.valueOf(Vectors.object(local.get(role).get("environment")).get(name))).matches(postgres ? "app" : "\\S{32,}");
                }
            } finally {
                List<String> down = new ArrayList<>(deployed);
                down.addAll(List.of("down", "-v", "--remove-orphans"));
                docker(app, Map.of(name, secret), down);
            }
        }
    }

    // blueprint-test: R11-23.empty-password-ends-the-app
    @Test
    void emptyPasswordEndsTheApp() {
        String container = Containers.PREFIX + "pg-trusts";
        GeneratedApp app = GeneratedApp.of("library", true);
        try (Stores read = Stores.readStore(true)) {
            String url = Containers.trustingPostgres(container, Containers.freePort());
            Map<String, String> env = read.env();
            env.putAll(Map.of("POSTGRES_URL", url, "POSTGRES_USER", "app", "POSTGRES_PASSWORD", "app"));
            app.ask(env, Map.of(), "beans(); positions(); return 1;");
            for (String role : List.of("api", "worker")) {
                try (BrokenWire wire = BrokenWire.relay(url)) {
                    env.putAll(Map.of("POSTGRES_URL", through(wire, url), "POSTGRES_PASSWORD", "", "APP_ROLE", role));
                    try (RunningApp running = app.start(env)) {
                        assertThat(running.exit(60)).as(running.output()).isEqualTo(78);
                        assertThat(running.output()).containsPattern("configuration error: eventStore: .*password");
                        assertThat(wire.sent.get()).as("pieces sent to the server").isZero();
                    }
                }
            }
        } finally {
            Containers.remove(container);
        }
    }

    // blueprint-test: R10-18.compose-is-safe-to-deploy
    // blueprint-test: R11-22.compose-waits-for-the-stop
    @Test
    @SuppressWarnings("unchecked")
    void composeIsSafeToDeploy() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("courses", postgres);
            String compose = app.files.get("compose.yaml");
            assertThat(compose).doesNotContain("DEV_CONSOLE");
            Map<String, Map<String, Object>> deployed = (Map<String, Map<String, Object>>) new Yaml().<Map<String, Object>>load(compose).get("services");
            for (String role : List.of("api", "worker")) {
                assertThat(deployed.get(role)).as(role).containsEntry("stop_grace_period", "15s");
            }
            var local = services(app.directory.resolve("app"), Map.of(), "-p", "w3x");
            local.forEach((name, service) -> {
                Object console = service.get("environment") instanceof Map<?, ?> set ? set.get("DEV_CONSOLE") : null;
                assertThat(console).as(name).isEqualTo(name.equals("api") ? "true" : null);
            });
        }
    }

    // blueprint-test: R7-12.one-token-for-store-app-and-healthcheck
    @Test
    void oneTokenForStoreAppAndHealthcheck() {
        var services = services(GeneratedApp.of("todo", false).directory.resolve("app"), Map.of(), "-p", "w3x");
        String token = String.valueOf(Vectors.object(services.get("api").get("environment")).get("ESDB_API_TOKEN"));
        assertThat(token.length()).isGreaterThanOrEqualTo(32);
        assertThat(Vectors.object(services.get("worker").get("environment"))).containsEntry("ESDB_API_TOKEN", token);
        assertThat(String.valueOf(services.get("eventstore").get("command"))).contains("--api-token=" + token);
        assertThat(String.valueOf(Vectors.object(services.get("eventstore").get("healthcheck")).get("test"))).contains(token);
    }

    // ---- the stop -----------------------------------------------------------------------------------------------

    // blueprint-test: R11-22.stored-commands-are-answered-on-a-stop
    @Test
    void storedCommandsAreAnsweredOnAStop() throws Exception {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("external-systems", postgres);
            try (Stores stores = Stores.fresh(postgres)) {
                prepare(app, stores);
                String url = stores.env().get(eventStoreName(postgres));
                try (BrokenWire wire = BrokenWire.relay(url);
                        RunningApp api = app.start(env(stores, "APP_ROLE", "api", eventStoreName(postgres), through(wire, url), "SERVER_TOMCAT_THREADS_MIN_SPARE", "2", "SERVER_TOMCAT_THREADS_MAX", "2")).ready()) {
                    wire.delay = 500;
                    Set<String> answered = ConcurrentHashMap.newKeySet();
                    List<Thread> clients = new ArrayList<>();
                    for (int c = 0; c < 40; c++) {
                        int client = c;
                        clients.add(Thread.startVirtualThread(() -> {
                            for (int n = 0; api.alive(); n++) {
                                String id = "c" + client + "-" + n;
                                try {
                                    if (api.post("/listing/list-company", company(id)).status() == 200) {
                                        answered.add(id);
                                    }
                                } catch (RuntimeException lost) {
                                    Wait.pause(20);
                                }
                            }
                        }));
                    }
                    Wait.until(150, api::output, () -> answered.size() > 60);
                    api.signal("TERM");
                    assertThat(api.exit(30)).as(api.output()).isZero();
                    for (Thread client : clients) {
                        client.join();
                    }
                    List<?> stored = (List<?>) app.ask(stores.env(), Map.of(), "return store().recent(100_000).stream().map(event -> event.get(\"aggregate_id\")).toList();");
                    assertThat(stored).hasSizeGreaterThan(60);
                    assertThat(stored.stream().filter(id -> !answered.contains(id)).toList()).as("stored and never answered").isEmpty();
                }
            }
        }
    }

    // blueprint-test: R11-22.stop-ends-at-its-deadline
    @Test
    void stopEndsAtItsDeadline() throws Exception {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("external-systems", postgres);
            try (Stores stores = Stores.fresh(postgres)) {
                prepare(app, stores);
                try (RunningApp api = app.start(env(stores, "APP_ROLE", "api")).ready(); Socket slow = new Socket(InetAddress.getLoopbackAddress(), api.port)) {
                    slow.getOutputStream().write("POST /listing/list-company HTTP/1.1\r\nhost: x\r\ncontent-length: 50\r\n\r\n{".getBytes(StandardCharsets.US_ASCII));
                    Wait.pause(300);
                    long start = System.nanoTime();
                    api.signal("TERM");
                    assertThat(api.exit(30)).as(api.output()).isZero();
                    assertThat((System.nanoTime() - start) / 1_000_000).isBetween(7_500L, 15_000L);
                }
            }
        }
    }

    /** Catches a process that ignores its SIGTERM, or is killed by Docker, because a store does not answer. */
    @Test
    void aStopEndsWithEveryStoreInEveryState() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("library", postgres);
            for (String role : List.of("api", "worker", "all")) {
                for (String silent : List.of("none", "readStore", "eventStore")) {
                    try (Stores stores = Stores.fresh(postgres); BrokenWire events = BrokenWire.relay(stores.env().get(eventStoreName(postgres)));
                            BrokenWire rows = BrokenWire.relay(stores.env().get("MONGO_URL"))) {
                        prepare(app, stores);
                        Map<String, String> env = env(stores, "APP_ROLE", role, "MONGO_URL", through(rows, stores.env().get("MONGO_URL")),
                                eventStoreName(postgres), through(events, stores.env().get(eventStoreName(postgres))));
                        try (RunningApp running = app.start(env)) {
                            running.awaitOutput(role.equals("api") ? "Started Application" : "worker runs", 90);
                            Wait.pause(1_500);
                            events.silent = silent.equals("eventStore");
                            rows.silent = silent.equals("readStore");
                            Wait.pause(1_500);
                            long start = System.nanoTime();
                            running.signal("TERM");
                            assertThat(running.exit(40)).as(role + ", silent: " + silent + "\n" + running.output()).isZero();
                            assertThat((System.nanoTime() - start) / 1_000_000).as(role + ", silent: " + silent + "\n" + running.output())
                                    .isLessThan(silent.equals("none") ? 8_000L : 15_000L);
                        }
                    }
                }
            }
        }
    }

    /** Catches a process that ignores its SIGTERM for as long as its boot waits for a store. */
    @Test
    void aStopEndsABootThatWaitsForAStore() {
        for (boolean postgres : VectorsTest.TARGETS) {
            for (String role : List.of("api", "worker")) {
                try (Stores stores = Stores.fresh(postgres);
                        RunningApp running = GeneratedApp.of("library", postgres).start(env(stores, "APP_ROLE", role, "MONGO_URL", "mongodb://127.0.0.1:1/"))) {
                    running.awaitOutput("waiting for readStore", 90);
                    running.signal("TERM");
                    assertThat(running.exit(8)).as(role + "\n" + running.output()).isZero();
                }
            }
        }
    }

    // ---- the start ----------------------------------------------------------------------------------------------

    // blueprint-test: R11-27.third-failure-at-boot-ends-the-process
    @Test
    void thirdFailureAtBootEndsTheProcess() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                stores.database.createCollection("derived_fields", new com.mongodb.client.model.CreateCollectionOptions()
                        .validationOptions(new com.mongodb.client.model.ValidationOptions().validator(new Document("never", 1))));
                try (RunningApp worker = GeneratedApp.of("search", postgres).start(env(stores, "APP_ROLE", "worker"))) {
                    assertThat(worker.exit(120)).as(worker.output()).isEqualTo(1);
                    assertThat(worker.output().split("waiting for readStore rows", -1)).as(worker.output()).hasSize(3);
                    assertThat(worker.output()).contains("boot failed: readStore rows: ").contains("Document failed validation");
                }
            }
        }
    }

    // blueprint-test: R11-27.outage-at-any-step-is-waited-out
    @Test
    void outageAtAnyStepIsWaitedOut() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("library", postgres);
            try (Stores stores = Stores.fresh(postgres); BrokenWire wire = BrokenWire.relay(stores.env().get("MONGO_URL"))) {
                java.util.concurrent.atomic.AtomicInteger left = new java.util.concurrent.atomic.AtomicInteger(3);
                wire.cuts = text -> text.matches("(?s).*(insert|update|findAndModify)\\x00.\\x00\\x00\\x00subscriptions\\x00.*") && left.getAndDecrement() > 0;
                try (RunningApp worker = app.start(env(stores, "APP_ROLE", "worker", "MONGO_URL", through(wire, stores.env().get("MONGO_URL"))))) {
                    int all = ((List<?>) app.ask(Map.of(), Map.of(), "return SubscriptionIds.ALL;")).size();
                    Wait.until(60, worker::output, () -> stores.database.getCollection("subscriptions").countDocuments(new Document("state", "running")) == all);
                    assertThat(left.get()).as("writes that were cut").isLessThanOrEqualTo(0);
                    assertThat(worker.output()).contains("waiting for start positions");
                    assertThat(worker.alive()).isTrue();
                }
            }
        }
    }

    // blueprint-test: R11-30.part-that-cannot-serve-ends-the-process
    @Test
    void partThatCannotServeEndsTheProcess() throws IOException {
        try (ServerSocket taken = new ServerSocket(0)) {
            for (boolean postgres : VectorsTest.TARGETS) {
                GeneratedApp app = GeneratedApp.of("search", postgres);
                try (Stores stores = Stores.fresh(postgres)) {
                    prepare(app, stores);
                    for (String threads : List.of("1", "2")) {
                        try (RunningApp api = app.start(env(stores, "APP_ROLE", "api", "HTTP_PORT", String.valueOf(taken.getLocalPort()),
                                "SERVER_TOMCAT_THREADS_MIN_SPARE", threads, "SERVER_TOMCAT_THREADS_MAX", threads))) {
                            assertThat(api.exit(90)).as(api.output()).isEqualTo(1);
                        }
                    }
                }
            }
        }
    }

    // ---- a worker that is gone ----------------------------------------------------------------------------------

    // blueprint-test: R11-28.silent-worker-is-degraded
    @Test
    void silentWorkerIsDegraded() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("search", postgres);
            try (Stores stores = Stores.fresh(postgres)) {
                String since = "{'id': 'worker', 'since': true, 'error': 'no heartbeat for 60 s'}";
                Drivers.answers(app, stores.env(), Map.of(), "[[200, 'OK', 'OK', []], [200, 'OK', 'OK', []], [200, 'DEGRADED', 'OK', [" + since + "]]]", """
                        web();
                        positions();
                        var beats = database().getCollection("heartbeats");
                        beats.deleteMany(new Document());
                        List<Object> out = new ArrayList<>();
                        for (int age : List.of(0, 50, 70)) {
                            if (age > 0) {
                                beats.replaceOne(new Document("_id", "worker"), new Document("at", new Date(System.currentTimeMillis() - age * 1_000)),
                                        new com.mongodb.client.model.ReplaceOptions().upsert(true));
                            }
                            Answered health = get("/health");
                            Map<String, Object> status = (Map<String, Object>) health.body().get("status");
                            List<Object> degraded = new ArrayList<>();
                            for (Object entry : (List<?>) health.body().get("degraded")) {
                                Map<String, Object> one = new TreeMap<>((Map<String, Object>) entry);
                                one.put("since", java.time.Instant.parse(String.valueOf(one.get("since"))).toEpochMilli() == beats.find().first().getDate("at").getTime());
                                degraded.add(one);
                            }
                            out.add(List.of(health.status(), status.get("worker"), status.get("subscriptions"), degraded));
                        }
                        return out;""");
                RunningApp.Ended ops = app.ops(stores.env(), "status");
                assertThat(ops.code()).as(ops.toString()).isEqualTo(1);
                assertThat(Vectors.object(Vectors.object(ops.json()).get("status"))).containsEntry("worker", "DEGRADED").containsEntry("subscriptions", "OK");
                assertThat(String.valueOf(Vectors.object(ops.json()).get("degraded"))).contains("no heartbeat for 60 s");
            }
        }
    }

    private static Date beat(Stores stores) {
        Document beat = stores.database.getCollection("heartbeats").find(new Document("_id", "worker")).first();
        return beat == null ? null : beat.getDate("at");
    }

    private static Date nextBeat(Stores stores, RunningApp worker, Date last) {
        Wait.until(90, () -> "no beat after " + last + "\n" + worker.output(), () -> beat(stores) != null && !beat(stores).equals(last));
        return beat(stores);
    }

    // blueprint-test: R11-28.worker-beats-in-the-read-store
    @Test
    void workerBeatsInTheReadStore() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres); RunningApp worker = GeneratedApp.of("search", postgres).start(env(stores, "APP_ROLE", "worker"))) {
                Date first = nextBeat(stores, worker, null);
                assertThat(nextBeat(stores, worker, first).getTime() - first.getTime()).isBetween(8_000L, 30_000L);
            }
        }
    }

    // blueprint-test: R11-28.worker-beats-during-the-upgrade
    @Test
    void workerBeatsDuringTheUpgrade() throws IOException {
        String run = "    public void run(List<ReadModel> models) {\n";
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.patched("search", postgres, new GeneratedApp.Edit("support/Upgrade.java", run, run + """
                            while (!java.nio.file.Files.exists(java.nio.file.Path.of(System.getenv("RELEASE")))) {
                                java.util.concurrent.locks.LockSupport.parkNanos(20_000_000);
                            }
                    """));
            Path release = folder.resolve("release-" + postgres);
            try (Stores stores = Stores.fresh(postgres)) {
                Map<String, String> env = env(stores, "APP_ROLE", "worker", "RELEASE", release.toString(), "OPS_HEARTBEAT", folder.resolve("beat-" + postgres).toString());
                try (RunningApp worker = app.start(env)) {
                    Date second = nextBeat(stores, worker, nextBeat(stores, worker, null));
                    stores.append("/company/c1", "directory.company.listed", Family.JSON.readValue("""
                            {"id":"c1","slug":"c1","name":"Firma","city":"Olda","district":"ML","branchCodes":[],"branchTitles":[],"description":"",
                             "lat":51.0,"lng":-13.0,"listedOn":"2026-01-01"}""", Map.class));
                    nextBeat(stores, worker, second);
                    assertThat(app.ops(env, "status", "--alive").code()).isZero();
                    var subscriptions = stores.database.getCollection("subscriptions");
                    assertThat(stores.database.getCollection("rm_companies").countDocuments() + subscriptions.countDocuments()).as("rows and cursors").isZero();
                    Files.createFile(release);
                    worker.awaitOutput("worker runs", 60);
                    Wait.until(30, worker::output, () -> stores.database.getCollection("rm_companies").countDocuments() == 1
                            && subscriptions.countDocuments() > 0 && subscriptions.countDocuments(new Document("state", new Document("$ne", "running"))) == 0);
                }
            }
        }
    }

    // blueprint-test: R11-29.worker-that-stands-still-ends-itself
    @Test
    @Tag("full")
    void workerThatStandsStillEndsItself() {
        String runs = "        log.info(\"worker runs {} subscriptions\", definitions.size());\n";
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.patched("search", postgres, new GeneratedApp.Edit("support/Worker.java", runs, runs + """
                            Thread.ofPlatform().daemon().start(() -> {
                                java.util.concurrent.locks.LockSupport.parkNanos(3_000_000_000L);
                                log.info("it stands");
                                for (int n = 0; n < Runtime.getRuntime().availableProcessors() * 2; n++) {
                                    Thread.startVirtualThread(() -> {
                                        while (true) {
                                            Thread.onSpinWait();
                                        }
                                    });
                                }
                            });
                    """));
            try (Stores stores = Stores.fresh(postgres); RunningApp worker = app.start(env(stores, "APP_ROLE", "worker"))) {
                worker.awaitOutput("it stands", 90);
                long start = System.nanoTime();
                assertThat(worker.exit(95)).as(worker.output()).isNotZero();
                assertThat((System.nanoTime() - start) / 1_000_000).isBetween(25_000L, 90_000L);
                assertThat(worker.output()).contains("stood still");
            }
        }
    }

    // ---- large rows ---------------------------------------------------------------------------------------------

    /** The search app pages beside its facets, the directory app without any; both must get past one document of the store. */
    private static void largeRows(String example, int rows) {
        boolean search = example.equals("search");
        StringBuilder all = new StringBuilder();
        for (int n = 0; n < rows; n++) {
            all.append(n == 0 ? "" : ", ").append(n);
        }
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Drivers.answers(GeneratedApp.of(example, postgres), stores.env(), Map.of("rows", rows, "large", search ? "description" : "slug", "queries",
                                search ? List.of("pageSize=50", "pageSize=50&near=51,7&sort=distance", "pageSize=2&page=2") : List.of("pageSize=50", "pageSize=2&page=2")),
                        ("[[200, %1$d, [%2$s], true], " + (search ? "[200, %1$d], " : "") + "[200, %1$d, [2, 3], true]]").formatted(rows, all), """
                        web();
                        positions();
                        var rows = database().getCollection("rm_companies");
                        int size = 4 * 1_048_576;
                        for (int n = 0; n < (int) input.get("rows"); n++) {
                            rows.insertOne(new Document("_id", "c%03d".formatted(n)).append("id", "c%03d".formatted(n)).append("name", "Firma").append("city", "Hamm")
                                    .append((String) input.get("large"), "x".repeat(size)).append("_position", (long) n).append("_sort", new Document()));
                        }
                        List<Object> out = new ArrayList<>();
                        for (String query : (List<String>) input.get("queries")) {
                            Answered answer = get("/listing/find-companies?" + query);
                            if (answer.status() != 200) {
                                out.add(List.of(answer.status(), answer.body()));
                                continue;
                            }
                            List<Map<String, Object>> items = (List<Map<String, Object>>) answer.body().get("items");
                            out.add(query.contains("near") ? List.of(200, answer.body().get("total"))
                                    : List.of(200, answer.body().get("total"), items.stream().map(item -> Integer.parseInt(((String) item.get("id")).substring(1))).toList(),
                                            items.stream().allMatch(item -> ((String) item.get(input.get("large"))).length() == size && !item.containsKey("_position"))));
                        }
                        return out;""");
            }
        }
    }

    // blueprint-test: R11-25.page-of-large-rows-answers
    @Test
    void pageOfLargeRowsAnswers() {
        largeRows("search", 5);
        largeRows("directory", 5);
    }

    // blueprint-test: R11-25.page-of-large-rows-answers
    @Test
    @Tag("full")
    void pageOfMoreThan100MegabytesAnswers() {
        largeRows("search", 28);
        largeRows("directory", 28);
    }

    // blueprint-test: R11-26.vocabulary-above-16-mb-starts
    @Test
    void vocabularyAbove16MbStarts() {
        Drivers.fresh("search", "[20000, 20000]", """
                beans();
                var rows = database().getCollection("rm_companies");
                for (int n = 0; n < 200; n++) {
                    StringBuilder text = new StringBuilder();
                    for (int w = 0; w < 100; w++) {
                        StringBuilder word = new StringBuilder();
                        for (int left = n * 100 + w; word.length() < 6; left /= 26) {
                            word.append((char) ('a' + left % 26));
                        }
                        text.append(word).append("x".repeat(994)).append(' ');
                    }
                    rows.insertOne(new Document("_id", "c" + n).append("id", "c" + n).append("name", text.toString()).append("_position", 1L));
                }
                var words = database().getCollection("rm_companies_vocabulary");
                var strings = new Document("_id", new Document("$type", "string"));
                List<Object> out = new ArrayList<>();
                database().getCollection(Upgrade.MARKS).deleteMany(new Document());
                new Upgrade(database()).run(ReadModels.ALL);
                out.add(words.countDocuments(strings));
                words.deleteMany(new Document());
                new Upgrade(database()).run(ReadModels.ALL);
                out.add(words.countDocuments(strings));
                return out;""");
    }
}
