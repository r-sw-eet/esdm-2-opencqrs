package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * 1002 section 11 and D4 on PostgreSQL: the pool waits for a connection less long than a feed page may take
 * (PG_CONNECT_TIMEOUT_MS below READ_DEADLINE_MS), so a refused password after boot surfaces as a configuration
 * error that halts at 3, not as an outage retried for ever.
 */
class PostgresPoolTest {

    private static final String PG = "w3-opencqrs-t-pg-pool";
    private static final String MONGO = "w3-opencqrs-t-mongo";
    private static final int PG_PORT = Containers.freePort();
    private static final int MONGO_PORT = Containers.freePort();

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.util.*;
            import javax.sql.DataSource;
            import org.springframework.data.mongodb.core.MongoTemplate;
            import org.springframework.data.mapping.callback.EntityCallbacks;
            import tools.jackson.databind.json.JsonMapper;
            public final class Drive {
                private static final JsonMapper JSON = JsonMapper.builder().build();
                public static void install() {
                    Failure.pause = millis -> Thread.sleep(Math.min(millis, 20));
                    Subscription.decoder = new RuntimeConfiguration().subscriptionDecoder(JSON);
                }
                public static Store store(DataSource commands, String url, String user, String password) {
                    return new Store(commands, Store.feedPool(url, user, password), JSON);
                }
                // The command pool as the app builds it.
                public static Store pooled(String url, String user, String password) {
                    return new Store(Store.commandPool(url, user, password), Store.feedPool(url, user, password), JSON);
                }
                public interface Call { Object run() throws Exception; }
                public static Map<String, Call> reads(Store store) {
                    Map<String, Call> reads = new LinkedHashMap<>();
                    reads.put("head", store::head);
                    reads.put("query", () -> store.query(List.of(new Store.Clause("todo.task.task-added", Map.of("id", "a")))));
                    reads.put("load", () -> store.load("/task/a"));
                    return reads;
                }
                public static String attempt(Call call) {
                    long start = System.nanoTime();
                    try {
                        call.run();
                        return "answered";
                    } catch (Throwable failure) {
                        return Failure.classify(failure) + " after "
                                + java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) + " s";
                    }
                }
                public static void append(DataSource dataSource, String type, String subject, Map<String, Object> payload) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("payload", payload);
                    data.put("nimbusMeta", Map.of());
                    new t.store.PostgresEventStoreClient(dataSource, JSON, java.time.Duration.ofMillis(50)).write(
                            List.of(new com.opencqrs.esdb.client.EventCandidate("https://t.io", subject, type, data)), List.of());
                }
                public static Thread run(Store store, com.mongodb.client.MongoClient client, String database) {
                    MongoTemplate mongo = new MongoTemplate(client, database);
                    mongo.setEntityCallbacks(EntityCallbacks.create(new RowPositions()));
                    Subscription subscription = new Subscription(new t.read.tasks.tasks.TasksProjector(mongo), store,
                            new Registry(mongo.getDb()), new Cursor(mongo.getDb()));
                    return Thread.ofPlatform().daemon().start(() -> {
                        try {
                            subscription.run();
                        } catch (InterruptedException stopped) {
                            // the worker stops
                        }
                    });
                }
            }
            """;

    private static String url;
    private static MongoClient client;
    private static MongoDatabase database;
    private static PGSimpleDataSource owner;
    private static InMemoryJava app;

    @BeforeAll
    static void start() throws Exception {
        url = Containers.postgres(PG, PG_PORT);
        owner = new PGSimpleDataSource();
        owner.setURL(url);
        owner.setUser("app");
        owner.setPassword("app");
        try (Connection connection = owner.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(PostgresBootstrap.schema());
            statement.execute("DROP ROLE IF EXISTS feeder");
            statement.execute("CREATE ROLE feeder LOGIN PASSWORD 'feeder-1'");
            statement.execute("GRANT SELECT ON eventstore TO feeder");
        }
        client = MongoClients.create(Containers.mongo(MONGO, MONGO_PORT));
        database = client.getDatabase("pgpool");
        database.drop();
        Map<String, String> todo = new OpenCqrsPostgresAdapter().generate(ModelFactory.create(DocumentLoader.loadDirectory(
                Path.of("examples", "todo", "model"))), new LinkedHashMap<>(Map.of("basePackage", "t"))).files();
        Map<String, String> extra = new LinkedHashMap<>();
        todo.forEach((path, code) -> {
            boolean wanted = path.matches("src/main/java/t/support/(EventSchemas|Rows|RowPositions|RuntimeConfiguration)\\.java")
                    || path.startsWith("src/main/java/t/write/tasks/task/events/")
                    || path.matches("src/main/java/t/read/tasks/tasks/Tasks(Row|Projector)\\.java");
            if (wanted) {
                extra.put(path.substring("src/main/java/".length(), path.length() - 5).replace('/', '.'), code);
            }
        });
        extra.put("t.drive.Drive", DRIVE);
        app = RuntimeHarness.compile(true, extra, Map.of("schema.sql", todo.get("src/main/resources/schema.sql")));
        app.call("t.drive.Drive", "install");
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        Containers.remove(PG);
        Containers.remove(MONGO);
    }

    private static Document status() {
        return database.getCollection("subscriptions").find(new Document("_id", "tasks_1")).first();
    }

    /** Catches a pool that waits longer for a connection than a feed page may take, so 28P01 reads as an outage. */
    @Test
    void aPasswordRefusedAfterBootHaltsTheFeedAtThreeAndNeverReadsAsAnOutage() throws Exception {
        Object store = app.call("t.drive.Drive", "store", owner, url, "feeder", "feeder-1");
        app.call("t.drive.Drive", "append", owner, "todo.task.task-added", "/task/a", Map.of("id", "a", "title", "one"));
        Thread runner = (Thread) app.call("t.drive.Drive", "run", store, client, "pgpool");
        try {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (database.getCollection("rm_tasks").countDocuments(new Document("_id", "a")) == 0) {
                assertThat(System.nanoTime()).as("the first event is projected").isLessThan(until);
                Thread.sleep(20);
            }
            try (Connection connection = owner.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("ALTER ROLE feeder PASSWORD 'feeder-2'");
                statement.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = 'feeder'");
            }
            app.call("t.drive.Drive", "append", owner, "todo.task.task-added", "/task/b", Map.of("id", "b", "title", "two"));

            Set<String> seen = new TreeSet<>();
            until = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            while (status() == null || !"halted".equals(status().getString("state"))) {
                Document now = status();
                if (now != null && now.getString("error") != null) {
                    seen.add(now.getString("state") + " " + now.getInteger("attempts") + ": " + now.getString("error"));
                }
                assertThat(System.nanoTime()).as("halted within 45 s, states seen " + seen + ", status " + status())
                        .isLessThan(until);
                Thread.sleep(10);
            }
            // An outage is retrying with nothing counted: only the terminated sessions (57P01) are one, never the login.
            assertThat(seen).as("never shown as an outage").noneMatch(entry -> entry.startsWith("retrying 0:")
                    && !entry.contains("terminating connection"));
            assertThat(status().getInteger("attempts")).isEqualTo(3);
            assertThat(status().getString("event_type")).isEqualTo("read-after");
            assertThat(status().getString("error")).contains("password authentication failed");
        } finally {
            runner.interrupt();
            runner.join(5_000);
        }
    }

    /** Catches the command pool left at the driver default: the app builds it from the runtime, ten connections. */
    @Test
    void theAppBuildsItsCommandPoolFromTheRuntime() {
        String configuration = RuntimeHarness.generate(new OpenCqrsPostgresAdapter(), "todo").entrySet().stream()
                .filter(file -> file.getKey().endsWith("/config/EventStoreConfiguration.java")).findFirst().orElseThrow().getValue();
        assertThat(configuration).contains("public DataSource dataSource(").contains("Store.commandPool(url, user, password)");
    }

    /** Catches a command-side read (boundary check, load) that waits for ever on a frozen database host. */
    @Test
    @SuppressWarnings("unchecked")
    void everyCommandReadOnAFrozenHostFailsAsAnOutageWithinTheReadDeadline() throws Exception {
        Object store = app.call("t.drive.Drive", "pooled", url, "app", "app");
        app.call("t.drive.Drive", "append", owner, "todo.task.task-added", "/task/a", Map.of("id", "a", "title", "one"));
        Map<String, Object> reads = (Map<String, Object>) app.call("t.drive.Drive", "reads", store);
        reads.forEach((name, call) -> assertThat(app.call("t.drive.Drive", "attempt", call)).as(name).isEqualTo("answered"));
        new ProcessBuilder("docker", "pause", PG).inheritIO().start().waitFor();
        try {
            Map<String, java.util.concurrent.CompletableFuture<Object>> outcomes = new LinkedHashMap<>();
            reads.forEach((name, call) -> outcomes.put(name, java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> app.call("t.drive.Drive", "attempt", call), java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor())));
            for (Map.Entry<String, java.util.concurrent.CompletableFuture<Object>> outcome : outcomes.entrySet()) {
                Object seen;
                try {
                    seen = outcome.getValue().get(16, TimeUnit.SECONDS);
                } catch (java.util.concurrent.TimeoutException late) {
                    seen = "still waiting after 16 s";
                }
                assertThat(String.valueOf(seen)).as(outcome.getKey()).matches("TRANSIENT after ([4-9]|1[0-2]) s");
            }
        } finally {
            new ProcessBuilder("docker", "unpause", PG).inheritIO().start().waitFor();
        }
    }
}
