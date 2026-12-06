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
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * 1002 section 15 on the PostgreSQL event store (the bench's foreign-events check runs on EventSourcingDB only): a
 * type no handler takes is passed over, a handled type that breaks its schema counts, halts at 3 and is never applied.
 */
class PostgresSchemaHaltTest {

    private static final String PG = "w3-opencqrs-t-pg-schema";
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
                public static Store store(DataSource dataSource) {
                    return new Store(dataSource, JSON);
                }
                public static Long append(DataSource dataSource, Store store, String type, String subject, Map<String, Object> payload) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("payload", payload);
                    data.put("nimbusMeta", Map.of());
                    new t.store.PostgresEventStoreClient(dataSource, JSON, java.time.Duration.ofMillis(50)).write(
                            List.of(new com.opencqrs.esdb.client.EventCandidate("https://t.io", subject, type, data)), List.of());
                    return store.head();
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
                public static boolean skip(com.mongodb.client.MongoDatabase database, String eventId) {
                    return new Registry(database).skip("tasks_1", eventId);
                }
            }
            """;

    private static MongoClient client;
    private static MongoDatabase database;
    private static PGSimpleDataSource dataSource;
    private static InMemoryJava app;
    private static Object store;

    @BeforeAll
    static void start() throws Exception {
        String url = Containers.postgres(PG, PG_PORT);
        dataSource = new PGSimpleDataSource();
        dataSource.setURL(url);
        dataSource.setUser("app");
        dataSource.setPassword("app");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(PostgresBootstrap.schema());
        }
        client = MongoClients.create(Containers.mongo(MONGO, MONGO_PORT));
        database = client.getDatabase("pgschemas");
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
        store = app.call("t.drive.Drive", "store", dataSource);
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        Containers.remove(PG);
        Containers.remove(MONGO);
    }

    private static long append(String type, String subject, Map<String, Object> payload) {
        return (Long) app.call("t.drive.Drive", "append", dataSource, store, type, subject, payload);
    }

    private static Document status() {
        return database.getCollection("subscriptions").find(new Document("_id", "tasks_1")).first();
    }

    private static Document row(String id) {
        return database.getCollection("rm_tasks").find(new Document("_id", id)).first();
    }

    private static void await(String what, Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.call()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for " + what + ", status " + status());
            }
            Thread.sleep(10);
        }
    }

    /** Catches a stored payload of a handled type that breaks its schema decoded anyway, or a foreign type counted. */
    @Test
    void aForeignTypeIsPassedOverAndABrokenPayloadHaltsAtThreeWithoutARow() throws Exception {
        append("todo.task.task-added", "/task/good-1", Map.of("id", "good-1", "title", "fine"));
        append("elsewhere.thing.happened", "/thing/1", Map.of("anything", 1));
        long numericId = append("todo.task.task-added", "/task/bad-1", Map.of("id", 12345, "title", "x"));
        long last = append("todo.task.task-added", "/task/good-2", Map.of("id", "good-2", "title", "also fine"));

        Thread runner = (Thread) app.call("t.drive.Drive", "run", store, client, "pgschemas");
        try {
            await("the halt on the numeric id", () -> status() != null && "halted".equals(status().getString("state")));
            assertThat(status().getString("event_id")).isEqualTo(String.valueOf(numericId));
            assertThat(status().getInteger("attempts")).isEqualTo(3);
            assertThat(status().getString("error")).contains("Mismatch").contains("id must be string");
            assertThat(database.getCollection("rm_tasks").countDocuments(new Document("_id", 12345))).isZero();
            assertThat(database.getCollection("rm_tasks").countDocuments(new Document("_id", "12345"))).isZero();

            assertThat(app.call("t.drive.Drive", "skip", database, String.valueOf(numericId))).isEqualTo(true);
            await("the last event", () -> row("good-2") != null);
            assertThat(row("good-2")).containsEntry("_position", last);
            assertThat(row("good-1")).containsEntry("title", "fine");
            assertThat(status().getString("state")).isEqualTo("running");
        } finally {
            runner.interrupt();
            runner.join(5_000);
        }
    }
}
