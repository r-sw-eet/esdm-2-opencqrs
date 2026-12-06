package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The r4 halt-counting rule (1002 section 12) on the emitted Failure and Registry against a real
 * Mongo: a real refusal is durable, so its count write waits out a status-store outage instead of
 * being taken for a transient - otherwise the store sees more real attempts than the halt counts
 * (the r4 bench saw 4 real refusals, attempts 3).
 */
class HaltCountingTest {

    private static final String NAME = "w3-opencqrs-t-mongo-count";
    private static final int PORT = Containers.freePort();

    /** Test hooks in the runtime's own package; Flaky misses one status write, as an outage would. */
    private static final String PROBE = """
            package t.support;
            public final class Probe {
                public static final java.util.List<Long> PAUSES = new java.util.concurrent.CopyOnWriteArrayList<>();
                public static final java.util.concurrent.atomic.AtomicInteger REFUSALS = new java.util.concurrent.atomic.AtomicInteger();
                public static void recordPauses() { PAUSES.clear(); REFUSALS.set(0); Failure.pause = PAUSES::add; }
                public static int refusals() { return REFUSALS.get(); }
                public static Registry flaky(com.mongodb.client.MongoDatabase database, int outages) {
                    return new Registry(database) {
                        private int left = outages;
                        @Override public int failed(String id, Registry.EventRef event, String error) {
                            if (left-- > 0) {
                                throw new RuntimeException(new com.mongodb.MongoSocketOpenException("refused", new com.mongodb.ServerAddress()));
                            }
                            return super.failed(id, event, error);
                        }
                    };
                }
                public static boolean counting(Registry registry, String id, String eventId) throws Exception {
                    return Failure.handleOrHalt(registry, id, new Registry.EventRef(eventId, "app.thing.done"),
                            () -> { REFUSALS.incrementAndGet(); throw new IllegalStateException("row refused"); })
                            == Failure.Outcome.DONE;
                }
            }
            """;

    private static MongoClient client;
    private static MongoDatabase database;
    private static InMemoryJava runtime;

    @BeforeAll
    static void start() {
        client = MongoClients.create(Containers.mongo(NAME, PORT));
        database = client.getDatabase("count");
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

    private static Document stored(String id) {
        return database.getCollection("subscriptions").find(new Document("_id", id)).first();
    }

    /** The baseline: every refusal counts, the third halts. */
    @Test
    void aRefusedRowHaltsAtThreeCountedAttempts() throws Exception {
        Object registry = probe("flaky", database, 0);
        on(registry, "register", "rule-count-plain");

        boolean passed = (boolean) probe("counting", registry, "rule-count-plain", "7");

        assertThat(passed).isFalse();
        assertThat(stored("rule-count-plain")).containsEntry("state", "halted").containsEntry("attempts", 3);
        assertThat(probe("refusals")).isEqualTo(3);
    }

    /**
     * The r4 loss: one status write in an outage. The refusal already happened, so the count must
     * be stored anyway (waiting the outage out); a code that re-classes it as transient lets the
     * row be refused again, and the store sees more real refusals than the halt counts.
     */
    @Test
    void aRefusalDuringAStatusStoreOutageStillCountsAndHaltsAtThree() throws Exception {
        Object registry = probe("flaky", database, 1);
        on(registry, "register", "rule-count-outage");

        boolean passed = (boolean) probe("counting", registry, "rule-count-outage", "7");

        assertThat(passed).isFalse();
        assertThat((int) stored("rule-count-outage").getInteger("attempts")).as("the count names every real refusal").isEqualTo(3);
        assertThat(probe("refusals")).as("the row is refused exactly 3 times").isEqualTo(3);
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
}
