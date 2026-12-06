package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** D7: a stored payload that breaks its type's schema is a counted failure that halts, never a row; on real ESDB plus Mongo. */
class EventSchemaTest {

    private static final String ESDB = "w3-opencqrs-t-esdb";
    private static final String MONGO = "w3-opencqrs-t-mongo";
    private static final int ESDB_PORT = Containers.freePort();
    private static final int MONGO_PORT = Containers.freePort();

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.util.*;
            import java.util.concurrent.atomic.AtomicInteger;
            import org.springframework.data.mongodb.core.MongoTemplate;
            import org.springframework.data.mapping.callback.EntityCallbacks;
            import tools.jackson.databind.json.JsonMapper;
            public final class Drive {
                public static final AtomicInteger decodes = new AtomicInteger();
                private static final JsonMapper JSON = JsonMapper.builder().build();
                // The app's own decoder bean, counted per call.
                public static void install() {
                    Failure.pause = millis -> Thread.sleep(Math.min(millis, 20));
                    Subscription.Decoder real = new RuntimeConfiguration().subscriptionDecoder(JSON);
                    Subscription.decoder = (raw, type) -> {
                        decodes.incrementAndGet();
                        return real.decode(raw, type);
                    };
                }
                public static Store store(String url, String token) {
                    return new Store(java.net.URI.create(url), token, JSON);
                }
                public static Long append(Store store, String type, String subject, Map<String, Object> payload) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("payload", payload);
                    data.put("nimbusMeta", Map.of());
                    store.append(List.of(Map.of("source", "https://t.io", "subject", subject, "type", type, "data", data)), List.of());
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
                public static void check(String type, Object payload) {
                    EventSchemas.check(type, payload);
                }
            }
            """;

    private static MongoClient client;
    private static MongoDatabase database;
    private static InMemoryJava app;
    private static InMemoryJava library;
    private static Object store;

    @BeforeAll
    static void start() {
        String url = Containers.esdb(ESDB, ESDB_PORT);
        client = MongoClients.create(Containers.mongo(MONGO, MONGO_PORT));
        database = client.getDatabase("schemas");
        database.drop();
        Map<String, String> todo = generate("todo");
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
        app = RuntimeHarness.compile(false, extra);
        app.call("t.drive.Drive", "install");
        store = app.call("t.drive.Drive", "store", url, Containers.ESDB_TOKEN);

        library = InMemoryJava.compile(Map.of("t.support.EventSchemas", generate("library").get("src/main/java/t/support/EventSchemas.java")));
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        Containers.remove(ESDB);
        Containers.remove(MONGO);
    }

    private static Map<String, String> generate(String app) {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", app, "model")));
        return new OpenCqrsAdapter().generate(model, new LinkedHashMap<>(Map.of("basePackage", "t"))).files();
    }

    private static long append(String type, String subject, Map<String, Object> payload) {
        return (Long) app.call("t.drive.Drive", "append", store, type, subject, payload);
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
                StringBuilder dump = new StringBuilder();
                Thread.getAllStackTraces().forEach((thread, frames) -> {
                    String text = java.util.Arrays.toString(frames);
                    if (text.contains("t.support.")) {
                        dump.append("\n").append(thread.getName()).append(": ").append(text.replace(", ", "\n    "));
                    }
                });
                throw new AssertionError("timed out waiting for " + what + ", status " + status() + dump);
            }
            Thread.sleep(10);
        }
    }

    private static int decodes() throws ReflectiveOperationException {
        return ((java.util.concurrent.atomic.AtomicInteger) app.type("t.drive.Drive").getField("decodes").get(null)).get();
    }

    /** Catches a payload that breaks its schema decoded anyway (12345 coerced into the string id) or retried without end. */
    @Test
    void aPayloadThatBreaksItsSchemaHaltsAfterThreeAttemptsAndWritesNoRow() throws Exception {
        append("todo.task.task-added", "/task/good-1", Map.of("id", "good-1", "title", "fine"));
        long numericId = append("todo.task.task-added", "/task/bad-1", Map.of("id", 12345, "title", "x"));
        long missing = append("todo.task.task-renamed", "/task/good-1", Map.of("id", "good-1"));
        long last = append("todo.task.task-added", "/task/good-2", Map.of("id", "good-2", "title", "also fine"));

        Thread runner = (Thread) app.call("t.drive.Drive", "run", store, client, "schemas");
        try {
            await("the halt on the numeric id", () -> status() != null && "halted".equals(status().getString("state")));
            int before = decodes();
            Thread.sleep(300);
            assertThat(status().getString("event_id")).isEqualTo(String.valueOf(numericId));
            assertThat(status().getInteger("attempts")).isEqualTo(3);
            assertThat(status().getString("error")).contains("Mismatch").contains("id must be string");
            assertThat(decodes()).as("no more attempts while halted").isEqualTo(before);
            assertThat(database.getCollection("rm_tasks").countDocuments(new Document("_id", 12345))).isZero();
            assertThat(database.getCollection("rm_tasks").countDocuments(new Document("_id", "12345"))).isZero();

            assertThat(app.call("t.drive.Drive", "skip", database, String.valueOf(numericId))).isEqualTo(true);
            await("the halt on the missing title",
                    () -> "halted".equals(status().getString("state")) && String.valueOf(missing).equals(status().getString("event_id")));
            assertThat(status().getInteger("attempts")).isEqualTo(3);
            assertThat(status().getString("error")).contains("title is required");

            assertThat(app.call("t.drive.Drive", "skip", database, String.valueOf(missing))).isEqualTo(true);
            await("the last event", () -> row("good-2") != null);
            assertThat(row("good-2")).containsEntry("title", "also fine").containsEntry("_position", last);
            // Lanes stop on a halt and the cursor stays before it, so the first event may apply only now.
            assertThat(row("good-1")).as("well-formed, and the broken rename changed nothing").containsEntry("title", "fine");
        } finally {
            runner.interrupt();
            runner.join(5_000);
        }
    }

    private static final String MARSHAL = """
            package t.drive;
            import com.opencqrs.framework.serialization.EventData;
            import com.opencqrs.framework.types.EventTypeResolver;
            import java.util.List;
            import java.util.Map;
            import t.write.listing.company.events.ListedEvent;
            public final class Marshal {
                public static Object serialize(List<Object> branchCodes) {
                    EventTypeResolver types = new EventTypeResolver() {
                        public String getEventType(Class<?> type) {
                            return Map.of(ListedEvent.class, "directory.company.listed").get(type);
                        }
                        public Class<?> getJavaClass(String type) {
                            return ListedEvent.class;
                        }
                    };
                    var marshaller = new t.config.NimbusEventDataMarshaller(tools.jackson.databind.json.JsonMapper.builder().build(), types);
                    var event = new ListedEvent("c-1", "c-1", "Firma GmbH", "Altrup", "ML", branchCodes, List.of("Mechanik"),
                            "Drehteile", 51.3, -12.4, "2026-01-01");
                    return marshaller.serialize(new EventData<>(Map.of(), event));
                }
            }
            """;
    private static final Map<String, String> MARSHAL_STUBS = Map.of(
            "com.opencqrs.framework.serialization.EventData",
            "package com.opencqrs.framework.serialization; public record EventData<E>(java.util.Map<String, ?> metaData, E payload) {}",
            "com.opencqrs.framework.serialization.EventDataMarshaller",
            "package com.opencqrs.framework.serialization; public interface EventDataMarshaller {"
                    + " <E> java.util.Map<String, ?> serialize(EventData<E> data);"
                    + " <E> EventData<E> deserialize(java.util.Map<String, ?> json, Class<E> clazz); }",
            "com.opencqrs.framework.types.EventTypeResolver",
            "package com.opencqrs.framework.types; public interface EventTypeResolver {"
                    + " String getEventType(Class<?> c); Class<?> getJavaClass(String t); }",
            "com.opencqrs.framework.CqrsFrameworkException",
            "package com.opencqrs.framework; public class CqrsFrameworkException extends RuntimeException {"
                    + " public static class NonTransientException extends CqrsFrameworkException {"
                    + " public NonTransientException(String m, Throwable c) { } } }");

    /** Catches a command that stores an event its own reader refuses: a number among string branch codes halted the projection. */
    @Test
    void theWriterRefusesAnEventItsReaderWouldRefuse() {
        Map<String, String> search = generate("search");
        Map<String, String> extra = new LinkedHashMap<>(MARSHAL_STUBS);
        for (String path : new String[] {"src/main/java/t/support/EventSchemas.java", "src/main/java/t/config/NimbusEventDataMarshaller.java",
                "src/main/java/t/write/listing/company/events/ListedEvent.java"}) {
            extra.put(path.substring("src/main/java/".length(), path.length() - 5).replace('/', '.'), search.get(path));
        }
        extra.put("t.drive.Marshal", MARSHAL);
        InMemoryJava writer = RuntimeHarness.compile(false, extra);

        assertThat(writer.call("t.drive.Marshal", "serialize", java.util.List.of("CT-1", "CT-2")).toString()).contains("CT-2");
        java.util.List<Object> mixed = new java.util.ArrayList<>(java.util.List.of("CT-1", 7, true));
        assertThatThrownBy(() -> writer.call("t.drive.Marshal", "serialize", mixed)).hasMessageContaining("branchCodes[1] must be string");
    }

    private static Map<String, Object> fine(Object amount) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", "fine-1");
        payload.put("readerId", "reader-1");
        payload.put("loanId", "loan-1");
        payload.put("amount", amount);
        payload.put("status", "open");
        return payload;
    }

    /** Catches an integer field that takes a string or a fraction, or refuses 12.0 as JSON writes it. */
    @Test
    void anIntegerFieldTakesWholeNumbersOnly() {
        for (Object whole : new Object[] {12, 12L, 12.0, new java.math.BigDecimal("12.00"), java.math.BigInteger.valueOf(12)}) {
            library.call("t.support.EventSchemas", "check", "library.fine.fine-charged", fine(whole));
        }
        for (Object wrong : new Object[] {"12", 12.5, true}) {
            assertThatThrownBy(() -> library.call("t.support.EventSchemas", "check", "library.fine.fine-charged", fine(wrong)))
                    .as(String.valueOf(wrong)).hasMessageContaining("amount must be integer");
        }
        library.call("t.support.EventSchemas", "check", "io.t.unknown-type", Map.of("anything", 1));
    }
}
