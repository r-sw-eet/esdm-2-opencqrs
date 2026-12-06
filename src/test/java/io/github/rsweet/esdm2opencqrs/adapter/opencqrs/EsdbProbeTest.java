package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Blueprint R3-9: EventSourcingDB is known by its verify-api-token answer, never by a header. A proxy's 503 is an
 * outage, a stranger's 200 a configuration error, 429 transient; the real store passes and refuses a wrong token.
 */
class EsdbProbeTest {

    private static final String NAME = "w3-opencqrs-t-esdb-probe";
    private static final int PORT = Containers.freePort();
    private static final int STRANGER_PORT = Containers.freePort();

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.net.URI;
            import tools.jackson.databind.json.JsonMapper;
            public final class Drive {
                // A probe that meets a stray answer twice (a 404 of a store not ready), then the store.
                public static Runnable strayTwice() {
                    int[] calls = {0};
                    return () -> {
                        if (calls[0]++ < 2) {
                            throw new Store.Rejected(404, "not found");
                        }
                    };
                }
                public static String probe(String url, String token) {
                    try {
                        new Store(URI.create(url), token, JsonMapper.builder().build()).probe();
                        return "passed";
                    } catch (RuntimeException failure) {
                        return Failure.misconfigured(failure) ? "misconfigured" : String.valueOf(Failure.classify(failure));
                    }
                }
            }
            """;

    private static String url;
    private static HttpServer stranger;
    private static volatile int status;
    private static volatile String body;
    private static volatile boolean stall;
    private static InMemoryJava runtime;

    @BeforeAll
    static void start() throws IOException {
        url = Containers.esdb(NAME, PORT);
        stranger = HttpServer.create(new InetSocketAddress("127.0.0.1", STRANGER_PORT), 0);
        stranger.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, stall ? 0 : bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes, 0, stall ? 1 : bytes.length);
                out.flush();
                if (stall) {
                    Thread.sleep(30_000);
                }
            } catch (InterruptedException | IOException gone) {
                Thread.currentThread().interrupt();
            }
        });
        stranger.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        stranger.start();
        runtime = RuntimeHarness.compile(false, Map.of("t.drive.Drive", DRIVE));
    }

    @AfterAll
    static void stop() {
        stranger.stop(0);
        Containers.remove(NAME);
    }

    private static String probeTheStranger(int answer, String text, boolean stalls) {
        status = answer;
        body = text;
        stall = stalls;
        return (String) runtime.call("t.drive.Drive", "probe", "http://127.0.0.1:" + STRANGER_PORT, "token");
    }

    @Test
    void theProbePassesOnTheRealEventSourcingDbAndNamesAWrongTokenMisconfigured() {
        assertThat(runtime.call("t.drive.Drive", "probe", url, Containers.ESDB_TOKEN)).isEqualTo("passed");
        assertThat(runtime.call("t.drive.Drive", "probe", url, "not-the-token")).isEqualTo("misconfigured");
    }

    /** Catches a store known by its status alone: any 200 passed, a proxy's 429 was no outage. */
    @Test
    void theAnswerOfTheStoreTellsAnOutageFromAStranger() {
        assertThat(probeTheStranger(200, "ok", false)).as("a stranger answering 200").isEqualTo("misconfigured");
        assertThat(probeTheStranger(200, "{\"type\":\"io.example.other\"}", false)).isEqualTo("misconfigured");
        assertThat(probeTheStranger(503, "<html>bad gateway</html>", false)).as("a proxy without the store").isEqualTo("TRANSIENT");
        assertThat(probeTheStranger(502, "", false)).isEqualTo("TRANSIENT");
        assertThat(probeTheStranger(429, "slow down", false)).isEqualTo("TRANSIENT");
        assertThat(probeTheStranger(200, "{\"type\":\"io.eventsourcingdb.api.api-token-verified\"}", false))
                .as("the store's own answer, whatever its headers").isEqualTo("passed");
    }

    /** Catches a probe answer read without a bound: a body that stops after its first byte is an outage within STALL_MS. */
    @Test
    void aProbeAnswerThatFallsSilentIsAnOutageWithinTheStallBound() {
        long start = System.nanoTime();
        assertThat(probeTheStranger(200, "{\"type\":\"io.eventsourcingdb.api.api-token-verified\"}", true)).isEqualTo("TRANSIENT");
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start)).isBetween(9L, 13L);
    }

    /** Catches a boot that ends on any error not called transient: only a configuration error ends it (exit 78). */
    @Test
    void theBootProbeWaitsOutAnythingButAConfigurationError() throws Exception {
        java.lang.reflect.Method probe = runtime.type("t.support.Worker").getDeclaredMethod("probe", String.class, Runnable.class);
        probe.setAccessible(true);
        probe.invoke(null, "eventStore", runtime.call("t.drive.Drive", "strayTwice"));
    }
}
