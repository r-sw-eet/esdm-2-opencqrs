package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 1002 section 10, blueprint STALL_MS: every EventSourcingDB call, the store port's and the framework client's that
 * commands write through, gives up after 10 s without an answer as an outage (transient), never waits for ever.
 */
class EsdbStallTest {

    private static final int PORT = Containers.freePort();

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.net.URI;
            import java.util.*;
            import tools.jackson.databind.json.JsonMapper;
            public final class Drive {
                public interface Call { void run() throws Exception; }
                public static Store store(String url) {
                    return new Store(URI.create(url), "token", JsonMapper.builder().build());
                }
                // The HTTP client the framework's command client builds from the app's builder bean; it sets no timeout itself.
                public static java.net.http.HttpClient framework() {
                    return Store.httpClient().connectTimeout(java.time.Duration.ofSeconds(5)).build();
                }
                public static Map<String, Call> calls(Store store, java.net.http.HttpClient client, String url) {
                    Map<String, Call> calls = new LinkedHashMap<>();
                    calls.put("load", () -> store.load("/task/1"));
                    calls.put("append", () -> store.append(List.of(), List.of()));
                    calls.put("head", store::head);
                    calls.put("query", () -> store.query(List.of(new Store.Clause("t.x", Map.of("a", 1)))));
                    calls.put("recent", () -> store.recent(5));
                    calls.put("probe", store::probe);
                    calls.put("observe", () -> store.observe(null).next());
                    calls.put("framework write", () -> client.send(java.net.http.HttpRequest.newBuilder(URI.create(url + "/api/v1/write-events"))
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString()));
                    return calls;
                }
                public static Throwable attempt(Call call) {
                    try {
                        call.run();
                        return null;
                    } catch (Throwable failure) {
                        return failure;
                    }
                }
                public static String kind(Throwable failure) {
                    return String.valueOf(Failure.classify(failure));
                }
            }
            """;

    private static ServerSocket silent;
    private static final List<Socket> held = new ArrayList<>();
    private static InMemoryJava runtime;

    @BeforeAll
    static void start() throws IOException {
        silent = new ServerSocket(PORT);
        Thread.ofPlatform().daemon().start(() -> {
            while (!silent.isClosed()) {
                try {
                    Socket socket = silent.accept();
                    synchronized (held) {
                        held.add(socket);
                    }
                } catch (IOException closed) {
                    return;
                }
            }
        });
        runtime = RuntimeHarness.compile(false, Map.of("t.drive.Drive", DRIVE));
    }

    @AfterAll
    static void stop() throws IOException {
        silent.close();
        synchronized (held) {
            for (Socket socket : held) {
                socket.close();
            }
        }
    }

    /** Catches an ESDB call that waits for ever (or 30 s) on a store that took the connection and never answers. */
    @Test
    @SuppressWarnings("unchecked")
    void everyCallOnASilentStoreFailsAsAnOutageWithinTheStallBound() throws Exception {
        String url = "http://127.0.0.1:" + PORT;
        Object store = runtime.call("t.drive.Drive", "store", url);
        Object client = runtime.call("t.drive.Drive", "framework");
        Map<String, Object> calls = (Map<String, Object>) runtime.call("t.drive.Drive", "calls", store, client, url);
        Map<String, CompletableFuture<String>> outcomes = new LinkedHashMap<>();
        long start = System.nanoTime();
        calls.forEach((name, call) -> outcomes.put(name, CompletableFuture.supplyAsync(() -> {
            Throwable failure = (Throwable) runtime.call("t.drive.Drive", "attempt", call);
            long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
            return failure == null ? "answered" : runtime.call("t.drive.Drive", "kind", failure) + " after " + seconds + " s";
        }, java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor())));
        Map<String, String> seen = new LinkedHashMap<>();
        for (Map.Entry<String, CompletableFuture<String>> outcome : outcomes.entrySet()) {
            long left = Math.max(1, 16 - TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start));
            try {
                seen.put(outcome.getKey(), outcome.getValue().get(left, TimeUnit.SECONDS));
            } catch (java.util.concurrent.TimeoutException late) {
                seen.put(outcome.getKey(), "still waiting after 16 s");
            }
        }
        assertThat(seen).as("every call ends as an outage within the 10 s stall bound")
                .allSatisfy((name, outcome) -> assertThat(outcome).matches("TRANSIENT after 1[0-2] s"));
    }

    /** Catches the framework's command client left on its own HTTP client, which waits for an answer without bound. */
    @Test
    void theFrameworkClientIsBuiltFromTheBoundedHttpClient() {
        String configuration = RuntimeHarness.library(new OpenCqrsAdapter()).entrySet().stream()
                .filter(file -> file.getKey().endsWith("/config/StoreConfiguration.java")).findFirst().orElseThrow().getValue();
        assertThat(configuration).contains("public HttpClient.Builder esdbHttpClientBuilder()").contains("return Store.httpClient();");
    }
}
