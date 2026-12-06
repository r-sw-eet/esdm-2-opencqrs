package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

/**
 * The emitted health routes and error mapping on the real Spring MVC stack: the 1002 section 3 body from a real
 * MongoDB, both routes within their deadline while every store hangs, and the 1001 M4 envelope on a refusal.
 */
class HttpEnvelopeTest {

    private static final String NAME = "w3-opencqrs-t-mongo-http";
    private static final int MONGO_PORT = Containers.freePort();
    private static final int SILENT_PORT = Containers.freePort();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    // A command route of the generated shape: a typed record read from the body.
    private static final String COMMANDS = """
            package t.config;
            import java.util.Map;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class Commands {
                public record CountInput(String id, int count) {}
                // The generated shape: the body as JSON, its input checked by the routed command against the command schema.
                @PostMapping("/things/count")
                public Map<String, Object> count(@RequestBody Object body) {
                    return Map.of("id", t.support.EventSchemas.input("t.thing.count", body, CountInput.class).id());
                }
                // A command whose store is out of reach, as the store port reports it.
                @PostMapping("/things/down")
                public Map<String, Object> down() {
                    throw new java.io.UncheckedIOException("the store is out of reach (write-events)", new java.net.ConnectException("refused"));
                }
                @PostMapping("/things/broken")
                public Map<String, Object> broken() { throw new IllegalStateException("a bug"); }
                // The store refused the data itself: no lost race, no route answers it.
                @PostMapping("/things/refused")
                public Map<String, Object> refused() { throw new com.opencqrs.framework.client.ConcurrencyException("schema conflict: secret"); }
            }
            """;

    private static final String WIRE = """
            package t.config;
            public final class Wire {
                public static Object health(com.mongodb.client.MongoClient client, String database, String esdb, boolean seed) {
                    return new HealthController(new org.springframework.data.mongodb.core.MongoTemplate(client, database),
                            new t.support.Store(java.net.URI.create(esdb), "token", tools.jackson.databind.json.JsonMapper.builder().build()),
                            registry(client.getDatabase(database), seed));
                }
                // The worker registers its feeds; against a store that never answers there is nothing to seed.
                public static t.support.Registry registry(com.mongodb.client.MongoDatabase database, boolean seed) {
                    t.support.Registry registry = new t.support.Registry(database);
                    if (seed) {
                        registry.register("projection_loans_1");
                        registry.register("policy_open_loan_1");
                    }
                    registry.registerProcess("pm_loan_watch_1", "pm_loan_watch");
                    return registry;
                }
                public static Object advice() { return new ApiExceptionHandler(); }
                public static Object commands() { return new Commands(); }
            }
            """;

    private static MongoClient client;
    private static MongoClient silentClient;
    private static ServerSocket silent;
    private static final List<Socket> held = new CopyOnWriteArrayList<>();
    private static InMemoryJava app;

    @BeforeAll
    static void start() throws IOException {
        client = MongoClients.create(Containers.mongo(NAME, MONGO_PORT));
        silent = new ServerSocket(SILENT_PORT);
        Thread.ofVirtual().start(() -> {
            while (!silent.isClosed()) {
                try {
                    held.add(silent.accept());
                } catch (IOException closed) {
                    return;
                }
            }
        });
        silentClient = MongoClients.create("mongodb://127.0.0.1:" + SILENT_PORT + "/?serverSelectionTimeoutMS=30000");
        app = RuntimeHarness.compile(false, Map.of(
                "t.support.EventSchemas", Runtime.source("EventSchemas", "t").replace("{{schemas}}", "").replace("{{inputs}}",
                        "Map.entry(\"t.thing.count\", List.of(new F(\"id\", \"string\", true, List.of(), null),"
                                + " new F(\"count\", \"integer\", true, List.of(), null)))"),
                "t.support.ApiError", Bootstrap.apiError("t"),
                "t.config.ApiExceptionHandler", Bootstrap.exceptionHandler("t"),
                "t.config.HealthController", Bootstrap.healthController("t", "eventSourcingDB"),
                "t.config.Commands", COMMANDS,
                "t.config.Wire", WIRE));
    }

    @AfterAll
    static void stop() throws IOException {
        if (client != null) {
            client.close();
        }
        if (silentClient != null) {
            silentClient.close();
        }
        if (silent != null) {
            silent.close();
        }
        for (Socket socket : held) {
            socket.close();
        }
        Containers.remove(NAME);
    }

    @BeforeEach
    void freshStore() {
        client.getDatabase("health").drop();
    }

    private static MockMvc mvc(Object health) {
        return MockMvcBuilders.standaloneSetup(health, app.call("t.config.Wire", "commands"))
                .setControllerAdvice(app.call("t.config.Wire", "advice")).build();
    }

    @SuppressWarnings("unchecked")
    private static Answer get(MockMvc mvc, String path) throws Exception {
        long started = System.nanoTime();
        MockHttpServletResponse response = mvc.perform(MockMvcRequestBuilders.get(path)).andReturn().getResponse();
        return new Answer(response.getStatus(), JSON.readValue(response.getContentAsString(), Map.class),
                (System.nanoTime() - started) / 1_000_000);
    }

    record Answer(int status, Map<String, Object> json, long millis) {}

    /** Catches a body in another shape than 1002 section 3, read from what the worker stored. */
    @Test
    @SuppressWarnings("unchecked")
    void healthReadsEveryHaltFromTheStoreInTheFamilyShape() throws Exception {
        MongoDatabase database = client.getDatabase("health");
        Object health = app.call("t.config.Wire", "health", client, "health", "http://127.0.0.1:" + SILENT_PORT, true);
        database.getCollection("subscriptions").updateOne(new Document("_id", "projection_loans_1"),
                new Document("$set", new Document("state", "halted").append("event_id", "17").append("event_type", "library.loan.opened")
                        .append("error", "IllegalStateException: poison").append("attempts", 3).append("since", Instant.now().toString())));
        database.getCollection("pm_loan_watch").insertOne(new Document("_id", "L1").append("outbox",
                List.of(new Document("id", "loan-watch:L1:charge-fine:0:5").append("name", "charge-fine"))).append("halted", true));

        Answer answer = get(mvc(health), "/health");

        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.json()).containsKeys("timestamp", "status", "haltedSubscriptions", "haltedProcesses", "degraded");
        assertThat((Map<String, Object>) answer.json().get("status")).containsEntry("httpApi", "OK").containsEntry("readStore", "OK")
                .containsEntry("eventStore", "ERROR").containsEntry("subscriptions", "HALTED").containsEntry("processes", "HALTED");
        assertThat((List<Map<String, Object>>) answer.json().get("haltedSubscriptions")).singleElement().satisfies(entry ->
                assertThat(entry).containsEntry("id", "projection_loans_1").containsEntry("attempts", 3)
                        .containsEntry("event", Map.of("id", "17", "type", "library.loan.opened")));
        assertThat((List<Map<String, Object>>) answer.json().get("haltedProcesses")).singleElement().satisfies(entry ->
                assertThat(entry).containsOnlyKeys("id", "instance", "command", "event", "error", "attempts", "since")
                        .containsEntry("id", "pm_loan_watch_1").containsEntry("instance", "L1").containsEntry("attempts", 3)
                        .containsEntry("command", Map.of("id", "loan-watch:L1:charge-fine:0:5", "type", "charge-fine")));
        assertThat(answer.millis()).as("a silent event store costs at most the probe deadline").isLessThan(3_000);
    }

    /** Catches a health route that waits on a store which takes the connection and never answers. */
    @Test
    @SuppressWarnings("unchecked")
    void bothHealthRoutesAnswerWithinTheirDeadlineWhileEveryStoreHangs() throws Exception {
        Object health = app.call("t.config.Wire", "health", silentClient, "health", "http://127.0.0.1:" + SILENT_PORT, false);
        MockMvc mvc = mvc(health);

        Answer report = get(mvc, "/health");
        assertThat(report.millis()).isLessThan(3_000);
        assertThat(report.status()).isEqualTo(200);
        assertThat((Map<String, Object>) report.json().get("status")).containsEntry("eventStore", "ERROR")
                .containsEntry("readStore", "ERROR").containsEntry("subscriptions", "ERROR").containsEntry("processes", "ERROR");

        Answer list = get(mvc, "/health/subscriptions");
        assertThat(list.millis()).isLessThan(3_000);
        assertThat(list.status()).isEqualTo(503);
        assertThat((Map<String, Object>) list.json().get("details")).containsEntry("errorCode", "STORE_UNAVAILABLE");
    }

    /** Catches a refusal of the web framework itself (an unreadable body) answered without the family envelope. */
    @Test
    @SuppressWarnings("unchecked")
    void aCommandInputOfTheWrongTypeAnswersTheFamilyEnvelopeWithItsErrorCode() throws Exception {
        Object health = app.call("t.config.Wire", "health", client, "health", "http://127.0.0.1:" + SILENT_PORT, true);
        MockHttpServletResponse response = mvc(health).perform(MockMvcRequestBuilders.post("/things/count")
                .contentType(MediaType.APPLICATION_JSON).content("{\"id\":\"a\",\"count\":\"many\"}")).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(400);
        Map<String, Object> body = JSON.readValue(response.getContentAsString(), Map.class);
        assertThat(body).containsEntry("error", "INVALID_INPUT").containsKey("message");
        assertThat((Map<String, Object>) body.get("details")).containsEntry("errorCode", "INVALID_INPUT");

        MockHttpServletResponse notJson = mvc(health).perform(MockMvcRequestBuilders.post("/things/count")
                .contentType(MediaType.APPLICATION_JSON).content("not json")).andReturn().getResponse();
        assertThat(notJson.getStatus()).isEqualTo(400);
        Map<String, Object> refused = JSON.readValue(notJson.getContentAsString(), Map.class);
        assertThat(refused).containsEntry("error", "INVALID_INPUT").containsEntry("message", "The request body is not valid JSON");
        assertThat((Map<String, Object>) refused.get("details")).containsEntry("errorCode", "INVALID_BODY");
    }

    /** Catches a store outage on a command answered as a bare 500: the caller must see 503 STORE_UNAVAILABLE and retry. */
    @Test
    @SuppressWarnings("unchecked")
    void aCommandWhoseStoreIsOutOfReachAnswers503StoreUnavailable() throws Exception {
        Object health = app.call("t.config.Wire", "health", client, "health", "http://127.0.0.1:" + SILENT_PORT, true);
        MockHttpServletResponse response = mvc(health).perform(MockMvcRequestBuilders.post("/things/down")).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(503);
        Map<String, Object> body = JSON.readValue(response.getContentAsString(), Map.class);
        assertThat(body).containsEntry("error", "SERVICE_UNAVAILABLE").containsKey("message");
        assertThat((Map<String, Object>) body.get("details")).containsEntry("errorCode", "STORE_UNAVAILABLE");

    }

    /** Catches a 500 that leaks its cause or lacks message and errorCode (blueprint section 2). */
    @Test
    void anErrorNoRouteAnswersIsTheJsonEnvelope() throws Exception {
        Object health = app.call("t.config.Wire", "health", client, "health", "http://127.0.0.1:" + SILENT_PORT, true);
        for (String route : List.of("/things/broken", "/things/refused")) {
            MockHttpServletResponse broken = mvc(health).perform(MockMvcRequestBuilders.post(route)).andReturn().getResponse();

            assertThat(broken.getStatus()).as(route).isEqualTo(500);
            assertThat(broken.getContentType()).as(route).startsWith("application/json");
            assertThat(JSON.readValue(broken.getContentAsString(), Map.class)).as(route).isEqualTo(Map.of(
                    "error", "INTERNAL_SERVER_ERROR", "message", "Internal server error",
                    "details", Map.of("errorCode", "INTERNAL_SERVER_ERROR")));
        }
    }
}
