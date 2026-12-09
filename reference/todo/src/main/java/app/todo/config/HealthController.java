package app.todo.config;

import app.todo.support.ApiError;
import app.todo.support.Failure;
import app.todo.support.Heartbeat;
import app.todo.support.Registry;
import app.todo.support.Store;
import app.todo.support.Telemetry;
import app.todo.support.Times;
import app.todo.support.Worker;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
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
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(HealthController.class);

    private final MongoTemplate mongo;
    private final Store store;
    private final Registry registry;

    public HealthController(MongoTemplate mongo, Store store, Registry registry) {
        this.mongo = mongo;
        this.store = store;
        this.registry = registry;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Future<?> readStoreAnswer = READS.submit(() -> {
            Worker.probeReadStore(mongo);
            return true;
        });
        Future<?> eventStoreAnswer = READS.submit(store::probe);
        Future<Registry.Report> states = READS.submit(() -> registry.report(Registry.HALTED_LIST_CAP));
        Future<List<Registry.Degraded>> beats = READS.submit(() -> Stream.ofNullable(Heartbeat.silent(mongo.getDb())).toList());
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HEALTH_READ_DEADLINE_MS);
        String readStore = answers(readStoreAnswer, deadline);
        String eventStore = answers(eventStoreAnswer, deadline);
        Registry.Report report = within(states, deadline);
        List<Registry.Degraded> worker = within(beats, deadline);
        List<Registry.Degraded> degraded = new ArrayList<>(worker == null ? List.of() : worker);
        degraded.addAll(report == null ? List.of() : report.degraded());

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("httpApi", "OK");
        status.put("eventStore", eventStore);
        status.put("readStore", readStore);
        status.put("subscriptions", report == null ? "ERROR" : report.feeds());
        status.put("processes", report == null ? "ERROR" : report.processes());
        status.put("worker", worker == null ? "ERROR" : worker.isEmpty() ? "OK" : "DEGRADED");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Times.now());
        body.put("correlationId", Telemetry.correlationId());
        body.put("status", status);
        body.put("haltedSubscriptions", report == null ? List.of() : report.haltedSubscriptions());
        body.put("haltedProcesses", report == null ? List.of() : report.haltedProcesses());
        body.put("degraded", degraded);
        return body;
    }

    @GetMapping("/health/subscriptions")
    public ResponseEntity<Object> healthSubscriptions() {
        Future<List<Registry.Status>> answer = READS.submit(registry::statuses);
        List<Registry.Status> statuses = within(answer, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HEALTH_READ_DEADLINE_MS));
        if (statuses == null) {
            return ResponseEntity.status(503).body(ApiError.UNAVAILABLE);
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
            log.warn("a store gave no answer to a health route: {}", e instanceof TimeoutException ? "none within "
                    + HEALTH_READ_DEADLINE_MS + " ms" : Failure.describe(e.getCause()));
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            read.cancel(true);
            return null;
        }
    }
}
