package app.todo.support;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.bson.Document;
import org.bson.conversions.Bson;

/**
 * Every subscription's state, kept in the {@code subscriptions} collection beside its cursor, so the api
 * reports what the worker does and a restart keeps both the attempt counts and the halts.
 */
public class Registry {

    public static final String COLLECTION = "subscriptions";

    /** A subscription that has been retrying a transient failure this long shows as degraded. */
    public static final long DEGRADED_AFTER_MS = 300_000;

    /** The event ref of a feed read that failed: the cursor it read after. */
    public static final String READ_AFTER = "read-after";

    /** /health lists at most this many halted instances per process manager; ops status lists all. */
    public static final int HALTED_LIST_CAP = 100;

    /** The event a subscription is stuck on while retrying or halted. */
    public record EventRef(String id, String type) {}

    /** One entry of both health routes, the family shape {@code { id, state, event, error, attempts, since }}. */
    public record Status(String id, String state, EventRef event, String error, int attempts, String since) {}

    /**
     * A halted process manager instance as /health lists it: {@code command} is the outbox entry that failed
     * ({@code {id, type}}), or null when the instance halted on an incoming event, which {@code event} names.
     */
    public record HaltedProcess(String id, String instance, EventRef command,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) EventRef event, String error, int attempts,
            String since) {}

    /** A subscription that has retried a transient failure for longer than {@link #DEGRADED_AFTER_MS}. */
    public record Degraded(String id, String since, String error) {}

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Registry.class);

    /** One event in trouble as this process knows it; {@code still}: no failure, it has no answer yet. */
    private record Trouble(String state, EventRef event, String error, int attempts, String since, boolean still) {

        // Event ids are positions; a failed read is shown under the cursor it reads after.
        long position() {
            try {
                return Long.parseLong(event.id());
            } catch (NumberFormatException start) {
                return -1;
            }
        }

        Document fields() {
            return new Document("state", state).append("event_id", event.id()).append("event_type", event.type())
                    .append("error", error).append("attempts", attempts).append("since", since);
        }
    }

    /**
     * What this process knows of one subscription. The lock is held over the write too, so a later state never
     * lands before an earlier one; nothing that holds a connection ever waits for it.
     */
    private static final class Memory {
        final ReentrantLock lock = new ReentrantLock();
        final Map<String, Integer> failures = new ConcurrentHashMap<>();
        final Map<String, Trouble> troubles = new ConcurrentHashMap<>();
        // The trouble the store shows, as key, state and attempts.
        String shown;
        volatile boolean leftRetrying;
        volatile boolean halted;
        boolean gone;

        Trouble oldest() {
            return troubles.values().stream().min(java.util.Comparator.comparingLong(Trouble::position)).orElse(null);
        }
    }

    private final MongoCollection<Document> subscriptions;
    private final MongoDatabase database;
    private final Map<String, Memory> memories = new ConcurrentHashMap<>();
    // The subscriptions this app declares, sorted; null lists every stored row (a store read without the app's model).
    private final List<String> declared;

    public Registry(MongoDatabase database) {
        this(database, null);
    }

    /** A registry whose listings name only the app's declared subscriptions, never a row of one it dropped. */
    public Registry(MongoDatabase database, java.util.Collection<String> declared) {
        this.database = database;
        this.subscriptions = database.getCollection(COLLECTION);
        this.declared = declared == null ? null : declared.stream().sorted().toList();
    }

    /** True for a subscription this app declares (every one when the registry was made without the list). */
    public boolean declares(String id) {
        return declared == null || declared.contains(id);
    }

    private static Bson byId(String id) {
        return Filters.eq("_id", id);
    }

    private static Bson live(String id) {
        return Filters.and(byId(id), Filters.ne("state", "halted"));
    }

    // A failed read is counted apart from an event of the same number.
    private static String key(EventRef event) {
        return (READ_AFTER.equals(event.type()) ? "read:" : "") + event.id();
    }

    private static String shown(Trouble trouble) {
        return trouble == null ? "" : key(trouble.event()) + "/" + trouble.state() + "/" + trouble.attempts();
    }

    private Memory memory(String id) {
        return memories.computeIfAbsent(id, none -> new Memory());
    }

    /** Writes until the store takes it: a count or a halt that is lost would give an event fresh attempts. */
    private static void durably(Runnable write) {
        for (int attempt = 1; ; attempt++) {
            try {
                write.run();
                return;
            } catch (RuntimeException failure) {
                if (Failure.interrupted(failure)) {
                    throw failure;
                }
                if (Failure.classify(failure) != Failure.Kind.TRANSIENT) {
                    log.error("a failure record was not stored: {}", Failure.describe(failure));
                }
                pause(attempt);
            }
        }
    }

    private static void pause(int attempt) {
        try {
            Failure.pause.sleep(Failure.delay(attempt));
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            throw new Failure.Stopped("stopped while the read store was out of reach");
        }
    }

    /** Loads what the store keeps of a subscription: its halt and the failures counted so far. */
    public void register(String id) {
        older(id);
        Document document = subscriptions.find(byId(id)).first();
        Memory memory = new Memory();
        memory.halted = document != null && "halted".equals(document.getString("state"));
        memory.leftRetrying = document != null && "retrying".equals(document.getString("state"));
        if (document != null && document.get("failures") instanceof Document counts) {
            counts.forEach((key, count) -> memory.failures.put(key, ((Number) count).intValue()));
        }
        memories.put(id, memory);
    }

    // The release before kept the count of a failed read under the bare cursor, and a skip as an order of its own.
    private void older(String id) {
        Document document = subscriptions.find(Filters.and(byId(id), Filters.or(Filters.exists("skip"), Filters.exists("event_pos"),
                Filters.exists("retryingSince")))).first();
        if (document == null) {
            return;
        }
        Document unset = new Document("skip", "").append("event_pos", "").append("retryingSince", "").append("id", "");
        Document update = new Document("$unset", unset);
        String event = document.getString("event_id");
        if (READ_AFTER.equals(document.getString("event_type")) && event != null) {
            String now = event.equals("-1") ? "start" : event;
            update.append("$set", new Document("event_id", now));
            if (document.get("failures") instanceof Document counts && counts.get(event) != null) {
                update.append("$rename", new Document("failures." + event, "failures.read:" + now));
            }
        }
        if (document.getString("skip") != null) {
            update.append("$addToSet", new Document("skipped", document.getString("skip")));
        }
        subscriptions.updateOne(byId(id), update);
    }

    /** Forgets what this process knew of a subscription that was repaired; it starts over from the store. */
    public void forget(String id) {
        memories.remove(id);
    }

    /** The failures counted so far on this event, by this process or one before it. */
    public int failuresOf(String id, EventRef event) {
        return memory(id).failures.getOrDefault(key(event), 0);
    }

    /** True when the event shows a failure or a standstill, which {@link #passed} has to clear. */
    public boolean isTroubled(String id, EventRef event) {
        Memory memory = memory(id);
        return memory.troubles.containsKey(key(event)) || memory.failures.containsKey(key(event));
    }

    private static Trouble remember(Memory memory, EventRef event, String state, String error, int attempts, String since, boolean still) {
        Trouble before = memory.troubles.get(key(event));
        Trouble trouble = new Trouble(state, event, error, attempts,
                before != null && before.state().equals(state) ? before.since() : since, still);
        memory.troubles.put(key(event), trouble);
        return trouble;
    }

    // Best effort, since the store may be the one away: a state that was not written is written with the next one.
    private void show(String id, Memory memory) {
        Trouble trouble = memory.oldest();
        if (memory.halted || shown(trouble).equals(memory.shown)) {
            return;
        }
        try {
            subscriptions.updateOne(live(id), new Document("$set", trouble.fields()));
            memory.shown = shown(trouble);
        } catch (RuntimeException unavailable) {
            memory.shown = null;
            log.debug("the status of {} was not stored: {}", id, Failure.describe(unavailable));
        }
    }

    /** A transient failure is being retried: shown, never counted. */
    public void retrying(String id, EventRef event, String error, int attempts) {
        Memory memory = memory(id);
        memory.lock.lock();
        try {
            Trouble before = memory.troubles.get(key(event));
            if (before != null && before.still()) {
                memory.shown = null;
            }
            remember(memory, event, "retrying", error, attempts, Times.now(), false);
            show(id, memory);
        } finally {
            memory.lock.unlock();
        }
    }

    /** An event without an answer since {@code since}: shown like a retry until it passes or fails, never counted. */
    public void standstill(String id, EventRef event, String error, java.time.Instant since) {
        Memory memory = memory(id);
        if (!memory.lock.tryLock()) {
            return;
        }
        try {
            Trouble before = memory.troubles.get(key(event));
            if (before != null && (!before.still() || memory.shown != null)) {
                return;
            }
            if (before == null) {
                log.error("CRITICAL: subscription {} stands still at event {} ({}): {}", id, event.id(), event.type(), error);
            }
            remember(memory, event, "retrying", error, 0, Times.text(since), true);
            show(id, memory);
        } finally {
            memory.lock.unlock();
        }
    }

    /** A counted failure: its count is stored before the next attempt, so a restart does not give fresh attempts. */
    public void failed(String id, EventRef event, String error, int attempts) {
        Memory memory = memory(id);
        memory.lock.lock();
        try {
            remember(memory, event, "retrying", error, attempts, Times.now(), false);
            memory.failures.put(key(event), attempts);
            if (memory.halted) {
                return;
            }
            Trouble shown = memory.oldest();
            memory.shown = shown(shown);
            durably(() -> subscriptions.updateOne(live(id),
                    new Document("$set", shown.fields().append("failures." + key(event), attempts))));
        } finally {
            memory.lock.unlock();
        }
    }

    /** The event passed after a failure: the subscription shows the next trouble it still has, or running. */
    public void passed(String id, EventRef event) {
        Memory memory = memory(id);
        memory.lock.lock();
        try {
            boolean counted = memory.failures.remove(key(event)) != null;
            memory.troubles.remove(key(event));
            if (memory.halted) {
                return;
            }
            Trouble next = memory.oldest();
            memory.shown = shown(next);
            Document update = new Document("$set", next == null ? Cursor.running() : next.fields());
            if (counted) {
                update.append("$unset", new Document("failures." + key(event), ""));
            }
            // A lost write would show "retrying" until the next failure.
            durably(() -> subscriptions.updateOne(live(id), update));
        } finally {
            memory.lock.unlock();
        }
    }

    /** The feed is open: a "retrying" that a stopped worker left behind ends without a new event. */
    public void connected(String id) {
        Memory memory = memory(id);
        memory.lock.lock();
        try {
            if (memory.leftRetrying && memory.troubles.isEmpty()) {
                durably(() -> subscriptions.updateOne(Filters.and(byId(id), Filters.eq("state", "retrying")),
                        new Document("$set", Cursor.running())));
            }
            memory.leftRetrying = false;
        } finally {
            memory.lock.unlock();
        }
    }

    /** The document of a subscription is gone, so nothing keeps its halt: the worker ends, and its next start makes it again. */
    public static final class Gone extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        Gone(String id) {
            super("the record of subscription " + id + " is gone from the read store");
        }
    }

    /**
     * A halt stays until a repair (ops retry or ops skip), a restart included, and the first one of a feed stays.
     * False when another worker has passed the event: nothing is halted, and the event is done.
     */
    public boolean halt(String id, EventRef event, String error, int attempts) {
        Memory memory = memory(id);
        memory.lock.lock();
        try {
            Trouble trouble = remember(memory, event, "halted", error, attempts, Times.now(), false);
            memory.failures.put(key(event), attempts);
            if (memory.halted) {
                return true;
            }
            // A failed read names the cursor it read after, which no other worker can pass over for this one.
            Bson open = READ_AFTER.equals(event.type()) ? live(id) : Filters.and(live(id), Filters.ne("skipped", event.id()),
                    Filters.or(Filters.lt("position", trouble.position()), Filters.eq("position", null)));
            boolean[] halted = {false};
            durably(() -> {
                halted[0] = subscriptions.updateOne(open, new Document("$set", trouble.fields().append("failures." + key(event), attempts)))
                        .getMatchedCount() > 0;
                if (!halted[0]) {
                    Document stored = subscriptions.find(byId(id)).first();
                    halted[0] = stored == null || "halted".equals(stored.getString("state"));
                    memory.gone = stored == null;
                }
            });
            if (memory.gone) {
                throw new Gone(id);
            }
            if (!halted[0]) {
                log.warn("subscription {} does not halt at event {} ({}), which another worker has passed: {}", id, event.id(), event.type(), error);
                return false;
            }
            memory.halted = true;
            memory.shown = shown(trouble);
            return true;
        } finally {
            memory.lock.unlock();
        }
    }

    /** True while this process reads and handles the subscription without a failure. */
    public boolean running(String id) {
        Memory memory = memories.get(id);
        return memory != null && !memory.halted && !memory.leftRetrying && memory.troubles.isEmpty();
    }

    public boolean isHalted(String id) {
        Document document = subscriptions.find(byId(id)).first();
        return document != null && "halted".equals(document.getString("state"));
    }

    /**
     * The halt of a stored instance as a full record, or null when it is not halted. An older document says
     * only {@code true} or the error text: it halted on its outbox head after the count ran out.
     */
    public static Document haltOf(Document instance) {
        Object halted = instance.get("halted");
        if (halted instanceof Document record) {
            return record;
        }
        if (halted == null || Boolean.FALSE.equals(halted)) {
            return null;
        }
        EventRef command = null;
        if (instance.get("outbox") instanceof List<?> outbox && !outbox.isEmpty() && outbox.get(0) instanceof Map<?, ?> head) {
            command = new EventRef(String.valueOf(head.get("id")), String.valueOf(head.get("command")));
        }
        String error = halted instanceof String text && !text.isBlank() ? text : "unknown";
        return haltRecord(command, null, error, Failure.DETERMINISTIC_ATTEMPTS);
    }

    private static Document document(EventRef ref) {
        return ref == null ? null : new Document("id", ref.id()).append("type", ref.type());
    }

    private static EventRef ref(Object stored) {
        return stored instanceof Document held ? new EventRef(held.getString("id"), held.getString("type"))
                : stored instanceof String id ? new EventRef(id, null) : null;
    }

    /** The stored halt of an instance, in the shape /health reads back. */
    private static Document haltRecord(EventRef command, EventRef event, String error, int attempts) {
        return new Document("command", document(command)).append("event", document(event))
                .append("error", error).append("attempts", attempts).append("since", Times.now());
    }

    /** Halts one live instance of a process manager. */
    public static void haltProcess(MongoCollection<Document> instances, Bson live, Document insert, EventRef command, EventRef event,
            String error, int attempts) {
        try {
            instances.updateOne(live, new Document("$set", new Document("halted", haltRecord(command, event, error, attempts)))
                    .append("$setOnInsert", insert), new UpdateOptions().upsert(true));
        } catch (MongoWriteException failure) {
            // The instance is halted already: the first halt stays.
            if (failure.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                throw failure;
            }
        }
    }

    /** A repair that does not fit what is stored; nothing was changed. */
    public static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public final String code;

        Refused(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private Status haltedStatus(String id) {
        if (declared != null && !declared.contains(id)) {
            throw new Refused("UNKNOWN_SUBSCRIPTION", "no subscription " + id + "; ops status lists them");
        }
        Status status = status(id, subscriptions.find(byId(id)).first());
        if (!status.state().equals("halted")) {
            throw notHalted(id);
        }
        return status;
    }

    private static Refused notHalted(String id) {
        return new Refused("NOT_HALTED", id + " is not halted");
    }

    /** ops retry: the halted event is tried again with fresh attempts; the worker resumes without a restart. */
    public EventRef retry(String id) {
        EventRef event = haltedStatus(id).event();
        if (subscriptions.updateOne(Filters.and(byId(id), Filters.eq("state", "halted")),
                new Document("$set", Cursor.running()).append("$unset", new Document("failures", ""))).getMatchedCount() != 1) {
            throw notHalted(id);
        }
        return event;
    }

    /** ops skip: the worker passes over this one event, and the cursor stays; a failed read has no event to pass over. */
    public EventRef skip(String id, String eventId) {
        EventRef event = haltedStatus(id).event();
        if (!eventId.equals(event.id()) || READ_AFTER.equals(event.type()) || !eventId.matches("\\d+")) {
            throw new Refused("WRONG_EVENT", READ_AFTER.equals(event.type())
                    ? id + " is halted on a read, which has no event to pass over; ops retry reads again"
                    : id + " is halted on " + event.id() + ", not on " + eventId);
        }
        if (subscriptions.updateOne(Filters.and(byId(id), Filters.eq("state", "halted"), Filters.eq("event_id", eventId)),
                new Document("$set", Cursor.running()).append("$addToSet", new Document("skipped", eventId))
                        .append("$unset", new Document("failures", ""))).getMatchedCount() != 1) {
            throw notHalted(id);
        }
        log.error("CRITICAL: subscription {} skips event {} by ops skip", id, eventId);
        return event;
    }

    private static Status status(String id, Document document) {
        String since = document == null || document.getString("since") == null ? Times.now() : document.getString("since");
        if (document == null || !List.of("retrying", "halted").contains(String.valueOf(document.getString("state")))) {
            return new Status(id, "running", null, null, 0, since);
        }
        return new Status(id, document.getString("state"),
                new EventRef(document.getString("event_id"), document.getString("event_type")), document.getString("error"),
                document.get("attempts") instanceof Number attempts ? attempts.intValue() : 0, since);
    }

    /** Every subscription of the app as the store holds it, sorted by id. */
    public List<Status> statuses() {
        Map<String, Document> stored = new java.util.TreeMap<>();
        for (Document document : declared == null ? subscriptions.find() : subscriptions.find(Filters.in("_id", declared))) {
            stored.put(document.getString("_id"), document);
        }
        return (declared == null ? stored.keySet() : declared).stream().map(id -> status(id, stored.get(id))).toList();
    }

    public static List<Status> halted(List<Status> all) {
        return all.stream().filter(status -> status.state().equals("halted")).toList();
    }

    /** The subscriptions that have been retrying, or stood still, for longer than {@link #DEGRADED_AFTER_MS}. */
    public static List<Degraded> degraded(List<Status> all) {
        Instant limit = Times.clock.instant().minusMillis(DEGRADED_AFTER_MS);
        return all.stream().filter(status -> status.state().equals("retrying") && Instant.parse(status.since()).isBefore(limit))
                .map(status -> new Degraded(status.id(), status.since(), status.error())).toList();
    }

    /** What /health and ops status say about the subscriptions and the process manager instances. */
    public record Report(List<Status> subscriptions, List<Status> haltedSubscriptions, List<Degraded> degraded,
            List<HaltedProcess> haltedProcesses) {

        public String feeds() {
            return !haltedSubscriptions.isEmpty() ? "HALTED" : !degraded.isEmpty() ? "DEGRADED" : "OK";
        }

        public String processes() {
            return haltedProcesses.isEmpty() ? "OK" : "HALTED";
        }
    }

    /** {@code cap}: at most this many halted instances per process manager, 0 for all. */
    public Report report(int cap) {
        List<Status> all = statuses();
        return new Report(all, halted(all), degraded(all), haltedProcesses(cap));
    }

    private static final Bson HALTED_INSTANCE = Filters.nin("halted", null, false);

    /** The halted instances of every process manager by instance id, at most {@code cap} of each (0: all). */
    public List<HaltedProcess> haltedProcesses(int cap) {
        List<HaltedProcess> all = new ArrayList<>();
        SubscriptionIds.PROCESSES.forEach(process -> all.addAll(haltedInstances(process, cap)));
        return all;
    }

    private List<HaltedProcess> haltedInstances(String process, int cap) {
        List<HaltedProcess> all = new ArrayList<>();
        for (Document instance : database.getCollection(instances(process)).find(HALTED_INSTANCE)
                .projection(new Document("halted", 1).append("outbox", new Document("$slice", 1)))
                .sort(new Document("_id", 1)).limit(cap)) {
            Document record = haltOf(instance);
            EventRef command = ref(record.get("command"));
            all.add(new HaltedProcess(process, instance.getString("_id"), command, command == null ? ref(record.get("event")) : null,
                    record.getString("error"), record.get("attempts") instanceof Number attempts ? attempts.intValue() : 0,
                    record.getString("since")));
        }
        return all;
    }

    private static String instances(String process) {
        return process.substring(0, process.length() - "_1".length());
    }

    /** What a repaired instance was halted on, and the events that wait in its inbox. */
    public record Repaired(EventRef command, EventRef event, long inbox) {}

    private Document haltedInstance(String process, String instance) {
        if (!SubscriptionIds.PROCESSES.contains(process)) {
            throw new Refused("UNKNOWN_PROCESS", "no process manager " + process);
        }
        Document stored = database.getCollection(instances(process)).find(byId(instance)).first();
        if (stored == null) {
            throw new Refused("UNKNOWN_INSTANCE", process + " has no instance " + instance);
        }
        if (haltOf(stored) == null) {
            throw notHalted("instance " + instance + " of " + process);
        }
        return stored;
    }

    private void lift(String process, String instance, Document set, Document unset, Document pull) {
        Document update = new Document("$set", set.append("halted", null))
                .append("$unset", unset.append("failures", "").append("stepFailures", "").append("failingStep", ""));
        if (pull != null) {
            update.append("$pull", pull);
        }
        if (database.getCollection(instances(process)).updateOne(Filters.and(byId(instance), HALTED_INSTANCE), update).getMatchedCount() != 1) {
            throw notHalted("instance " + instance + " of " + process);
        }
    }

    private Repaired repaired(String process, String instance, Document halt) {
        return new Repaired(ref(halt.get("command")), ref(halt.get("event")),
                database.getCollection(instances(process) + "_inbox").countDocuments(Filters.eq("instance", instance)));
    }

    /** ops retry-instance: the head outbox entry or the halted event is tried again, then the inbox drains. */
    public Repaired retryInstance(String process, String instance) {
        Document halt = haltOf(haltedInstance(process, instance));
        lift(process, instance, new Document(), new Document(), null);
        return repaired(process, instance, halt);
    }

    /** ops skip-instance: drops the halted outbox entry, or passes over the halted event or firing; then the inbox drains. */
    public Repaired skipInstance(String process, String instance, String id) {
        Document stored = haltedInstance(process, instance);
        Document halt = haltOf(stored);
        EventRef command = ref(halt.get("command"));
        EventRef event = ref(halt.get("event"));
        if (command != null && command.id().equals(id)) {
            lift(process, instance, new Document(), new Document(), new Document("outbox", new Document("id", id)));
        } else if (event != null && event.id().equals(id)) {
            database.getCollection(instances(process) + "_inbox").deleteOne(byId(instance + ":" + id));
            Document set = new Document();
            Document unset = new Document();
            // A halted firing is passed over by dropping that arming; left armed it would fire and halt again.
            String timer = String.valueOf(event.type()).startsWith("timer:") ? event.type().substring("timer:".length()) : null;
            if (timer != null && stored.get("timers") instanceof Document timers && timers.get(timer) instanceof Document armed
                    && id.equals(armed.get("armingId"))) {
                timers.remove(timer);
                set.append("nextDue", timers.values().stream().map(left -> ((Document) left).getString("due")).sorted().findFirst().orElse(null));
                unset.append("timers." + timer, "");
            }
            lift(process, instance, set, unset, null);
        } else {
            throw new Refused("WRONG_EVENT", "instance " + instance + " of " + process + " is halted on "
                    + (command != null ? command.id() : event == null ? "nothing it names" : event.id()) + ", not on " + id);
        }
        log.error("CRITICAL: instance {} of {} skips {} by ops skip-instance", instance, process, id);
        return repaired(process, instance, halt);
    }
}
