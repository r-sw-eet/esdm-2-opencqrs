package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The outbound handler rule (1002 section 16) on the emitted runtime and a real status store: one run is one
 * attempt of two rounds; a run the provider answered without 2xx counts, an unreachable provider only retries.
 */
class OutboundRuleTest {

    private static final String NAME = "w3-opencqrs-t-mongo-out";
    private static final int MONGO_PORT = Containers.freePort();
    private static final int PROVIDER_PORT = Containers.freePort();
    private static final int NOBODY_PORT = Containers.freePort();
    private static final String HANDLER = "handler_sync_contact_1";

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.util.*;
            public final class Drive {
                public static final List<Long> PAUSES = new java.util.concurrent.CopyOnWriteArrayList<>();
                public static void recordPauses() { PAUSES.clear(); Failure.pause = PAUSES::add; }
                public static List<Long> pausesSeen() { return PAUSES; }
                public static void stopAfter(int pauses) {
                    PAUSES.clear();
                    Failure.pause = millis -> { PAUSES.add(millis); if (PAUSES.size() >= pauses) throw new InterruptedException(); };
                }
                public static boolean handle(com.mongodb.client.MongoDatabase database, String url) throws Exception {
                    Registry registry = new Registry(database);
                    registry.register("%s");
                    External.Call call = new External.Call("crm", "upsert-contact", "POST", url, null, 1, 1L);
                    List<External.Effect> effects = List.of(key -> External.send(call, Map.of("email", "a@b.c"), key));
                    return Failure.handleOrHalt(registry, "%s", new Registry.EventRef("42", "crm.contact.changed"),
                            () -> External.runEffects("sync-contact", "%s", "42", effects)) == Failure.Outcome.DONE;
                }
            }
            """.formatted(HANDLER, HANDLER, HANDLER);

    private static HttpServer provider;
    private static MongoClient client;
    private static MongoDatabase database;
    private static InMemoryJava runtime;
    private static final AtomicInteger calls = new AtomicInteger();

    @BeforeAll
    static void start() throws IOException {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", PROVIDER_PORT), 0);
        provider.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/slow")) {
                try {
                    Thread.sleep(11_000);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                exchange.sendResponseHeaders(200, -1);
            } else {
                exchange.sendResponseHeaders(path.startsWith("/limited") ? 429 : 500, -1);
            }
            exchange.close();
        });
        provider.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        provider.start();
        client = MongoClients.create(Containers.mongo(NAME, MONGO_PORT));
        database = client.getDatabase("outbound");
        runtime = RuntimeHarness.compile(false, Map.of("t.drive.Drive", DRIVE));
    }

    @AfterAll
    static void stop() {
        if (provider != null) {
            provider.stop(0);
        }
        if (client != null) {
            client.close();
        }
        Containers.remove(NAME);
    }

    @BeforeEach
    void fresh() {
        database.drop();
        calls.set(0);
    }

    private Document status() {
        return database.getCollection("subscriptions").find(new Document("_id", HANDLER)).first();
    }

    /** Catches a 5xx answer read as transient: a provider that always fails kept the handler retrying for ever. */
    @Test
    void aProviderThatAnswers500CountsEachRunAndHaltsAtThree() {
        runtime.call("t.drive.Drive", "recordPauses");

        Object done = runtime.call("t.drive.Drive", "handle", database, "http://127.0.0.1:" + PROVIDER_PORT + "/contacts");

        assertThat(done).isEqualTo(false);
        assertThat(status().getString("state")).isEqualTo("halted");
        assertThat(status().getInteger("attempts")).isEqualTo(3);
        assertThat(status().getString("error")).contains("HTTP 500");
        assertThat(calls.get()).as("three runs of two rounds each").isEqualTo(6);
    }

    /** Catches a 429 read as a pause request: a provider that keeps limiting halts the handler like any refusal. */
    @Test
    void aProviderThatAnswers429CountsEachRunAndHaltsAtThree() {
        // A halt takes two pauses; a 429 read as transient would retry on and be stopped at the fifth.
        runtime.call("t.drive.Drive", "stopAfter", 5);

        try {
            runtime.call("t.drive.Drive", "handle", database, "http://127.0.0.1:" + PROVIDER_PORT + "/limited");
        } catch (AssertionError | RuntimeException stopped) {
            // stopped as a shutdown would
        }

        assertThat(status().getString("state")).isEqualTo("halted");
        assertThat(status().getInteger("attempts")).isEqualTo(3);
        assertThat(status().getString("error")).contains("HTTP 429");
    }

    /** Catches an answer that never comes counted or waited for without bound: OUTBOUND_TIMEOUT_MS ends it as transient. */
    @Test
    void aProviderThatNeverAnswersInTimeOnlyRetriesAndNeverCounts() {
        runtime.call("t.drive.Drive", "stopAfter", 1);
        long start = System.nanoTime();

        try {
            runtime.call("t.drive.Drive", "handle", database, "http://127.0.0.1:" + PROVIDER_PORT + "/slow");
        } catch (AssertionError | RuntimeException stopped) {
            // the first pause ends the run, as a shutdown would
        }

        long seconds = java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
        Document status = status();
        assertThat(status.getString("state")).isEqualTo("retrying");
        assertThat(status.get("attempts", 0)).isZero();
        assertThat(seconds).as("two rounds of at most 10 s each and their pause").isBetween(20L, 24L);
    }

    /** Catches an unreachable provider counted like a refusal: no attempt reached it, so the run only retries. */
    @Test
    void anUnreachableProviderOnlyRetriesAndNeverCounts() {
        runtime.call("t.drive.Drive", "stopAfter", 3);

        try {
            runtime.call("t.drive.Drive", "handle", database, "http://127.0.0.1:" + NOBODY_PORT + "/contacts");
        } catch (AssertionError | RuntimeException stopped) {
            // the third pause ends the run, as a shutdown would
        }

        Document status = status();
        assertThat(status.getString("state")).isEqualTo("retrying");
        assertThat(status.get("attempts", 0)).isZero();
        assertThat(status.getString("error")).containsIgnoringCase("connect");
        assertThat((List<?>) runtime.call("t.drive.Drive", "pausesSeen")).hasSize(3);
    }
}
