package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Outbound calls of the emitted runtime against a local HTTP receiver: the idempotency key and failures that reach the rule. */
class ExternalCallsTest {

    private static final int PORT = Containers.freePort();

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.util.*;
            public final class Drive {
                public static External.Call call(String url, int times) {
                    return new External.Call("crm", "upsert-contact", "POST", url, null, times, 1L);
                }
                public static int send(String url, int times, String key) {
                    return External.send(call(url, times), Map.of("email", "a@b.c"), key);
                }
                public static void effects(String url, String subscription, String eventId, List<String> order) {
                    List<External.Effect> effects = new ArrayList<>();
                    effects.add(key -> {
                        order.add("first:" + key);
                        return External.send(call(url + "/first", 1), Map.of(), key);
                    });
                    effects.add(key -> {
                        order.add("unwired:" + key);
                        throw new External.NotWired("crm.unwired has no call");
                    });
                    effects.add(key -> {
                        order.add("third:" + key);
                        return External.send(call(url + "/third", 1), Map.of(), key);
                    });
                    External.runEffects("sync-contact", subscription, eventId, effects);
                }
                public static String classify(Throwable failure) {
                    return String.valueOf(Failure.classify(failure));
                }
            }
            """;

    private static HttpServer server;
    private static InMemoryJava runtime;
    private static final List<String> keys = new CopyOnWriteArrayList<>();
    private static final List<String> paths = new CopyOnWriteArrayList<>();
    private static final AtomicInteger failuresLeft = new AtomicInteger();
    private static volatile int failWith = 503;
    private static volatile String failOn = "";

    @BeforeAll
    static void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
        server.createContext("/", exchange -> {
            keys.add(String.valueOf(exchange.getRequestHeaders().getFirst("Idempotency-Key")));
            paths.add(exchange.getRequestURI().getPath());
            exchange.getRequestBody().readAllBytes();
            boolean fail = exchange.getRequestURI().getPath().endsWith(failOn) && failuresLeft.getAndDecrement() > 0;
            exchange.sendResponseHeaders(fail ? failWith : 200, -1);
            exchange.close();
        });
        server.start();
        runtime = RuntimeHarness.compile(false, Map.of("t.drive.Drive", DRIVE));
    }

    @AfterAll
    static void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @BeforeEach
    void reset() {
        keys.clear();
        paths.clear();
        failuresLeft.set(0);
        failWith = 503;
        failOn = "";
    }

    private static String url() {
        return "http://127.0.0.1:" + PORT + "/calls";
    }

    /** Catches a call without the key, or a new key per attempt: the receiver could not drop a retried call. */
    @Test
    void everyAttemptCarriesTheSameIdempotencyKey() {
        failuresLeft.set(2);
        failOn = "/calls";

        Object status = runtime.call("t.drive.Drive", "send", url(), 3, "handler_sync_contact_1:42:0");

        assertThat(status).isEqualTo(200);
        assertThat(keys).containsExactly("handler_sync_contact_1:42:0", "handler_sync_contact_1:42:0",
                "handler_sync_contact_1:42:0");
    }

    /** Catches keys minted at random or per run: the same event and effect must send the same key after a restart. */
    @Test
    void eachEffectSendsTheCausationOfItsEventAndPlaceAsItsKey() {
        List<String> order = new ArrayList<>();
        runtime.call("t.drive.Drive", "effects", url(), "handler_sync_contact_1", "42", order);
        List<String> firstRun = new ArrayList<>(keys);
        keys.clear();
        runtime.call("t.drive.Drive", "effects", url(), "handler_sync_contact_1", "42", new ArrayList<>());

        assertThat(firstRun).containsExactly("handler_sync_contact_1:42:0", "handler_sync_contact_1:42:2");
        assertThat(keys).as("the same keys when the event is handled again").isEqualTo(firstRun);
        assertThat(order).as("an unwired capability is logged and the next effect still runs")
                .containsExactly("first:handler_sync_contact_1:42:0", "unwired:handler_sync_contact_1:42:1",
                        "third:handler_sync_contact_1:42:2");
    }

    /** Catches a failed call swallowed by the handler: it must reach the subscription, which counts and halts it. */
    @Test
    void aCallThatKeepsFailingReachesTheSubscriptionRule() {
        failuresLeft.set(10);
        failWith = 500;
        failOn = "/first";
        List<String> order = new ArrayList<>();

        assertThatThrownBy(() -> runtime.call("t.drive.Drive", "effects", url(), "handler_sync_contact_1", "43", order))
                .satisfies(e -> assertThat(e.getClass().getSimpleName()).isEqualTo("CallFailed"))
                .satisfies(e -> assertThat(runtime.call("t.drive.Drive", "classify", e)).isEqualTo("FATAL"))
                .hasMessageContaining("crm.upsert-contact failed after 1 attempt(s): HTTP 500");
        assertThat(order).as("no later effect runs before the failed one passed, which gets a second round")
                .containsExactly("first:handler_sync_contact_1:43:0", "first:handler_sync_contact_1:43:0");
        assertThat(paths).containsExactly("/calls/first", "/calls/first");
    }

    /** The emitted handlers and calls pass the key from the effect to the request, on both targets. */
    @Test
    void theEmittedHandlersPassTheKeyThrough() {
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            Map<String, String> files = RuntimeHarness.generate(adapter, "external-systems");
            String calls = files.entrySet().stream().filter(e -> e.getKey().endsWith("/ExternalCalls.java"))
                    .map(Map.Entry::getValue).findFirst().orElseThrow();
            assertThat(calls).contains("String idempotencyKey) {", "body, idempotencyKey);");
            List<String> handlers = files.entrySet().stream()
                    .filter(e -> e.getValue().contains("External.runEffects(")).map(Map.Entry::getKey).toList();
            assertThat(handlers).as(adapter.name()).isNotEmpty();
            for (String handler : handlers) {
                assertThat(files.get(handler)).as(handler).contains(", ID, eventId, effects);")
                        .containsPattern("key -> ExternalCalls\\.\\w+\\(data, Map\\.of\\(\\), key\\)");
            }
        }
    }
}
