package app.todo.support;

import app.todo.config.ReadStoreConfiguration;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * The repair commands, run in the worker image; they talk to the stores only, never to a running process. Each prints
 * one JSON document on stdout: exit 0 ok, 1 halted or refused, 2 unknown id, 3 store error, 64 wrong usage.
 */
public final class Ops {

    /** A worker whose heartbeat is older than this is not running its feeds. */
    public static final long HEARTBEAT_STALE_MS = 30_000;

    private static final Logger log = LoggerFactory.getLogger(Ops.class);

    private static final String USAGE = "usage: ops status [--alive]\n"
            + "       ops retry <subscription>\n"
            + "       ops skip <subscription> <eventId>\n"
            + "       ops retry-instance <pm> <instance>\n"
            + "       ops skip-instance <pm> <instance> <commandId>" + (Store.VERIFIES ? "\n       ops verify" : "");

    private Ops() {}

    /** What a command prints and how the process ends; a null body is wrong usage. */
    public record Answer(int code, Object body) {
        static Answer refused(int code, String error, String message) {
            return new Answer(code, fields("error", error, "message", message));
        }
    }

    private static final Answer WRONG_USAGE = new Answer(Roles.EXIT_USAGE, null);

    public static void main(String[] args) {
        // Everything else written to stdout (driver and repair logs) goes to stderr.
        java.io.PrintStream answers = System.out;
        System.setOut(System.err);
        Answer answer = run(args);
        if (answer.body() == null) {
            System.err.println(USAGE);
        } else {
            answers.println(JsonMapper.shared().writeValueAsString(answer.body()));
            answers.flush();
        }
        System.exit(answer.code());
    }

    static Answer run(String[] args) {
        String command = args.length == 0 ? "" : args[0];
        List<String> rest = args.length == 0 ? List.of() : Arrays.asList(args).subList(1, args.length);
        boolean known = switch (command) {
            case "status" -> rest.isEmpty() || rest.equals(List.of("--alive"));
            case "retry" -> rest.size() == 1;
            case "skip", "retry-instance" -> rest.size() == 2;
            case "skip-instance" -> rest.size() == 3;
            case "verify" -> Store.VERIFIES && rest.isEmpty();
            default -> false;
        };
        if (!known) {
            return WRONG_USAGE;
        }
        if (command.equals("status") && !rest.isEmpty()) {
            return alive();
        }
        return answered(() -> {
            if (command.equals("verify")) {
                return opsVerify();
            }
            try (MongoClient client = MongoClients.create(ReadStoreConfiguration.bounded(MongoClientSettings.builder().applyConnectionString(
                    new ConnectionString(System.getenv().getOrDefault("MONGO_URL", "mongodb://localhost:27017")))).build())) {
                MongoDatabase database = client.getDatabase(System.getenv().getOrDefault("MONGO_DB", "app"));
                Registry registry = new Registry(database, SubscriptionIds.ALL);
                return switch (command) {
                    case "status" -> opsStatus(registry, Heartbeat.silent(database));
                    case "retry" -> opsRetry(registry, rest.get(0));
                    case "skip" -> opsSkip(registry, rest.get(0), rest.get(1));
                    case "retry-instance" -> opsRetryInstance(registry, rest.get(0), rest.get(1));
                    default -> opsSkipInstance(registry, rest.get(0), rest.get(1), rest.get(2));
                };
            }
        });
    }

    static Answer answered(Supplier<Answer> command) {
        try {
            return command.get();
        } catch (Registry.Refused refused) {
            return Answer.refused(refused.code.startsWith("UNKNOWN_") ? 2 : 1, refused.code, refused.getMessage());
        } catch (RuntimeException failure) {
            return Answer.refused(3, Failure.misconfigured(failure) ? "MISCONFIGURED" : "STORE_UNAVAILABLE",
                    (Failure.classify(failure) == Failure.Kind.TRANSIENT ? "" : "the store failed: ") + Failure.describe(failure));
        }
    }

    /** The /health document of every subscription and instance; 0 only when nothing is halted or degraded. */
    public static Answer opsStatus(Registry registry, Registry.Degraded worker) {
        Registry.Report report = registry.report(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", fields("subscriptions", report.feeds(), "processes", report.processes(), "worker", worker == null ? "OK" : "DEGRADED"));
        out.put("subscriptions", report.subscriptions());
        out.put("haltedSubscriptions", report.haltedSubscriptions());
        out.put("haltedProcesses", report.haltedProcesses());
        out.put("degraded", Stream.concat(Stream.ofNullable(worker), report.degraded().stream()).toList());
        return new Answer(worker == null && report.feeds().equals("OK") && report.processes().equals("OK") ? 0 : 1, out);
    }

    public static Answer opsRetry(Registry registry, String subscription) {
        return new Answer(0, fields("retried", subscription, "event", registry.retry(subscription)));
    }

    public static Answer opsSkip(Registry registry, String subscription, String eventId) {
        return new Answer(0, fields("skipped", subscription, "event", registry.skip(subscription, eventId)));
    }

    public static Answer opsRetryInstance(Registry registry, String process, String instance) {
        Registry.Repaired done = registry.retryInstance(process, instance);
        return new Answer(0, fields("retried", process, "instance", instance, "inbox", done.inbox()));
    }

    public static Answer opsSkipInstance(Registry registry, String process, String instance, String id) {
        Registry.Repaired done = registry.skipInstance(process, instance, id);
        return new Answer(0, fields("skipped", process, "instance", instance, "command", done.command(), "event", done.event(),
                "inbox", done.inbox()));
    }

    /** The hash chain of the event store, event by event. */
    public static Answer opsVerify() {
        Map<String, Object> report = Store.verify();
        return new Answer(Boolean.TRUE.equals(report.get("intact")) ? 0 : 1, report);
    }

    private static Answer alive() {
        try {
            Instant beat = Files.getLastModifiedTime(Path.of(Roles.HEARTBEAT)).toInstant();
            boolean alive = beat.isAfter(Instant.now().minusMillis(HEARTBEAT_STALE_MS));
            return new Answer(alive ? 0 : 1, fields("alive", alive, "beat", Times.text(beat)));
        } catch (java.io.IOException missing) {
            log.debug("no heartbeat: {}", missing.toString());
            return new Answer(1, fields("alive", false, "beat", null));
        }
    }

    private static Map<String, Object> fields(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }
}
