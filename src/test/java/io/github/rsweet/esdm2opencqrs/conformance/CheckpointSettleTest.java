package io.github.rsweet.esdm2opencqrs.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CheckpointSettleTest {

    private static final String EMPTY = "{\"items\":[],\"total\":0}";
    private static final String FILLED = "{\"items\":[{\"id\":\"t1\",\"title\":\"Ship it\"}],\"total\":1}";

    private HttpServer app;
    private final AtomicLong firstRead = new AtomicLong();
    private volatile long fillAfterMillis;

    @BeforeEach
    void startFakeApp() throws IOException {
        app = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        app.createContext("/tasks/list-tasks", exchange -> {
            firstRead.compareAndSet(0, System.currentTimeMillis());
            boolean filled = System.currentTimeMillis() - firstRead.get() >= fillAfterMillis;
            byte[] body = (filled ? FILLED : EMPTY).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        app.start();
    }

    @AfterEach
    void stopFakeApp() {
        app.stop(0);
    }

    private List<Map<String, Object>> settle(Map<String, Object> checkpoint) throws Exception {
        ConformanceRunner runner = new ConformanceRunner(null, Path.of("."), app.getAddress().getPort(), false);
        return runner.runCheckpoints(List.of(checkpoint), new LinkedHashMap<>());
    }

    /** Catches the old rule (two equal reads one poll apart), which froze a projection lagging 2 s as empty. */
    @Test
    void aReadModelThatFillsAfterTwoSecondsDoesNotSettleEmpty() throws Exception {
        fillAfterMillis = 2_000;

        List<Map<String, Object>> records = settle(Map.of("name", "list-tasks", "get", "tasks/list-tasks"));

        assertThat(records).hasSize(1);
        assertThat(Observations.canonical(records.getFirst().get("body"))).contains("\"total\":1", "Ship it");
    }

    /** Catches a settle that returns on the first matching read instead of waiting out the quiet window. */
    @Test
    void aSettledAnswerHasBeenQuietForTheWholeWindow() throws Exception {
        fillAfterMillis = 0;
        long start = System.nanoTime();

        settle(Map.of("name", "list-tasks", "get", "tasks/list-tasks"));

        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(ConformanceRunner.QUIET.toNanos());
    }
}
