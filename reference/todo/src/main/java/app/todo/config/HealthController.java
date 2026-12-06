package app.todo.config;

import app.todo.support.Registry;
import app.todo.support.Store;
import app.todo.support.Worker;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The app's health, read from the stores: the api reports what the worker does without sharing its memory. */
@RestController
public class HealthController {

    // A store that takes the connection but never answers must not hold a health route past its caller's deadline.
    public static final long HEALTH_READ_DEADLINE_MS = 2_000;
    private static final ExecutorService READS = Executors.newVirtualThreadPerTaskExecutor();

    private final MongoTemplate mongo;
    private final Store store;
    private final Registry registry;

    public HealthController(MongoTemplate mongo, Store store, Registry registry) {
        this.mongo = mongo;
        this.store = store;
        this.registry = registry;
    }

    private record Feeds(List<Registry.Status> halted, List<Registry.Degraded> degraded) {}

    @GetMapping("/health")
    public Map<String, Object> health() {
        Future<?> readStoreAnswer = READS.submit(() -> {
            Worker.probeReadStore(mongo);
            return true;
        });
        Future<?> eventStoreAnswer = READS.submit(store::probe);
        Future<Feeds> feedsAnswer = READS.submit(() -> new Feeds(registry.halted(), registry.degraded()));
        Future<List<Registry.HaltedProcess>> processesAnswer = READS.submit(registry::haltedProcesses);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HEALTH_READ_DEADLINE_MS);
        String readStore = answers(readStoreAnswer, deadline);
        String eventStore = answers(eventStoreAnswer, deadline);
        Feeds feeds = within(feedsAnswer, deadline);
        List<Registry.HaltedProcess> processes = within(processesAnswer, deadline);

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("httpApi", "OK");
        status.put("eventStore", eventStore);
        status.put("readStore", readStore);
        status.put("eventSourcingDB", eventStore);
        status.put("mongoDb", readStore);
        status.put("subscriptions", feeds == null ? "ERROR"
                : !feeds.halted().isEmpty() ? "HALTED" : !feeds.degraded().isEmpty() ? "DEGRADED" : "OK");
        // A halted process manager instance is not a halted feed: it gets a field of its own.
        status.put("processes", processes == null ? "ERROR" : processes.isEmpty() ? "OK" : "HALTED");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status);
        body.put("haltedSubscriptions", feeds == null ? List.of() : feeds.halted());
        body.put("haltedProcesses", processes == null ? List.of() : processes);
        body.put("degraded", feeds == null ? List.of() : feeds.degraded());
        return body;
    }

    @GetMapping("/health/subscriptions")
    public ResponseEntity<Map<String, Object>> healthSubscriptions() {
        Future<List<Registry.Status>> answer = READS.submit(registry::statuses);
        List<Registry.Status> statuses = within(answer, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HEALTH_READ_DEADLINE_MS));
        if (statuses == null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "SERVICE_UNAVAILABLE");
            body.put("message", "the read store gave no subscription states within " + HEALTH_READ_DEADLINE_MS + " ms");
            body.put("details", Map.of("errorCode", "STORE_UNAVAILABLE"));
            return ResponseEntity.status(503).body(body);
        }
        return ResponseEntity.ok(Map.of("subscriptions", statuses));
    }

    private static String answers(Future<?> probe, long deadline) {
        Object answer = within(probe, deadline);
        return answer == null || Boolean.FALSE.equals(answer) ? "ERROR" : "OK";
    }

    // The value, or null once the read failed or the deadline passed.
    private static <T> T within(Future<T> read, long deadline) {
        try {
            return read.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException e) {
            read.cancel(true);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            read.cancel(true);
            return null;
        }
    }
}
