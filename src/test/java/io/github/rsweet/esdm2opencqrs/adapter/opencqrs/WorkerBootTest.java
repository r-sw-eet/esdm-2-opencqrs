package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * 1001 M16 boot and worker life on the emitted runtime, in a child JVM where an exit code is real: the role, the
 * read store probe, the heartbeat of a worker whose feed ended.
 */
class WorkerBootTest {

    private static final String SECURED = "w3-opencqrs-t-mongo-auth";
    private static final int SECURED_PORT = Containers.freePort();

    private static final String PRINTING_LOGGER = "package org.slf4j; public final class LoggerFactory {"
            + " public static Logger getLogger(Class<?> c) { return new Logger() {"
            + " public void info(String f, Object... a) {} public void debug(String f, Object... a) {}"
            + " public void warn(String f, Object... a) { System.out.println(line(f, a)); }"
            + " public void error(String f, Object... a) { System.out.println(line(f, a)); } }; }"
            + " static String line(String f, Object... a) { for (Object x : a) { f = f.replaceFirst(\"\\\\{}\","
            + " java.util.regex.Matcher.quoteReplacement(String.valueOf(x))); } return f; } }";

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.nio.file.*;
            import java.util.*;
            public final class Boot {
                public static void main(String[] args) throws Exception {
                    switch (args[0]) {
                        case "role" -> System.out.println("role " + Roles.atBoot());
                        case "feed" -> {
                            Subscription.Definition dead = new Subscription.Definition() {
                                public String id() { return "policy_dead_1"; }
                                public Subscription.Start start() { return Subscription.Start.END; }
                                public Map<String, Class<?>> types() { return Map.of(); }
                                public Object key(Object event, Subscription.Event raw) { return null; }
                                public void handle(Object event, Subscription.Event raw) {}
                            };
                            // Without a status store the feed meets an error nothing inside it expects.
                            new Worker(List.of(dead), null, null, null, null, null).start();
                            Thread.sleep(3_000);
                            System.out.println("beat " + Files.exists(Path.of(Roles.HEARTBEAT)));
                            Thread.sleep(12_000);
                            System.out.println("still running");
                            System.exit(0);
                        }
                        case "boot" -> {
                            // A server that is no EventSourcingDB: a configuration error, the one failure that ends the boot.
                            var stranger = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
                            stranger.createContext("/", exchange -> {
                                exchange.sendResponseHeaders(200, 2);
                                exchange.getResponseBody().write("ok".getBytes());
                                exchange.close();
                            });
                            stranger.start();
                            Store store = new Store(java.net.URI.create("http://127.0.0.1:" + stranger.getAddress().getPort()), "token",
                                    tools.jackson.databind.json.JsonMapper.builder().build());
                            try {
                                new Worker(List.of(), store, null, null, null, null).afterPropertiesSet();
                            } catch (RuntimeException refused) {
                                System.out.println("boot refused");
                            }
                            System.out.println("beat " + Files.exists(Path.of(Roles.HEARTBEAT)));
                            stranger.stop(0);
                        }
                        default -> throw new IllegalArgumentException(args[0]);
                    }
                }
            }
            """;

    private static Path classes;
    private static InMemoryJava runtime;
    private static MongoClient client;

    @BeforeAll
    static void compile(@TempDir Path dir) throws IOException {
        runtime = RuntimeHarness.compile(false, Map.of("t.drive.Boot", DRIVE, "org.slf4j.LoggerFactory", PRINTING_LOGGER));
        classes = runtime.writeTo(dir);
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
            Containers.remove(SECURED);
        }
    }

    private record Ended(int code, String output) {}

    private static Ended child(Map<String, String> env, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classes + File.pathSeparator + System.getProperty("java.class.path"), "t.drive.Boot"));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().remove("APP_ROLE");
        builder.environment().putAll(env);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).as(output).isTrue();
        return new Ended(process.exitValue(), output);
    }

    /** Catches an unset APP_ROLE run as `all`: a missing variable must never start a silent third role. */
    @Test
    void anUnsetOrUnknownRoleEndsTheProcessWithTheUsageCode() throws IOException, InterruptedException {
        Ended unset = child(Map.of(), "role");
        assertThat(unset.code()).as(unset.output()).isEqualTo(64);
        assertThat(unset.output()).contains("APP_ROLE must be one of api, worker, all, got \"\"");

        Ended unknown = child(Map.of("APP_ROLE", "Worker"), "role");
        assertThat(unknown.code()).as(unknown.output()).isEqualTo(64);
        assertThat(unknown.output()).contains("got \"Worker\"");

        Ended worker = child(Map.of("APP_ROLE", "worker"), "role");
        assertThat(worker.code()).as(worker.output()).isZero();
        assertThat(worker.output()).contains("role worker");
    }

    /** Catches a main that reads the role only once Spring runs, after beans already decided on it. */
    @Test
    void theEmittedMainReadsTheRoleFirst() {
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            String main = RuntimeHarness.generate(adapter, "todo").get("src/main/java/app/todo/Application.java");
            assertThat(main).as(adapter.name()).contains("Roles.atBoot();\n        Telemetry.start(\"todo\");\n        SpringApplication application");
        }
    }

    /** Catches a feed that died while the heartbeat went on: `ops status --alive` stayed 0 and nothing restarted. */
    @Test
    void aFeedThatEndsStopsTheBeatAndEndsTheProcess(@TempDir Path dir) throws IOException, InterruptedException {
        Path beat = dir.resolve("alive");

        Ended ended = child(Map.of("APP_ROLE", "worker", "OPS_HEARTBEAT", beat.toString()), "feed");

        assertThat(ended.code()).as(ended.output()).isEqualTo(1);
        assertThat(ended.output()).contains("CRITICAL: The feed of policy_dead_1 ended").doesNotContain("still running");
        assertThat(beat).doesNotExist();
    }

    /** Catches a beat of an earlier run vouching for a worker that has not started its feeds yet. */
    @Test
    void aWorkerClearsAnEarlierBeatBeforeItProbes(@TempDir Path dir) throws IOException, InterruptedException {
        Path beat = Files.writeString(dir.resolve("alive"), "earlier run\n");

        Ended boot = child(Map.of("APP_ROLE", "worker", "OPS_HEARTBEAT", beat.toString()), "boot");

        assertThat(boot.output()).contains("boot refused").contains("configuration error: eventStore: ").contains("beat false");
    }

    /** Catches a read store probed with ping, which MongoDB answers without credentials. */
    @Test
    void theReadStoreProbeNeedsTheCredentials() {
        String url = Containers.securedMongo(SECURED, SECURED_PORT);
        client = MongoClients.create(url + "/?serverSelectionTimeoutMS=5000");
        MongoTemplate anonymous = new MongoTemplate(client, "app");
        assertThat(anonymous.executeCommand("{ping: 1}").get("ok")).as("ping passes without credentials").isNotNull();

        assertThatThrownBy(() -> runtime.call("t.support.Worker", "probeReadStore", anonymous))
                .satisfies(refused -> assertThat(runtime.call("t.support.Failure", "misconfigured", refused)).isEqualTo(true));
        try (MongoClient app = MongoClients.create("mongodb://app:app@127.0.0.1:" + SECURED_PORT + "/?serverSelectionTimeoutMS=5000")) {
            runtime.call("t.support.Worker", "probeReadStore", new MongoTemplate(app, "app"));
        }
    }

    /** Catches /health probing the read store with ping while boot uses the authenticated call. */
    @Test
    void healthProbesTheReadStoreTheWayBootDoes() {
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            String health = RuntimeHarness.generate(adapter, "todo").get("src/main/java/app/todo/config/HealthController.java");
            assertThat(health).as(adapter.name()).contains("Worker.probeReadStore(mongo)").doesNotContain("\"ping\"");
        }
    }
}
