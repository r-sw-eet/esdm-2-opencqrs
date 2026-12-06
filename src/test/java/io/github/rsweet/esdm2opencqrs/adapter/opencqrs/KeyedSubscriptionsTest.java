package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The emitted subscription runner on a real EventSourcingDB and a real Mongo: the feed, its lanes by key, the
 * durable cursor and the halt. Each test reads its own event types, so the events of the others pass over.
 */
class KeyedSubscriptionsTest {

    private static final String ESDB = "w3-opencqrs-t-esdb";
    private static final String MONGO = "w3-opencqrs-t-mongo";
    private static final int ESDB_PORT = 18870;
    private static final int MONGO_PORT = 18871;

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.net.URI;
            import java.util.*;
            import java.util.concurrent.*;
            import tools.jackson.databind.json.JsonMapper;
            public final class Drive implements Subscription.Definition {
                private final String id;
                private final String type;
                public final List<String> handled = new CopyOnWriteArrayList<>();
                public final Set<String> poison = ConcurrentHashMap.newKeySet();
                public final Map<String, CountDownLatch> gates = new ConcurrentHashMap<>();
                public final Map<String, CountDownLatch> deaf = new ConcurrentHashMap<>();
                public final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
                public Drive(String id, String type) {
                    this.id = id;
                    this.type = type;
                }
                public String id() { return id; }
                public Subscription.Start start() { return Subscription.Start.BEGINNING; }
                public Map<String, Class<?>> types() { return Map.of(type, Map.class); }
                public Object key(Object event, Subscription.Event raw) { return ((Map<?, ?>) event).get("key"); }
                public void handle(Object event, Subscription.Event raw) {
                    String name = String.valueOf(((Map<?, ?>) event).get("name"));
                    calls.incrementAndGet();
                    CountDownLatch quiet = deaf.get(name);
                    for (boolean open = quiet == null; !open; ) {
                        try {
                            open = quiet.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException lost) {
                            // a driver call that swallows the interrupt and carries on
                        }
                    }
                    CountDownLatch gate = gates.get(name);
                    if (gate != null) {
                        try {
                            gate.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            throw new Failure.Stopped("stopped at the gate");
                        }
                    }
                    if (poison.contains(name)) {
                        throw new IllegalStateException("poison " + name);
                    }
                    handled.add(name);
                }
                public static void install() {
                    Failure.pause = millis -> Thread.sleep(Math.min(millis, 20));
                    Subscription.decoder = (raw, type) -> {
                        Map<?, ?> payload = (Map<?, ?>) raw.data().get("payload");
                        if (payload.containsKey("undecodable")) {
                            throw new IllegalArgumentException("cannot decode " + raw.id());
                        }
                        return payload;
                    };
                }
                public static Store store(String url, String token) {
                    return new Store(URI.create(url), token, JsonMapper.builder().build());
                }
                public static Thread run(Drive definition, Store store, com.mongodb.client.MongoDatabase database) {
                    Subscription subscription = new Subscription(definition, store, new Registry(database), new Cursor(database));
                    return Thread.ofPlatform().daemon().start(() -> {
                        try {
                            subscription.run();
                        } catch (InterruptedException stopped) {
                            // the worker stops
                        }
                    });
                }
                public static Long append(Store store, String subject, String type, Map<String, Object> payload) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("payload", payload);
                    data.put("nimbusMeta", Map.of());
                    store.append(List.of(Map.of("source", "https://t.io", "subject", subject, "type", type, "data", data)),
                            List.of());
                    return store.head();
                }
                public static Registry registry(com.mongodb.client.MongoDatabase database) {
                    return new Registry(database);
                }
                // Millis until a blocked read of a caught-up feed returns after close, or -1 when it stays blocked.
                public static long closeUnblocks(Store store) throws Exception {
                    Store.Feed feed = store.observe(store.head());
                    CompletableFuture<Object> read = CompletableFuture.supplyAsync(() -> {
                        try {
                            return feed.next();
                        } catch (Exception e) {
                            return e;
                        }
                    });
                    Thread.sleep(300);
                    if (read.isDone()) {
                        throw new IllegalStateException("the read did not block: " + read.get());
                    }
                    long started = System.nanoTime();
                    feed.close();
                    try {
                        read.get(5, TimeUnit.SECONDS);
                        return (System.nanoTime() - started) / 1_000_000;
                    } catch (TimeoutException blocked) {
                        return -1;
                    }
                }
                public static int lane(Object key) {
                    return Math.floorMod(String.valueOf(key).hashCode(), Subscription.IN_FLIGHT);
                }
            }
            """;

    private static String url;
    private static MongoClient client;
    private static MongoDatabase database;
    private static InMemoryJava runtime;
    private static Object store;
    private final List<Thread> running = new java.util.ArrayList<>();

    @BeforeAll
    static void start() {
        url = Containers.esdb(ESDB, ESDB_PORT);
        client = MongoClients.create(Containers.mongo(MONGO, MONGO_PORT));
        database = client.getDatabase("runner");
        runtime = RuntimeHarness.compile(false, Map.of("t.drive.Drive", DRIVE));
        runtime.call("t.drive.Drive", "install");
        store = runtime.call("t.drive.Drive", "store", url, Containers.ESDB_TOKEN);
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        Containers.remove(ESDB);
        Containers.remove(MONGO);
    }

    @AfterEach
    void stopRunners() throws InterruptedException {
        for (Thread thread : running) {
            thread.interrupt();
            thread.join(5_000);
        }
        running.clear();
    }

    private Object definition(String id, String type) {
        try {
            return runtime.type("t.drive.Drive").getConstructor(String.class, String.class).newInstance(id, type);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private Thread run(Object definition, Object onStore) {
        Thread thread = (Thread) runtime.call("t.drive.Drive", "run", definition, onStore, database);
        running.add(thread);
        return thread;
    }

    private static long append(String type, Map<String, Object> payload) {
        return (Long) runtime.call("t.drive.Drive", "append", store, "/t/" + payload.get("key"), type, payload);
    }

    private static Map<String, Object> event(String key, String name) {
        return Map.of("key", key, "name", name);
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object definition, String name) {
        try {
            return (T) definition.getClass().getField(name).get(definition);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static List<String> handled(Object definition) {
        return field(definition, "handled");
    }

    private static Document status(String id) {
        Document document = database.getCollection("subscriptions").find(new Document("_id", id)).first();
        return document == null ? new Document() : document;
    }

    private static Long cursor(String id) {
        Object position = status(id).get("position");
        return position == null ? null : ((Number) position).longValue();
    }

    private static void await(String what, BooleanSupplier condition) {
        await(what, condition, Duration.ofSeconds(20));
    }

    private static void await(String what, BooleanSupplier condition, Duration within) {
        long deadline = System.nanoTime() + within.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting until " + what);
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private static void settle() {
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Catches a type no handler takes counted as a failure, or the cursor held before it. */
    @Test
    void typesNoHandlerTakesArePassedOverAndTheCursorMovesPastThem() {
        String type = "io.t.pass-over";
        Object definition = definition("sub_pass_over_1", type);
        append(type, event("k1", "first"));
        append("io.t.nobody-takes-this", Map.of("anything", true));
        long last = append(type, event("k2", "last"));

        run(definition, store);

        await("both handled", () -> field(definition, "handled").equals(List.of("first", "last")) ||
                handled(definition).size() == 2);
        await("cursor at the last event", () -> Long.valueOf(last).equals(cursor("sub_pass_over_1")));
        assertThat(status("sub_pass_over_1").getString("state")).isEqualTo("running");
        assertThat(status("sub_pass_over_1").get("failures")).isNull();
    }

    /**
     * Catches an event of a handled type that cannot be decoded skipped (or retried for ever): it counts like
     * any failure and halts the subscription at the third, and the cursor never passes it.
     */
    @Test
    void anUndecodableEventOfAHandledTypeHaltsAtTheThirdFailureAndHoldsTheCursor() {
        String type = "io.t.undecodable";
        Object definition = definition("sub_undecodable_1", type);
        long first = append(type, event("k1", "first"));
        long bad = append(type, Map.of("key", "k1", "name", "bad", "undecodable", true));
        long after = append(type, event("k2", "after"));

        run(definition, store);

        await("halted", () -> "halted".equals(status("sub_undecodable_1").getString("state")));
        settle();
        Document halted = status("sub_undecodable_1");
        assertThat(halted.getString("event_id")).isEqualTo(String.valueOf(bad));
        assertThat(halted.getString("event_type")).isEqualTo(type);
        assertThat(halted.getInteger("attempts")).isEqualTo(3);
        assertThat(halted.getString("error")).contains("cannot decode");
        assertThat(handled(definition)).containsExactly("first");
        assertThat(cursor("sub_undecodable_1")).as("the cursor stops before the failed event").isEqualTo(first);

        assertThat(runtime.call("t.support.Ops", "opsSkip", registry(), "sub_undecodable_1", String.valueOf(bad)))
                .isEqualTo(0);
        await("caught up", () -> Long.valueOf(after).equals(cursor("sub_undecodable_1")));
        assertThat(handled(definition)).containsExactly("first", "after");
        assertThat(status("sub_undecodable_1").getString("skip")).as("the skip is used up").isNull();
        assertThat(status("sub_undecodable_1").getString("state")).isEqualTo("running");
    }

    private static Object registry() {
        return runtime.call("t.drive.Drive", "registry", database);
    }

    /** Catches one key's slow event holding every other key: lanes by key run side by side, each in stream order. */
    @Test
    void eventsOfOneKeyApplyInOrderWhileOtherKeysGoOn() {
        assertThat(runtime.call("t.drive.Drive", "lane", "slow")).isNotEqualTo(runtime.call("t.drive.Drive", "lane", "quick"));
        String type = "io.t.lanes";
        Object definition = definition("sub_lanes_1", type);
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        KeyedSubscriptionsTest.<Map<String, java.util.concurrent.CountDownLatch>>field(definition, "gates").put("slow-1", gate);
        long slow = append(type, event("slow", "slow-1"));
        append(type, event("slow", "slow-2"));
        append(type, event("quick", "quick-1"));
        long quick = append(type, event("quick", "quick-2"));

        run(definition, store);

        await("the other key went on", () -> handled(definition).size() == 2);
        assertThat(handled(definition)).containsExactly("quick-1", "quick-2");
        settle();
        assertThat(cursor("sub_lanes_1")).as("the cursor waits for the slow event").satisfiesAnyOf(
                position -> assertThat(position).isNull(), position -> assertThat(position).isLessThan(slow));

        gate.countDown();
        await("all handled", () -> handled(definition).size() == 4);
        List<?> handled = field(definition, "handled");
        assertThat(handled.indexOf("slow-1")).isLessThan(handled.indexOf("slow-2"));
        await("cursor at the end", () -> Long.valueOf(quick).equals(cursor("sub_lanes_1")));
    }

    /**
     * Catches a halt on one key that lets the cursor run past it on the others' progress: after a restart the
     * halted event would never be read again.
     */
    @Test
    void aHaltOnOneKeyStopsTheCursorBeforeItUntilOpsRetry() throws InterruptedException {
        String type = "io.t.halt";
        Object definition = definition("sub_halt_1", type);
        KeyedSubscriptionsTest.<java.util.Set<String>>field(definition, "poison").add("bad");
        long before = append(type, event("other", "before"));
        long bad = append(type, event("stuck", "bad"));
        append(type, event("other", "later"));
        long last = append(type, event("stuck", "after-bad"));

        Thread runner = run(definition, store);
        await("halted", () -> "halted".equals(status("sub_halt_1").getString("state")));
        settle();
        assertThat(status("sub_halt_1").getString("event_id")).isEqualTo(String.valueOf(bad));
        assertThat(cursor("sub_halt_1")).isEqualTo(before);
        assertThat(handled(definition)).doesNotContain("after-bad");

        runner.interrupt();
        runner.join(5_000);
        Object restarted = definition("sub_halt_1", type);
        run(restarted, store);
        settle();
        assertThat(status("sub_halt_1").getString("state")).as("a restart keeps the halt").isEqualTo("halted");
        assertThat(handled(restarted)).isEmpty();

        assertThat(runtime.call("t.support.Ops", "opsRetry", registry(), "sub_halt_1"))
                .isEqualTo(0);
        KeyedSubscriptionsTest.<java.util.Set<String>>field(restarted, "poison").clear();
        await("caught up", () -> Long.valueOf(last).equals(cursor("sub_halt_1")));
        assertThat(handled(restarted)).contains("bad", "after-bad").doesNotContain("before");
    }

    /** Catches a read failure counted towards a halt or shown without its place: it retries, shown on the cursor. */
    @Test
    void aStoreOutOfReachIsRetriedAndShownAtTheCursor() {
        String id = "sub_unreachable_1";
        database.getCollection("subscriptions").insertOne(new Document("_id", id).append("id", id)
                .append("state", "running").append("attempts", 0).append("position", 5L));
        Object nowhere = runtime.call("t.drive.Drive", "store", "http://127.0.0.1:18879", Containers.ESDB_TOKEN);

        run(definition(id, "io.t.unreachable"), nowhere);

        await("retrying", () -> "retrying".equals(status(id).getString("state")));
        settle();
        Document retrying = status(id);
        assertThat(retrying.getString("state")).isEqualTo("retrying");
        assertThat(retrying.getString("event_id")).isEqualTo("5");
        assertThat(retrying.getString("event_type")).isEqualTo("read-after");
        assertThat(retrying.get("failures")).as("never counted").isNull();
        assertThat(retrying.getString("retryingSince")).isNotNull();
    }

    /** Catches a feed that gives up when the store restarts: it reads again from its cursor and misses nothing. */
    @Test
    void aStoreThatEndsTheStreamIsReadAgainFromTheCursor() {
        String type = "io.t.restart";
        Object definition = definition("sub_restart_1", type);
        append(type, event("k", "before-restart"));
        run(definition, store);
        await("handled", () -> handled(definition).contains("before-restart"));

        Containers.stop(ESDB);
        await("retrying while the store is gone", () -> "retrying".equals(status("sub_restart_1").getString("state")));
        Containers.restart(ESDB);
        Containers.await(() -> Containers.portOpen(ESDB_PORT) && runtime.call("t.drive.Drive", "store", url,
                Containers.ESDB_TOKEN) != null && headReadable());
        long after = append(type, event("k", "after-restart"));

        // A long outage grows the read backoff to MAX_DELAY_MS (30 s): the wait covers one full pause.
        await("handled after the restart", () -> handled(definition).contains("after-restart"), Duration.ofSeconds(45));
        await("cursor moved", () -> Long.valueOf(after).equals(cursor("sub_restart_1")));
        assertThat(handled(definition)).containsExactly("before-restart", "after-restart");
        await("running again", () -> "running".equals(status("sub_restart_1").getString("state")));
        Document failures = (Document) status("sub_restart_1").get("failures");
        assertThat(failures == null ? Map.of() : failures).as("no count left after the read passed").isEmpty();
    }

    /** Catches a quiet feed left `retrying` after the store came back: only an event read used to clear the outage. */
    @Test
    void aQuietFeedRunsAgainOnceTheStoreIsBackWithoutANewEvent() {
        String id = "sub_quiet_outage_1";
        run(definition(id, "io.t.quiet-outage"), store);
        await("registered", () -> status(id) != null);

        Containers.stop(ESDB);
        await("retrying while the store is gone", () -> "retrying".equals(status(id).getString("state")));
        Containers.restart(ESDB);
        Containers.await(() -> Containers.portOpen(ESDB_PORT));

        try {
            await("running again with no event written", () -> "running".equals(status(id).getString("state")), Duration.ofSeconds(45));
        } catch (AssertionError e) {
            throw new AssertionError(e.getMessage() + ": " + status(id).toJson(), e);
        }
        assertThat(status(id).getString("event_id")).isNull();
        assertThat(status(id).get("failures")).as("an outage is never counted").isNull();
    }

    private static boolean headReadable() {
        try {
            runtime.call("t.drive.Drive", "append", store, "/t/ping", "io.t.ping", Map.of("key", "ping"));
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Catches a restarted runner that reads its history again: every event is handled once across a restart. */
    @Test
    void aRestartedRunnerGoesOnFromItsCursor() throws InterruptedException {
        String type = "io.t.resume";
        Object first = definition("sub_resume_1", type);
        long one = append(type, event("k", "one"));
        Thread runner = run(first, store);
        await("one handled", () -> Long.valueOf(one).equals(cursor("sub_resume_1")));
        runner.interrupt();
        runner.join(5_000);

        long two = append(type, event("k", "two"));
        Object second = definition("sub_resume_1", type);
        run(second, store);

        await("two handled", () -> Long.valueOf(two).equals(cursor("sub_resume_1")));
        assertThat(handled(second)).containsExactly("two");
    }

    /** Catches a halt that only ends the pass on the next event: with a quiet feed the repair was never picked up. */
    @Test
    void aRepairIsPickedUpWhileTheFeedStaysQuiet() {
        String type = "io.t.quiet";
        Object definition = definition("sub_quiet_1", type);
        KeyedSubscriptionsTest.<java.util.Set<String>>field(definition, "poison").add("bad");
        long bad = append(type, event("k", "bad"));
        run(definition, store);
        await("halted", () -> "halted".equals(status("sub_quiet_1").getString("state")));

        KeyedSubscriptionsTest.<java.util.Set<String>>field(definition, "poison").clear();
        assertThat(runtime.call("t.support.Ops", "opsRetry", registry(), "sub_quiet_1")).isEqualTo(0);

        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!handled(definition).contains("bad") && System.nanoTime() < deadline) {
            settle();
        }
        assertThat(handled(definition)).as("handled within 10 s with no new event").containsExactly("bad");
        await("cursor moved", () -> Long.valueOf(bad).equals(cursor("sub_quiet_1")));
    }

    /** Reports whether closing a caught-up EventSourcingDB feed unblocks its pending read (the pass no longer relies on it). */
    @Test
    void closingACaughtUpFeedEndsItsPendingRead() {
        long millis = (Long) runtime.call("t.drive.Drive", "closeUnblocks", store);
        assertThat(millis).as("millis until the blocked read returned, -1 when it stayed blocked").isBetween(0L, 5_000L);
    }

    /**
     * Catches a decode or key step that clears the stored count on success: an event with two failures on record
     * needed three more after a restart, so a crash-looping event never halted.
     */
    @Test
    void aCountOnRecordIsNotClearedByTheKeyStep() {
        String type = "io.t.counted";
        String id = "sub_counted_1";
        Object definition = definition(id, type);
        KeyedSubscriptionsTest.<java.util.Set<String>>field(definition, "poison").add("bad");
        long bad = append(type, event("k", "bad"));
        database.getCollection("subscriptions").insertOne(new Document("_id", id).append("id", id).append("state", "retrying")
                .append("attempts", 2).append("event_id", String.valueOf(bad)).append("event_type", type)
                .append("failures", new Document(String.valueOf(bad), 2)));

        run(definition, store);

        await("halted", () -> "halted".equals(status(id).getString("state")));
        assertThat(status(id).getInteger("attempts")).isEqualTo(3);
        assertThat(KeyedSubscriptionsTest.<java.util.concurrent.atomic.AtomicInteger>field(definition, "calls").get())
                .as("one more failure halts it").isEqualTo(1);
    }

    /** Catches a cursor saved only when the pass ends, or lost for good once its record is gone. */
    @Test
    void theCursorIsSavedWhileRunningAndAgainAfterItsRecordWasDeleted() {
        String type = "io.t.saved";
        String id = "sub_saved_1";
        Object definition = definition(id, type);
        long first = append(type, event("k", "first"));
        run(definition, store);
        await("saved while running", () -> Long.valueOf(first).equals(cursor(id)));

        database.getCollection("subscriptions").deleteOne(new Document("_id", id));
        long second = append(type, event("k", "second"));

        await("saved again", () -> Long.valueOf(second).equals(cursor(id)));
        assertThat(handled(definition)).containsExactly("first", "second");
    }

    /** Catches a halt that cuts off work begun before it, or lets a later event of another lane through: neither is on the cursor's line. */
    @Test
    void aHaltLetsEarlierEventsOfOtherLanesFinishAndHoldsLaterOnes() throws InterruptedException {
        String type = "io.t.overfix";
        String slow = "slow";
        String failing = java.util.stream.IntStream.range(0, 64).mapToObj(n -> "failing-" + n)
                .filter(key -> !runtime.call("t.drive.Drive", "lane", key).equals(runtime.call("t.drive.Drive", "lane", slow)))
                .findFirst().orElseThrow();
        Object definition = definition("sub_overfix_1", type);
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        KeyedSubscriptionsTest.<Map<String, java.util.concurrent.CountDownLatch>>field(definition, "gates").put("first", gate);
        KeyedSubscriptionsTest.<java.util.Set<String>>field(definition, "poison").add("second");
        long first = append(type, event(slow, "first"));
        long second = append(type, event(failing, "second"));
        long third = append(type, event(slow, "third"));

        run(definition, store);
        await("halted on the second event", () -> "halted".equals(status("sub_overfix_1").getString("state")));
        assertThat(status("sub_overfix_1").getString("event_id")).isEqualTo(String.valueOf(second));
        assertThat(handled(definition)).as("the first is still being handled").isEmpty();

        gate.countDown();
        await("the first event applied", () -> handled(definition).contains("first"));
        await("the cursor on the first event", () -> Long.valueOf(first).equals(cursor("sub_overfix_1")));
        settle();
        assertThat(handled(definition)).as("nothing after the halt").containsExactly("first");
        assertThat(cursor("sub_overfix_1")).isEqualTo(first);

        KeyedSubscriptionsTest.<java.util.Set<String>>field(definition, "poison").clear();
        assertThat(runtime.call("t.support.Ops", "opsRetry", registry(), "sub_overfix_1")).isEqualTo(0);
        await("caught up", () -> Long.valueOf(third).equals(cursor("sub_overfix_1")));
        assertThat(handled(definition)).containsExactlyInAnyOrder("first", "second", "third");
    }

    /** Catches a lane whose task swallowed the stop interrupt: it waited on its empty queue for ever and the repair never resumed. */
    @Test
    void aLaneThatLosesTheStopInterruptStillEndsAndTheRepairResumes() throws InterruptedException {
        String type = "io.t.deaf";
        String failing = "failing";
        String deafKey = java.util.stream.IntStream.range(0, 64).mapToObj(n -> "deaf-" + n)
                .filter(key -> !runtime.call("t.drive.Drive", "lane", key).equals(runtime.call("t.drive.Drive", "lane", failing)))
                .findFirst().orElseThrow();
        Object definition = definition("sub_deaf_1", type);
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        KeyedSubscriptionsTest.<Map<String, java.util.concurrent.CountDownLatch>>field(definition, "deaf").put("late", gate);
        KeyedSubscriptionsTest.<java.util.Set<String>>field(definition, "poison").add("broken");
        long broken = append(type, event(failing, "broken"));
        long late = append(type, event(deafKey, "late"));

        run(definition, store);
        await("halted on the broken event", () -> "halted".equals(status("sub_deaf_1").getString("state")));
        assertThat(status("sub_deaf_1").getString("event_id")).isEqualTo(String.valueOf(broken));
        gate.countDown();

        KeyedSubscriptionsTest.<java.util.Set<String>>field(definition, "poison").clear();
        assertThat(runtime.call("t.support.Ops", "opsRetry", registry(), "sub_deaf_1")).isEqualTo(0);
        await("caught up after the repair", () -> Long.valueOf(late).equals(cursor("sub_deaf_1")));
        assertThat(handled(definition)).contains("broken", "late");
    }
}
