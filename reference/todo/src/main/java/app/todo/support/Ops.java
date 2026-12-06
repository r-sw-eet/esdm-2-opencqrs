package app.todo.support;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import tools.jackson.databind.json.JsonMapper;

/**
 * The repair commands, run in the worker image: {@code ops status [--alive]}, {@code ops retry <subscription>},
 * {@code ops skip <subscription> <eventId>}, {@code ops retry-instance <pm> <instance>} and
 * {@code ops skip-instance <pm> <instance> <commandId>}. Each prints one JSON document; exit codes as 1001 M16 lists them.
 */
public final class Ops {

    /** A worker whose heartbeat is older than this is not running its feeds. */
    public static final long HEARTBEAT_STALE_MS = 30_000;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private Ops() {}

    /** A refusal with its exit code: 1 not halted or another event, 2 unknown, 3 store, 64 usage. */
    static final class Refusal extends RuntimeException {
        private static final long serialVersionUID = 1L;

        final int code;
        final String error;

        Refusal(int code, String error, String message) {
            super(message);
            this.code = code;
            this.error = error;
        }
    }

    private static final String USAGE = "usage: ops status [--alive] | retry <subscription> | skip <subscription> <eventId>"
            + " | retry-instance <pm> <instance> | skip-instance <pm> <instance> <commandId>";

    // The JSON answer's stream; everything else written to stdout (driver and repair logs) goes to stderr.
    private static java.io.PrintStream answers;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Ops.class);

    public static void main(String[] args) {
        answers = System.out;
        System.setOut(System.err);
        System.exit(run(args));
    }

    static int run(String[] args) {
        if (args.length >= 1 && args[0].equals("status") && List.of(args).contains("--alive")) {
            return alive();
        }
        String url = System.getenv().getOrDefault("MONGO_URL", "mongodb://localhost:27017");
        String name = System.getenv().getOrDefault("MONGO_DB", "app");
        try (MongoClient client = MongoClients.create(url)) {
            return run(client.getDatabase(name), args);
        }
    }

    static int run(MongoDatabase database, String[] args) {
        try {
            return dispatch(database, args);
        } catch (Refusal refusal) {
            if (refusal.code == 64) {
                System.err.println(USAGE);
            }
            print(error(refusal.error, refusal.getMessage()));
            return refusal.code;
        } catch (com.mongodb.MongoSecurityException e) {
            print(error("MISCONFIGURED", Failure.describe(e)));
            return 3;
        } catch (com.mongodb.MongoException e) {
            print(error(Failure.readStoreRefused(e) ? "MISCONFIGURED" : "STORE_UNAVAILABLE", Failure.describe(e)));
            return 3;
        }
    }

    private static int dispatch(MongoDatabase database, String[] args) {
        String command = args.length == 0 ? "" : args[0];
        int wanted = switch (command) {
            case "status" -> 1;
            case "retry" -> 2;
            case "skip", "retry-instance" -> 3;
            case "skip-instance" -> 4;
            default -> -1;
        };
        if (wanted < 0 || args.length != wanted) {
            throw new Refusal(64, "USAGE", USAGE);
        }
        Registry registry = new Registry(database, SubscriptionIds.ALL);
        processes(database).forEach((id, collection) -> {
            if (registry.declares(id)) {
                registry.registerProcess(id, collection);
            }
        });
        return switch (command) {
            case "status" -> opsStatus(registry);
            case "retry" -> opsRetry(registry, args[1]);
            case "skip" -> opsSkip(registry, args[1], args[2]);
            case "retry-instance" -> opsRetryInstance(database, args[1], args[2]);
            default -> opsSkipInstance(database, args[1], args[2], args[3]);
        };
    }

    /** ops status on one registry: prints the /health document, exits 0 only when nothing is halted or degraded. */
    public static int opsStatus(Registry registry) {
        Map<String, Object> out = status(registry);
        print(out);
        Map<?, ?> status = (Map<?, ?>) out.get("status");
        return "OK".equals(status.get("subscriptions")) && "OK".equals(status.get("processes")) ? 0 : 1;
    }

    /** ops retry-instance: prints the answer, returns the exit code. */
    public static int opsRetryInstance(MongoDatabase database, String process, String instance) {
        return answer(() -> retryInstance(database, process, instance));
    }

    /** ops skip-instance: prints the answer, returns the exit code. */
    public static int opsSkipInstance(MongoDatabase database, String process, String instance, String commandId) {
        return answer(() -> skipInstance(database, process, instance, commandId));
    }

    /** ops retry on one registry: prints the answer, returns the exit code. */
    public static int opsRetry(Registry registry, String subscription) {
        return answer(() -> retry(registry, subscription));
    }

    /** ops skip on one registry: prints the answer, returns the exit code. */
    public static int opsSkip(Registry registry, String subscription, String eventId) {
        return answer(() -> skip(registry, subscription, eventId));
    }

    private static int answer(java.util.function.Supplier<Map<String, Object>> repair) {
        try {
            print(repair.get());
            return 0;
        } catch (Refusal refusal) {
            print(error(refusal.error, refusal.getMessage()));
            return refusal.code;
        }
    }

    /** The same document as the api's /health lists, read from the store. */
    static Map<String, Object> status(Registry registry) {
        List<Registry.Status> all = registry.statuses();
        List<Registry.Status> halted = all.stream().filter(status -> status.state().equals("halted")).toList();
        List<Registry.Degraded> degraded = registry.degraded();
        List<Registry.HaltedProcess> processes = registry.allHaltedProcesses();
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("subscriptions", !halted.isEmpty() ? "HALTED" : !degraded.isEmpty() ? "DEGRADED" : "OK");
        status.put("processes", processes.isEmpty() ? "OK" : "HALTED");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", status);
        out.put("subscriptions", all);
        out.put("haltedSubscriptions", halted);
        out.put("haltedProcesses", processes);
        out.put("degraded", degraded);
        return out;
    }

    private static Registry.Status halted(Registry registry, String subscription) {
        Registry.Status status = registry.statuses().stream().filter(s -> s.id().equals(subscription)).findFirst()
                .orElseThrow(() -> new Refusal(2, "UNKNOWN_SUBSCRIPTION", "no subscription " + subscription));
        if (!status.state().equals("halted")) {
            throw new Refusal(1, "NOT_HALTED", "subscription " + subscription + " is " + status.state());
        }
        return status;
    }

    static Map<String, Object> retry(Registry registry, String subscription) {
        Registry.Status status = halted(registry, subscription);
        if (!registry.retry(subscription)) {
            throw new Refusal(1, "NOT_HALTED", "subscription " + subscription + " is not halted");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("retried", subscription);
        out.put("event", status.event());
        return out;
    }

    static Map<String, Object> skip(Registry registry, String subscription, String eventId) {
        Registry.Status status = halted(registry, subscription);
        if (status.event() == null || !eventId.equals(status.event().id()) || Registry.READ_AFTER.equals(status.event().type())
                || !registry.skip(subscription, eventId)) {
            throw new Refusal(1, "WRONG_EVENT", "subscription " + subscription + " is not halted on event " + eventId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("skipped", subscription);
        out.put("event", status.event());
        return out;
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", code);
        out.put("message", message);
        return out;
    }

    private static int alive() {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Instant beat = Files.getLastModifiedTime(Path.of(Roles.HEARTBEAT)).toInstant();
            boolean alive = beat.isAfter(Instant.now().minusMillis(HEARTBEAT_STALE_MS));
            out.put("alive", alive);
            out.put("beat", beat.toString());
            print(out);
            return alive ? 0 : 1;
        } catch (java.io.IOException e) {
            out.put("alive", false);
            out.put("beat", null);
            print(out);
            return 1;
        }
    }

    /** Process manager subscription id to its instance collection, found by the family names. */
    static Map<String, String> processes(MongoDatabase database) {
        Map<String, String> found = new LinkedHashMap<>();
        for (String collection : database.listCollectionNames()) {
            if (collection.startsWith("pm_") && !collection.endsWith("_inbox")) {
                found.put(collection + "_1", collection);
            }
        }
        return found;
    }

    private static String instances(String process) {
        return process.endsWith("_1") ? process.substring(0, process.length() - 2) : process;
    }

    private static MongoCollection<Document> known(MongoDatabase database, String process) {
        if (!processes(database).containsKey(process)) {
            throw new Refusal(2, "UNKNOWN_PROCESS", "no process manager " + process);
        }
        return database.getCollection(instances(process));
    }

    private static Document haltedRecord(MongoCollection<Document> instances, String process, String instance) {
        Document record = instances.find(Filters.eq("_id", instance)).first();
        if (record == null) {
            throw new Refusal(2, "UNKNOWN_INSTANCE", "no instance " + instance + " of " + process);
        }
        if (Registry.haltOf(record) == null) {
            throw new Refusal(1, "NOT_HALTED", "instance " + instance + " of " + process + " is not halted");
        }
        return record;
    }

    private static long inbox(MongoDatabase database, String process, String instance) {
        return database.getCollection(instances(process) + "_inbox").countDocuments(Filters.eq("instance", instance));
    }

    /** The instance applies again: first what waits in its inbox, in order, then what its outbox owes. */
    static Map<String, Object> retryInstance(MongoDatabase database, String process, String instance) {
        haltedRecord(known(database, process), process, instance);
        if (!clearInstance(database, process, instance)) {
            throw new Refusal(1, "NOT_HALTED", "instance " + instance + " of " + process + " is not halted");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("retried", process);
        out.put("instance", instance);
        out.put("inbox", inbox(database, process, instance));
        return out;
    }

    private static boolean clearInstance(MongoDatabase database, String process, String instance) {
        // The worker's poll takes the instance up again: its outbox first, then its parked inbox.
        return database.getCollection(instances(process)).updateOne(
                Filters.and(Filters.eq("_id", instance), Filters.nin("halted", null, false)),
                Updates.combine(Updates.set("halted", null), Updates.unset("failures"), Updates.unset("stepFailures"),
                        Updates.unset("failingStep"), Updates.unset("reactionFailures"))).getModifiedCount() == 1;
    }

    /** Passes over what the instance halted on: its failed outbox command, or the event or timer /health names. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> skipInstance(MongoDatabase database, String process, String instance, String commandId) {
        MongoCollection<Document> instances = known(database, process);
        Document record = haltedRecord(instances, process, instance);
        Document halted = Registry.haltOf(record);
        String asked = commandId.startsWith("event:") ? commandId.substring("event:".length()) : commandId;
        Object command = halted.get("command");
        Map<String, Object> commandRef = command instanceof Document stored
                ? ref(String.valueOf(stored.get("id")), stored.get("type") != null ? stored.get("type") : stored.get("name"))
                : command instanceof String legacy ? ref(legacy, null) : null;
        Document event = halted.get("event") instanceof Document stored ? stored : null;
        String eventHalted = event == null ? null : event.getString("id");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("skipped", process);
        out.put("instance", instance);
        if (commandRef != null && commandRef.get("id").equals(commandId)) {
            List<Object> outbox = new ArrayList<>((List<Object>) record.getOrDefault("outbox", List.of()));
            outbox.removeIf(entry -> entry instanceof Map<?, ?> owed && commandId.equals(String.valueOf(owed.get("id"))));
            instances.updateOne(Filters.eq("_id", instance), Updates.set("outbox", outbox));
            out.put("command", commandRef);
            out.put("event", null);
        } else if (asked.equals(eventHalted)) {
            String eventType = event.get("type") == null ? "" : String.valueOf(event.get("type"));
            if (eventType.startsWith("timer:")) {
                // the halted firing names its timer in the type and its arming id as the event id
                instances.updateOne(Filters.and(Filters.eq("_id", instance), Filters.eq("timers." + eventType.substring("timer:".length())
                        + ".armingId", asked)), Updates.unset("timers." + eventType.substring("timer:".length())));
                nextDue(instances, instance);
            } else if (asked.startsWith("timer:")) {
                instances.updateOne(Filters.eq("_id", instance), Updates.unset("timers." + asked.substring("timer:".length())));
                nextDue(instances, instance);
            } else {
                long position = Long.parseLong(asked);
                database.getCollection(instances(process) + "_inbox").deleteOne(
                        Filters.and(Filters.eq("instance", instance), Filters.eq("position", position)));
                instances.updateOne(Filters.eq("_id", instance), Updates.max("position", position));
            }
            out.put("command", null);
            out.put("event", ref(eventHalted, event.get("type")));
        } else {
            throw new Refusal(1, commandRef != null ? "WRONG_COMMAND" : "WRONG_EVENT",
                    "instance " + instance + " of " + process + " is not halted on " + commandId);
        }
        clearInstance(database, process, instance);
        log.error("CRITICAL: instance {} of {} skips {} by ops skip-instance", instance, process, commandId);
        out.put("inbox", inbox(database, process, instance));
        return out;
    }

    // Fixed millisecond digits, as the engine writes due times, so they compare as text in the store's order.
    private static final java.time.format.DateTimeFormatter ISO =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC);

    /** After a timer is dropped: nextDue is the earliest due time left, or null. */
    private static void nextDue(MongoCollection<Document> instances, String instance) {
        Document record = instances.find(Filters.eq("_id", instance)).first();
        java.time.Instant next = null;
        if (record != null && record.get("timers") instanceof Document timers) {
            for (Object timer : timers.values()) {
                if (timer instanceof Document armed && armed.get("due") != null) {
                    Object due = armed.get("due");
                    java.time.Instant at = due instanceof Number millis ? java.time.Instant.ofEpochMilli(millis.longValue())
                            : due instanceof java.util.Date date ? date.toInstant() : java.time.Instant.parse(String.valueOf(due));
                    next = next == null || at.isBefore(next) ? at : next;
                }
            }
        }
        instances.updateOne(Filters.eq("_id", instance), Updates.set("nextDue", next == null ? null : ISO.format(next)));
    }

    private static Map<String, Object> ref(String id, Object type) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("type", type == null ? null : String.valueOf(type));
        return out;
    }

    private static void print(Object value) {
        (answers != null ? answers : System.out).println(JSON.writeValueAsString(value));
    }
}
