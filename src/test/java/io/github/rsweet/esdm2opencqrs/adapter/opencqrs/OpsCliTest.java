package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** The emitted ops command against a real Mongo: what it prints (one JSON object) and the exit code it returns. */
class OpsCliTest {

    private static final String NAME = "w3-opencqrs-t-mongo";
    private static final int PORT = Containers.freePort();
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static MongoClient client;
    private static MongoDatabase database;
    private static InMemoryJava runtime;

    record Answer(int code, Map<String, Object> json) {}

    @BeforeAll
    static void start() {
        client = MongoClients.create(Containers.mongo(NAME, PORT));
        database = client.getDatabase("ops");
        runtime = RuntimeHarness.compile(false, Map.of());
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        Containers.remove(NAME);
    }

    @BeforeEach
    void freshStore() {
        database.drop();
    }

    @SuppressWarnings("unchecked")
    private static List<String> errors() {
        try {
            return (List<String>) runtime.type("org.slf4j.LoggerFactory").getField("ERRORS").get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static synchronized Answer ops(String... args) {
        PrintStream original = System.out;
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        System.setOut(new PrintStream(printed, true, StandardCharsets.UTF_8));
        int code;
        try {
            code = (int) runtime.call("t.support.Ops", "run", database, args);
        } finally {
            System.setOut(original);
        }
        String out = printed.toString(StandardCharsets.UTF_8).strip();
        assertThat(out.lines().count()).as("one JSON object: " + out).isEqualTo(1);
        return new Answer(code, JSON.readValue(out, Map.class));
    }

    /** Catches a store failure answered with another exit code than 3: a health check could not tell it from a halt. */
    @Test
    @SuppressWarnings("unchecked")
    void statusAgainstAClosedReadStoreExitsThreeStoreUnavailable() throws Exception {
        int closed;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        try (MongoClient gone = MongoClients.create("mongodb://127.0.0.1:" + closed + "/?serverSelectionTimeoutMS=500")) {
            PrintStream original = System.out;
            ByteArrayOutputStream printed = new ByteArrayOutputStream();
            System.setOut(new PrintStream(printed, true, StandardCharsets.UTF_8));
            int code;
            try {
                code = (int) runtime.call("t.support.Ops", "run", gone.getDatabase("ops"), new String[] {"status"});
            } finally {
                System.setOut(original);
            }
            assertThat(code).isEqualTo(3);
            assertThat(JSON.readValue(printed.toString(StandardCharsets.UTF_8).strip(), Map.class))
                    .containsEntry("error", "STORE_UNAVAILABLE");
        }
    }

    private static void subscription(String id, String state, String eventId, String eventType) {
        Document document = new Document("_id", id).append("id", id).append("state", state).append("attempts", 3)
                .append("since", Instant.now().toString());
        if (eventId != null) {
            document.append("event_id", eventId).append("event_type", eventType).append("error", "IllegalStateException: poison");
        }
        database.getCollection("subscriptions").insertOne(document);
    }

    private static Document stored(String collection, String id) {
        return database.getCollection(collection).find(new Document("_id", id)).first();
    }

    /** Catches a status that exits 0 with something halted: a health check built on it would never alarm. */
    @Test
    @SuppressWarnings("unchecked")
    void statusExitsZeroOnlyWhenNothingIsHaltedOrDegraded() {
        subscription("projection_loans_1", "running", null, null);
        Answer ok = ops("status");
        assertThat(ok.code()).isZero();
        assertThat(ok.json()).containsEntry("status", Map.of("subscriptions", "OK", "processes", "OK")).containsKeys("subscriptions", "haltedSubscriptions",
                "haltedProcesses", "degraded");
        assertThat((List<Object>) ok.json().get("subscriptions")).hasSize(1);

        subscription("policy_open_loan_1", "halted", "17", "library.copy.checked-out");
        Answer halted = ops("status");
        assertThat(halted.code()).isEqualTo(1);
        assertThat(halted.json()).containsEntry("status", Map.of("subscriptions", "HALTED", "processes", "OK"));
        assertThat((List<Map<String, Object>>) halted.json().get("subscriptions")).extracting(e -> e.get("id"))
                .containsExactly("policy_open_loan_1", "projection_loans_1");
        Map<String, Object> entry = ((List<Map<String, Object>>) halted.json().get("haltedSubscriptions")).get(0);
        assertThat(entry).containsEntry("id", "policy_open_loan_1").containsEntry("state", "halted")
                .containsEntry("event", Map.of("id", "17", "type", "library.copy.checked-out")).containsEntry("attempts", 3);
    }

    /** Catches a status that only knows halts: a subscription retrying for over five minutes is degraded. */
    @Test
    @SuppressWarnings("unchecked")
    void aLongRetryIsDegradedAndExitsOne() {
        subscription("projection_loans_1", "retrying", "4", "library.loan.opened");
        database.getCollection("subscriptions").updateOne(new Document("_id", "projection_loans_1"),
                new Document("$set", new Document("retryingSince", Instant.now().minus(10, ChronoUnit.MINUTES).toString())));

        Answer degraded = ops("status");
        assertThat(degraded.code()).isEqualTo(1);
        assertThat(degraded.json()).containsEntry("status", Map.of("subscriptions", "DEGRADED", "processes", "OK"));
        assertThat(((List<Map<String, Object>>) degraded.json().get("degraded")).get(0)).containsEntry("id", "projection_loans_1");
    }

    /** Catches a repair that answers success when nothing was halted, or prints another shape than 1001 M16 names. */
    @Test
    void retryAndSkipAnswerTheRepairedEventAndExitZeroOnlyWhenTheyRepairedSomething() {
        subscription("policy_open_loan_1", "halted", "17", "library.copy.checked-out");

        Answer wrongEvent = ops("skip", "policy_open_loan_1", "18");
        assertThat(wrongEvent.code()).isEqualTo(1);
        assertThat(wrongEvent.json()).containsEntry("error", "WRONG_EVENT").containsKey("message");

        Answer skipped = ops("skip", "policy_open_loan_1", "17");
        assertThat(skipped.code()).isZero();
        assertThat(skipped.json()).isEqualTo(Map.of("skipped", "policy_open_loan_1",
                "event", Map.of("id", "17", "type", "library.copy.checked-out")));
        assertThat(stored("subscriptions", "policy_open_loan_1").getString("skip")).isEqualTo("17");

        Answer notHalted = ops("retry", "policy_open_loan_1");
        assertThat(notHalted.code()).isEqualTo(1);
        assertThat(notHalted.json()).containsEntry("error", "NOT_HALTED");
        Answer unknown = ops("retry", "projection_nothing_1");
        assertThat(unknown.code()).isEqualTo(2);
        assertThat(unknown.json()).containsEntry("error", "UNKNOWN_SUBSCRIPTION");

        subscription("projection_loans_1", "halted", "3", "library.loan.opened");
        Answer retried = ops("retry", "projection_loans_1");
        assertThat(retried.code()).isZero();
        assertThat(retried.json()).isEqualTo(Map.of("retried", "projection_loans_1",
                "event", Map.of("id", "3", "type", "library.loan.opened")));
        assertThat(stored("subscriptions", "projection_loans_1").getString("state")).isEqualTo("running");
    }

    /** Catches halted process instances missing from status, and instance repairs that leave the halt or the owed command. */
    @Test
    @SuppressWarnings("unchecked")
    void instanceRepairsClearTheHaltAndStatusListsHaltedInstances() {
        String head = "loan-watch:L1:charge-fine:0:5";
        database.getCollection("pm_loan_watch").insertOne(new Document("_id", "L1")
                .append("state", new Document("id", "L1")).append("position", 5L).append("retired", false)
                .append("outbox", List.of(new Document("id", head).append("name", "charge-fine"),
                        new Document("id", "loan-watch:L1:hold-copy:1:5").append("name", "hold-copy")))
                .append("halted", new Document("command", new Document("id", head).append("type", "charge-fine")).append("event", null)
                        .append("error", "IllegalStateException: boom")
                        .append("attempts", 3).append("since", Instant.now().toString())));
        database.getCollection("pm_loan_watch").insertOne(new Document("_id", "L2").append("state", new Document("id", "L2"))
                .append("position", 7L).append("halted", new Document("command", null)
                .append("event", new Document("id", "9").append("type", "library.loan.loan-renewed")).append("error", "x")
                        .append("attempts", 3).append("since", Instant.now().toString())));
        database.getCollection("pm_loan_watch_inbox").insertOne(new Document("instance", "L2").append("position", 9L));
        database.getCollection("pm_loan_watch_inbox").insertOne(new Document("instance", "L2").append("position", 10L));

        Answer status = ops("status");
        assertThat(status.code()).isEqualTo(1);
        assertThat(status.json()).containsEntry("status", Map.of("subscriptions", "OK", "processes", "HALTED"));
        assertThat((List<Map<String, Object>>) status.json().get("haltedProcesses")).extracting(p -> p.get("instance"))
                .containsExactlyInAnyOrder("L1", "L2");
        assertThat(((List<Map<String, Object>>) status.json().get("haltedProcesses")).get(0))
                .containsEntry("id", "pm_loan_watch_1").containsKeys("command", "error", "attempts", "since");

        Answer wrongCommand = ops("skip-instance", "pm_loan_watch_1", "L1", "loan-watch:L1:other");
        assertThat(wrongCommand.code()).isEqualTo(1);
        assertThat(wrongCommand.json()).containsEntry("error", "WRONG_COMMAND");
        assertThat(ops("skip-instance", "pm_nothing_1", "L1", head).json()).containsEntry("error", "UNKNOWN_PROCESS");
        assertThat(ops("retry-instance", "pm_loan_watch_1", "L9").json()).containsEntry("error", "UNKNOWN_INSTANCE");
        Answer skipped = ops("skip-instance", "pm_loan_watch_1", "L1", head);
        assertThat(errors()).as("an ops skip-instance alerts at critical level").anyMatch(line -> line.startsWith("CRITICAL")
                && line.contains("L1") && line.contains(head));
        assertThat(skipped.code()).isZero();
        Map<String, Object> commandRef = new java.util.LinkedHashMap<>();
        commandRef.put("id", head);
        commandRef.put("type", "charge-fine");
        java.util.Map<String, Object> wanted = new java.util.HashMap<>(Map.of("skipped", "pm_loan_watch_1", "instance", "L1",
                "command", commandRef, "inbox", 0));
        wanted.put("event", null);
        assertThat(skipped.json()).isEqualTo(wanted);
        Document l1 = stored("pm_loan_watch", "L1");
        assertThat(l1.get("halted")).isNull();
        assertThat(l1).as("a repair clears the counts").doesNotContainKeys("failures", "stepFailures", "failingStep");
        assertThat((List<Document>) l1.get("outbox")).extracting(d -> d.getString("id"))
                .containsExactly("loan-watch:L1:hold-copy:1:5");

        Answer skippedEvent = ops("skip-instance", "pm_loan_watch_1", "L2", "9");
        assertThat(skippedEvent.code()).isZero();
        assertThat(skippedEvent.json()).containsEntry("event", Map.of("id", "9", "type", "library.loan.loan-renewed"))
                .containsEntry("command", null).containsEntry("inbox", 1);
        Document l2 = stored("pm_loan_watch", "L2");
        assertThat(l2.get("halted")).isNull();
        assertThat(l2).as("a repair clears the counts").doesNotContainKeys("failures", "stepFailures", "failingStep");
        assertThat(((Number) l2.get("position")).longValue()).isEqualTo(9L);
        assertThat(database.getCollection("pm_loan_watch_inbox").find().map(d -> ((Number) d.get("position")).longValue())
                .into(new java.util.ArrayList<>())).containsExactly(10L);

        assertThat(ops("retry-instance", "pm_loan_watch_1", "L2").code()).as("not halted any more").isEqualTo(1);
        database.getCollection("pm_loan_watch").updateOne(new Document("_id", "L2"),
                new Document("$set", new Document("halted", new Document("command", null)
                        .append("event", new Document("id", "timer:remind").append("type", "timer")))));
        Answer retried = ops("retry-instance", "pm_loan_watch_1", "L2");
        assertThat(retried.code()).isZero();
        assertThat(retried.json()).isEqualTo(Map.of("retried", "pm_loan_watch_1", "instance", "L2", "inbox", 1));
        assertThat(stored("pm_loan_watch", "L2").get("halted")).isNull();
        assertThat(ops("status").code()).isZero();
    }

    /** Catches an older halt document ({@code true} or a bare error) read without its command: nothing could skip it. */
    @Test
    @SuppressWarnings("unchecked")
    void anOlderHaltDocumentNamesItsOutboxHeadAndCanBeSkipped() {
        String head = "loan-watch:L4:charge-fine:0:5";
        database.getCollection("pm_loan_watch").insertOne(new Document("_id", "L4").append("state", new Document("id", "L4"))
                .append("position", 5L).append("outbox", List.of(new Document("id", head).append("name", "charge-fine")))
                .append("halted", true));
        database.getCollection("pm_loan_watch").insertOne(new Document("_id", "L5").append("state", new Document("id", "L5"))
                .append("position", 6L).append("outbox", List.of(new Document("id", "loan-watch:L5:hold-copy:0:6").append("name", "hold-copy")))
                .append("halted", "IllegalStateException: boom"));

        List<Map<String, Object>> halted = (List<Map<String, Object>>) ops("status").json().get("haltedProcesses");
        Map<String, Object> l4 = halted.stream().filter(p -> "L4".equals(p.get("instance"))).findFirst().orElseThrow();
        assertThat(l4).containsEntry("command", Map.of("id", head, "type", "charge-fine")).containsEntry("event", null)
                .containsEntry("error", "unknown").containsEntry("attempts", 3);
        assertThat((String) l4.get("since")).isNotBlank();
        Map<String, Object> l5 = halted.stream().filter(p -> "L5".equals(p.get("instance"))).findFirst().orElseThrow();
        assertThat(l5).containsEntry("error", "IllegalStateException: boom").containsEntry("attempts", 3)
                .containsEntry("command", Map.of("id", "loan-watch:L5:hold-copy:0:6", "type", "hold-copy"));

        Answer skipped = ops("skip-instance", "pm_loan_watch_1", "L4", head);
        assertThat(skipped.code()).isZero();
        assertThat(skipped.json()).containsEntry("command", Map.of("id", head, "type", "charge-fine"));
        assertThat(stored("pm_loan_watch", "L4").get("halted")).isNull();
        assertThat(ops("retry-instance", "pm_loan_watch_1", "L5").code()).isZero();
        assertThat(stored("pm_loan_watch", "L5").get("halted")).isNull();
        assertThat(ops("status").code()).isZero();
    }

    /** Catches an unsorted or capped halt listing: /health shows the first 100 by instance, ops status every one. */
    @Test
    @SuppressWarnings("unchecked")
    void healthListsTheFirstHundredHaltedInstancesByIdAndStatusListsEvery() throws Exception {
        List<Document> planted = new java.util.ArrayList<>();
        for (int i = 100; i >= 0; i--) {
            String id = String.format("I%03d", i);
            planted.add(new Document("_id", id).append("state", new Document("id", id)).append("position", 1L)
                    .append("halted", new Document("command", null).append("event", new Document("id", "1").append("type", "t"))
                            .append("error", "x").append("attempts", 3).append("since", Instant.now().toString())));
        }
        planted.add(new Document("_id", "A000").append("state", new Document("id", "A000")).append("halted", false));
        database.getCollection("pm_loan_watch").insertMany(planted);

        Answer status = ops("status");
        assertThat(status.code()).isEqualTo(1);
        assertThat((List<Map<String, Object>>) status.json().get("haltedProcesses")).hasSize(101);

        Class<?> type = runtime.type("t.support.Registry");
        Object registry = type.getConstructor(MongoDatabase.class).newInstance(database);
        type.getMethod("registerProcess", String.class, String.class).invoke(registry, "pm_loan_watch_1", "pm_loan_watch");
        List<Object> listed = (List<Object>) type.getMethod("haltedProcesses").invoke(registry);
        assertThat(listed).hasSize(100);
        List<String> instances = new java.util.ArrayList<>();
        for (Object process : listed) {
            instances.add(String.valueOf(process.getClass().getMethod("instance").invoke(process)));
        }
        assertThat(instances).startsWith("I000", "I001").endsWith("I099");
    }

    /** Catches an unknown command or a missing argument treated as status: a typo must not read as a healthy system. */
    @Test
    void anUnknownCommandOrWrongArgumentsExit64() {
        Answer usage = ops("restart-everything");
        assertThat(usage.code()).isEqualTo(64);
        assertThat(usage.json()).containsEntry("error", "USAGE");
        assertThat((String) usage.json().get("message")).startsWith("usage: ops status");
        assertThat(ops("retry").code()).isEqualTo(64);
    }

    /** Catches a skip that takes only the bare position: the "event:" form scripts already use must still work. */
    @Test
    void skipInstanceAlsoTakesTheEventPrefix() {
        database.getCollection("pm_loan_watch").insertOne(new Document("_id", "L3").append("state", new Document("id", "L3"))
                .append("position", 10L).append("halted", new Document("command", null)
                        .append("event", new Document("id", "11").append("type", "library.loan.loan-renewed")).append("error", "x")
                        .append("attempts", 3).append("since", Instant.now().toString())));
        database.getCollection("pm_loan_watch_inbox").insertOne(new Document("instance", "L3").append("position", 11L));

        assertThat(ops("skip-instance", "pm_loan_watch_1", "L3", "event:12").code()).as("another event").isEqualTo(1);
        assertThat(ops("skip-instance", "pm_loan_watch_1", "L3", "event:11").code()).isZero();
        assertThat(stored("pm_loan_watch", "L3").get("halted")).isNull();
        assertThat(database.getCollection("pm_loan_watch_inbox").countDocuments()).isZero();
    }
}
