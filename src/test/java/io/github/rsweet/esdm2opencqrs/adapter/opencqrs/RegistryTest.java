package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The subscription rule (transient retries, three real failures halt, never a skip) and its durable record,
 * run on the emitted Failure and Registry against a real Mongo.
 */
class RegistryTest {

    private static final String NAME = "w3-opencqrs-t-mongo";
    private static final int PORT = Containers.freePort();

    /** Test hooks in the runtime's own package: records the pauses instead of sleeping them. */
    private static final String PROBE = """
            package t.support;
            public final class Probe {
                public static final java.util.List<Long> PAUSES = new java.util.concurrent.CopyOnWriteArrayList<>();
                public static void recordPauses() { PAUSES.clear(); Failure.pause = PAUSES::add; }
                public static void onPause(Runnable hook) { Failure.pause = millis -> hook.run(); }
                public static void interruptPauses() { Failure.pause = millis -> { throw new InterruptedException(); }; }
                public static Registry registry(com.mongodb.client.MongoDatabase database) { return new Registry(database); }
                public static Registry declaring(com.mongodb.client.MongoDatabase database, java.util.List<String> ids) {
                    return new Registry(database, ids);
                }
                public static Registry.EventRef ref(String id, String type) { return new Registry.EventRef(id, type); }
                public static boolean handleOrHalt(Registry registry, String id, String eventId, Runnable step) throws Exception {
                    return Failure.handleOrHalt(registry, id, ref(eventId, "app.thing.done"), step) == Failure.Outcome.DONE;
                }
                public static RuntimeException lostRace() { return new com.opencqrs.framework.client.ConcurrencyException("409",
                        new com.opencqrs.esdb.client.ClientException.HttpException.HttpClientException(
                                "HTTP client request error: Failure[statusCode=409, error=state conflict: /preconditions/0]", 409)); }
                public static RuntimeException unreachable() { return new IllegalStateException("communication error",
                        new com.opencqrs.esdb.client.ClientException.TransportException("Connection refused")); }
                public static RuntimeException mongoDown() {
                    return new RuntimeException(new com.mongodb.MongoSocketOpenException("refused", new com.mongodb.ServerAddress()));
                }
            }
            """;

    private static MongoClient client;
    private static MongoDatabase database;
    private static InMemoryJava runtime;

    @BeforeAll
    static void start() {
        client = MongoClients.create(Containers.mongo(NAME, PORT));
        database = client.getDatabase("registry");
        runtime = RuntimeHarness.compile(false, Map.of("t.support.Probe", PROBE));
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
        probe("recordPauses");
    }

    private static Object probe(String method, Object... arguments) {
        return runtime.call("t.support.Probe", method, arguments);
    }

    private static Object registry() {
        return probe("registry", database);
    }

    private static Object on(Object target, String method, Object... arguments) {
        for (var candidate : target.getClass().getMethods()) {
            if (candidate.getName().equals(method) && candidate.getParameterCount() == arguments.length) {
                try {
                    return candidate.invoke(target, arguments);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    if (e.getCause() instanceof RuntimeException runtime) {
                        throw runtime;
                    }
                    throw new AssertionError(e.getCause());
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
            }
        }
        throw new AssertionError("no method " + method);
    }

    private static boolean handleOrHalt(Object registry, String id, String eventId, Runnable step) {
        return (boolean) probe("handleOrHalt", registry, id, eventId, step);
    }

    private static Document stored(String id) {
        return database.getCollection("subscriptions").find(new Document("_id", id)).first();
    }

    private static String status(Object registry, String id) {
        for (Object status : (List<?>) on(registry, "statuses")) {
            if (status.toString().contains("id=" + id + ",")) {
                return status.toString();
            }
        }
        throw new AssertionError("no status for " + id);
    }

    @SuppressWarnings("unchecked")
    private static List<Long> pauses() {
        try {
            return (List<Long>) runtime.type("t.support.Probe").getField("PAUSES").get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    // ---- rule 1: transient failures retry with backoff until they pass ------------------------

    /** Catches a classification that halts (or skips) on a lost race or an unreachable store. */
    @Test
    void aTransientFailureIsRetriedUntilItPassesAndWritesNoCount() {
        Object registry = registry();
        on(registry, "register", "rule1-projection");
        List<RuntimeException> transients = List.of((RuntimeException) probe("lostRace"), (RuntimeException) probe("unreachable"),
                (RuntimeException) probe("mongoDown"));
        AtomicInteger calls = new AtomicInteger();

        boolean passed = handleOrHalt(registry, "rule1-projection", "7", () -> {
            int call = calls.getAndIncrement();
            if (call < 12) {
                throw transients.get(call % transients.size());
            }
        });

        assertThat(passed).isTrue();
        assertThat(calls).hasValue(13);
        assertThat(status(registry, "rule1-projection")).contains("state=running");
        assertThat(stored("rule1-projection").get("failures")).as("a transient failure is never counted").isNull();
    }

    /** Catches an uncapped backoff (the next retry hours away) and a retry without any pause. */
    @Test
    void theBackoffStartsShortAndIsCappedAtThirtySeconds() {
        RuntimeException lostRace = (RuntimeException) probe("lostRace");
        AtomicInteger calls = new AtomicInteger();

        handleOrHalt(registry(), "rule1-backoff", "7", () -> {
            if (calls.getAndIncrement() < 12) {
                throw lostRace;
            }
        });

        assertThat(pauses()).hasSize(12).first().isEqualTo(500L);
        assertThat(pauses()).isSorted().last().isEqualTo(30_000L);
    }

    // ---- rule 2: any other failure halts that subscription, never skips -----------------------

    /** Catches the old catch-log-skip and the library default (retry forever without ever reporting a halt). */
    @Test
    void anyOtherFailureIsTriedThreeTimesThenTheSubscriptionHalts() {
        Object registry = registry();
        AtomicInteger calls = new AtomicInteger();

        boolean passed = handleOrHalt(registry, "rule2-policy", "7", () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("poison");
        });

        assertThat(passed).isFalse();
        assertThat(calls).hasValue(3);
        assertThat(status(registry, "rule2-policy"))
                .contains("state=halted", "event=EventRef[id=7, type=app.thing.done]",
                        "IllegalStateException: poison", "attempts=3", "since=");
        assertThat(on(registry, "halted").toString()).contains("rule2-policy");
    }

    /** Catches a count of real failures that a transient one in between sets back to zero: the event never halted. */
    @Test
    void aTransientFailureBetweenRealOnesNeitherCountsNorResetsTheCount() {
        Object registry = registry();
        RuntimeException lostRace = (RuntimeException) probe("lostRace");
        AtomicInteger calls = new AtomicInteger();

        boolean passed = handleOrHalt(registry, "rule2-mixed", "7", () -> {
            int call = calls.incrementAndGet();
            if (call > 5) {
                return;
            }
            throw call % 2 == 0 ? lostRace : new IllegalStateException("poison " + call);
        });

        assertThat(passed).as("poison, lost race, poison, lost race, poison: three real failures").isFalse();
        assertThat(calls).hasValue(5);
        assertThat(status(registry, "rule2-mixed")).contains("state=halted", "IllegalStateException: poison 5");
    }

    /**
     * Catches a count kept in memory: a worker that died after two failures started from zero, so an event that
     * crashes the worker every time was never halted.
     */
    @Test
    void theCountSurvivesARestartAndTheThirdFailureHalts() {
        Object before = registry();
        on(before, "register", "rule2-durable");
        Object ref = probe("ref", "9", "app.thing.bad");
        assertThat(on(before, "failed", "rule2-durable", ref, "boom 1")).isEqualTo(1);
        assertThat(on(before, "failed", "rule2-durable", ref, "boom 2")).isEqualTo(2);

        Object after = registry();
        on(after, "register", "rule2-durable");
        AtomicInteger calls = new AtomicInteger();
        boolean passed = handleOrHalt(after, "rule2-durable", "9", () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("boom 3");
        });

        assertThat(passed).isFalse();
        assertThat(calls).as("only the one failure the store had not counted yet").hasValue(1);
        assertThat(status(after, "rule2-durable")).contains("state=halted", "attempts=3", "boom 3");
    }

    /** Catches a halt held in memory: a restarted worker ran the halted subscription past its event. */
    @Test
    void aHaltSurvivesARestartUntilOpsRetryOrSkipClearsIt() {
        Object before = registry();
        on(before, "register", "rule2-stays");
        on(before, "halt", "rule2-stays", probe("ref", "11", "app.thing.bad"), "poison", 3);

        Object after = registry();
        on(after, "register", "rule2-stays");
        assertThat(on(after, "isHalted", "rule2-stays")).isEqualTo(true);
        assertThat(on(after, "skip", "rule2-stays", "12")).as("only the event it halted on").isEqualTo(false);
        assertThat(on(after, "retry", "rule2-stays")).isEqualTo(true);
        assertThat(on(after, "isHalted", "rule2-stays")).isEqualTo(false);
        assertThat(stored("rule2-stays").get("failures")).isNull();

        on(after, "halt", "rule2-stays", probe("ref", "11", "app.thing.bad"), "poison", 3);
        assertThat(on(after, "skip", "rule2-stays", "11")).isEqualTo(true);
        assertThat(errors()).as("an ops skip alerts at critical level, naming subscription and event")
                .anyMatch(line -> line.startsWith("CRITICAL") && line.contains("rule2-stays") && line.contains("11"));
        assertThat(on(after, "isHalted", "rule2-stays")).isEqualTo(false);
        assertThat(on(after, "skipping", "rule2-stays")).isEqualTo("11");
        on(after, "skipped", "rule2-stays", "11");
        assertThat(on(after, "skipping", "rule2-stays")).isNull();
    }

    /** Catches a status write on every retry of one outage: a long outage hammered the read store it may share. */
    @Test
    void retryingIsWrittenOncePerOutageNotOncePerRetry() {
        Object registry = registry();
        on(registry, "register", "once-1");
        on(registry, "retrying", "once-1", probe("ref", "7", "app.thing.x"), "down");
        database.getCollection("subscriptions").updateOne(new Document("_id", "once-1"), new Document("$set", new Document("error", "marker")));
        for (int retry = 0; retry < 3; retry++) {
            on(registry, "retrying", "once-1", probe("ref", "7", "app.thing.x"), "down");
        }
        assertThat(stored("once-1").getString("error")).as("no write while the same outage goes on").isEqualTo("marker");

        // An older event of another lane is shown in its place.
        on(registry, "retrying", "once-1", probe("ref", "6", "app.thing.x"), "down again");
        assertThat(stored("once-1")).containsEntry("event_id", "6").containsEntry("error", "down again");
        on(registry, "passed", "once-1", probe("ref", "6", "app.thing.x"));
        on(registry, "retrying", "once-1", probe("ref", "7", "app.thing.x"), "a new outage");
        assertThat(stored("once-1")).containsEntry("state", "retrying").containsEntry("error", "a new outage");
    }

    @SuppressWarnings("unchecked")
    private static List<String> errors() {
        try {
            return (List<String>) runtime.type("org.slf4j.LoggerFactory").getField("ERRORS").get(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** Catches a read failure that ops skip could pass over: there is no event to skip, only the cursor. */
    @Test
    void aHaltReadingAfterTheCursorCannotBeSkipped() {
        Object registry = registry();
        on(registry, "register", "rule2-read");
        on(registry, "halt", "rule2-read", probe("ref", "5", "read-after"), "unreadable", 3);

        assertThat(on(registry, "skip", "rule2-read", "5")).isEqualTo(false);
        assertThat(on(registry, "retry", "rule2-read")).isEqualTo(true);
    }

    // ---- rule 3: health ---------------------------------------------------------------------

    /** Catches extra flat eventId/type keys, or a running entry that is not {event null, error null, attempts 0}. */
    @Test
    void everyHealthEntryHasExactlyTheFamilyShape() throws Exception {
        Object registry = registry();
        on(registry, "register", "rule3-shape");
        Object running = ((List<?>) on(registry, "statuses")).get(0);
        List<String> keys = new ArrayList<>();
        for (java.lang.reflect.RecordComponent component : running.getClass().getRecordComponents()) {
            keys.add(component.getName());
        }
        assertThat(keys).containsExactly("id", "state", "event", "error", "attempts", "since");
        assertThat(component(running, "state")).isEqualTo("running");
        assertThat(component(running, "event")).isNull();
        assertThat(component(running, "error")).isNull();
        assertThat(component(running, "attempts")).isEqualTo(0);
        assertThat((String) component(running, "since")).isNotBlank();

        handleOrHalt(registry, "rule3-shape", "7", () -> {
            throw new IllegalStateException("poison");
        });
        Object event = component(((List<?>) on(registry, "halted")).get(0), "event");
        List<String> eventKeys = new ArrayList<>();
        for (java.lang.reflect.RecordComponent component : event.getClass().getRecordComponents()) {
            eventKeys.add(component.getName());
        }
        assertThat(eventKeys).containsExactly("id", "type");
    }

    private static Object component(Object record, String name) throws Exception {
        return record.getClass().getMethod(name).invoke(record);
    }

    /** Catches a halt that vanishes from the listing when another event of the subscription passes after a retry. */
    @Test
    void aHaltStaysReportedWhileOtherEventsRetryAndPass() {
        Object registry = registry();
        handleOrHalt(registry, "rule3-sticky", "7", () -> {
            throw new IllegalStateException("poison");
        });
        List<String> whileRetrying = new ArrayList<>();
        probe("onPause", (Runnable) () -> whileRetrying.add(status(registry, "rule3-sticky")));
        AtomicInteger calls = new AtomicInteger();

        boolean passed = handleOrHalt(registry, "rule3-sticky", "8", () -> {
            if (calls.getAndIncrement() == 0) {
                throw new IllegalStateException("once");
            }
        });

        assertThat(passed).isTrue();
        assertThat(whileRetrying).singleElement().asString().contains("state=halted", "EventRef[id=7,");
        assertThat(status(registry, "rule3-sticky")).contains("state=halted", "EventRef[id=7,", "poison", "attempts=3");
    }

    /** Catches one event's success reporting "running" while another event of the subscription still retries. */
    @Test
    void aRetryStaysReportedUntilItsOwnEventPasses() throws Exception {
        Object registry = registry();
        on(registry, "register", "rule3-per-event");
        java.util.concurrent.CountDownLatch slowIsRetrying = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread slowLane = Thread.currentThread();
        probe("onPause", (Runnable) () -> {
            if (Thread.currentThread() != slowLane) {
                return;
            }
            slowIsRetrying.countDown();
            try {
                release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        AtomicReference<String> afterTheOtherPassed = new AtomicReference<>();
        Thread otherLane = new Thread(() -> {
            try {
                slowIsRetrying.await(5, java.util.concurrent.TimeUnit.SECONDS);
                AtomicInteger calls = new AtomicInteger();
                handleOrHalt(registry, "rule3-per-event", "8", () -> {
                    if (calls.getAndIncrement() == 0) {
                        throw new IllegalStateException("once");
                    }
                });
                afterTheOtherPassed.set(status(registry, "rule3-per-event"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                release.countDown();
            }
        });
        otherLane.start();
        AtomicInteger calls = new AtomicInteger();

        boolean passed = handleOrHalt(registry, "rule3-per-event", "7", () -> {
            if (calls.getAndIncrement() == 0) {
                throw new IllegalStateException("first");
            }
        });
        otherLane.join(5_000);

        assertThat(passed).isTrue();
        assertThat(afterTheOtherPassed.get()).as("event 7 was still retrying when event 8 passed")
                .contains("state=retrying", "EventRef[id=7,");
        assertThat(status(registry, "rule3-per-event")).contains("state=running", "event=null", "error=null", "attempts=0");
    }

    /** Catches a retry left in the listing for good when the worker stops mid-retry. */
    @Test
    void aRetryThatIsInterruptedIsRunningAgainAfterTheRestart() {
        Object registry = registry();
        on(registry, "register", "rule3-interrupted");
        probe("interruptPauses");
        RuntimeException lostRace = (RuntimeException) probe("lostRace");

        assertThatThrownBy(() -> handleOrHalt(registry, "rule3-interrupted", "7", () -> {
                    throw lostRace;
                }))
                .hasCauseInstanceOf(InterruptedException.class);
        probe("recordPauses");
        assertThat(status(registry, "rule3-interrupted")).contains("state=retrying");

        Object restarted = registry();
        on(restarted, "register", "rule3-interrupted");
        assertThat(status(restarted, "rule3-interrupted")).contains("state=running", "event=null", "attempts=0");
    }

    /** Catches a status store that never reports a long outage: retrying for over five minutes is degraded. */
    @Test
    void aRetryOlderThanFiveMinutesIsDegraded() {
        Object registry = registry();
        on(registry, "register", "rule3-degraded");
        on(registry, "register", "rule3-fresh");
        on(registry, "retrying", "rule3-degraded", probe("ref", "4", "app.thing.done"), "store gone");
        on(registry, "retrying", "rule3-fresh", probe("ref", "4", "app.thing.done"), "store gone");
        assertThat((List<?>) on(registry, "degraded")).isEmpty();

        String sixMinutesAgo = Instant.now().minus(6, ChronoUnit.MINUTES).toString();
        String oneMinuteAgo = Instant.now().minus(1, ChronoUnit.MINUTES).toString();
        database.getCollection("subscriptions").updateOne(new Document("_id", "rule3-degraded"),
                new Document("$set", new Document("retryingSince", sixMinutesAgo)));
        database.getCollection("subscriptions").updateOne(new Document("_id", "rule3-fresh"),
                new Document("$set", new Document("retryingSince", oneMinuteAgo)));

        assertThat(on(registry, "degraded").toString()).contains("rule3-degraded", "store gone").doesNotContain("rule3-fresh");
        on(registry, "retrying", "rule3-degraded", probe("ref", "4", "app.thing.done"), "still gone");
        assertThat(on(registry, "degraded").toString()).as("a later retry keeps when it began").contains("rule3-degraded");
        on(registry, "passed", "rule3-degraded", probe("ref", "4", "app.thing.done"));
        assertThat(on(registry, "degraded").toString()).doesNotContain("rule3-degraded");
    }

    /** Catches an event id with a dot or dollar written as a Mongo path: the count landed in a nested field. */
    @Test
    void anEventIdThatIsNoMongoFieldNameIsCountedAsItIs() {
        Object registry = registry();
        on(registry, "register", "rule2-names");
        for (String id : List.of("1.2", "$x", "a%2Eb")) {
            Object ref = probe("ref", id, "app.thing.bad");
            assertThat(on(registry, "failed", "rule2-names", ref, "x")).as(id).isEqualTo(1);
            assertThat(on(registry, "failed", "rule2-names", ref, "x")).as(id).isEqualTo(2);
        }
        Object restarted = registry();
        on(restarted, "register", "rule2-names");
        for (String id : List.of("1.2", "$x", "a%2Eb")) {
            on(restarted, "passed", "rule2-names", probe("ref", id, "app.thing.bad"));
        }
        assertThat((Document) stored("rule2-names").get("failures")).as("every count cleared after the restart").isEmpty();
    }

    /** Catches a later halt replacing the first: the listing named an event after the one the cursor stops at. */
    @Test
    void theOldestHaltedEventStaysNamed() {
        Object registry = registry();
        on(registry, "register", "rule2-oldest");
        on(registry, "halt", "rule2-oldest", probe("ref", "10", "app.thing.bad"), "ten", 3);
        on(registry, "halt", "rule2-oldest", probe("ref", "7", "app.thing.bad"), "seven", 3);
        assertThat(status(registry, "rule2-oldest")).contains("EventRef[id=7,", "seven");
        on(registry, "halt", "rule2-oldest", probe("ref", "12", "app.thing.bad"), "twelve", 3);
        assertThat(status(registry, "rule2-oldest")).contains("state=halted", "EventRef[id=7,", "seven");
    }

    /** Catches a retry status that names the newest event in trouble: the cursor waits before the oldest one. */
    @Test
    void theOldestRetryingEventStaysNamedUntilItPasses() {
        Object registry = registry();
        on(registry, "register", "rule3-oldest");
        Object nine = probe("ref", "9", "app.thing.slow");
        Object five = probe("ref", "5", "app.thing.slow");
        on(registry, "failed", "rule3-oldest", nine, "nine");
        on(registry, "failed", "rule3-oldest", five, "five");
        assertThat(status(registry, "rule3-oldest")).contains("state=retrying", "EventRef[id=5,", "five");

        on(registry, "passed", "rule3-oldest", nine);
        assertThat(status(registry, "rule3-oldest")).as("a newer event passing leaves the older one named")
                .contains("state=retrying", "EventRef[id=5,", "five");

        on(registry, "passed", "rule3-oldest", five);
        assertThat(status(registry, "rule3-oldest")).contains("state=running").doesNotContain("EventRef[id=");
    }

    /** Catches /health and ops status listing a stored row of a subscription the app no longer declares (rust round 2). */
    @Test
    void theListingsNameOnlyDeclaredSubscriptions() {
        database.getCollection("subscriptions").insertOne(new org.bson.Document("_id", "projection_gone_1").append("id", "projection_gone_1")
                .append("state", "halted").append("event_id", "4").append("event_type", "app.thing.done").append("error", "x")
                .append("attempts", 3).append("since", "2026-01-01T00:00:00Z"));
        database.getCollection("subscriptions").insertOne(new org.bson.Document("_id", "projection_kept_1").append("id", "projection_kept_1")
                .append("state", "running").append("attempts", 0).append("since", "2026-01-01T00:00:00Z"));
        Object registry = probe("declaring", database, java.util.List.of("projection_kept_1", "policy_new_1"));
        assertThat(on(registry, "halted").toString()).isEqualTo("[]");
        assertThat(on(registry, "statuses").toString()).isEqualTo("[Status[id=policy_new_1, state=running, event=null, error=null, "
                + "attempts=0, since=null], Status[id=projection_kept_1, state=running, event=null, error=null, attempts=0, "
                + "since=2026-01-01T00:00:00Z]]");
    }
}
