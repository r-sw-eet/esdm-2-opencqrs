package app.todo.support;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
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
    public record HaltedProcess(String id, String instance, Map<String, Object> command, EventRef event, String error, int attempts,
            String since) {}

    /** A subscription that has retried a transient failure for longer than {@link #DEGRADED_AFTER_MS}. */
    public record Degraded(String id, String since, String error) {}

    private final MongoCollection<Document> subscriptions;
    private final MongoDatabase database;
    // Process manager subscription id -> the collection holding its instances.
    private final Map<String, String> processes = new ConcurrentSkipListMap<>();
    // Events of this process whose failures are on record, so a pass clears them; every other pass writes nothing.
    private final Set<String> marked = ConcurrentHashMap.newKeySet();
    // The events shown as retrying in the current outage of a subscription: each is written once, not per retry.
    private final Map<String, Set<String>> outage = new ConcurrentHashMap<>();
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Registry.class);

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

    private static String now() {
        return Instant.now().toString();
    }

    private static Bson byId(String id) {
        return Filters.eq("_id", id);
    }

    private static String mark(String id, String eventId) {
        return id + "\u0000" + eventId;
    }

    // An event id as a field name: Mongo keys may not hold a dot or start with a dollar sign.
    static String field(String eventId) {
        return "failures." + eventId.replace("%", "%25").replace(".", "%2E").replace("$", "%24");
    }

    /** Called by every subscribing component at startup, so the listing shows it before its first event. */
    public void register(String id) {
        subscriptions.updateOne(byId(id),
                Updates.combine(Updates.setOnInsert("id", id), Updates.setOnInsert("state", "running"),
                        Updates.setOnInsert("since", now()), Updates.setOnInsert("attempts", 0)),
                new UpdateOptions().upsert(true));
        Document document = subscriptions.find(byId(id)).first();
        if (document != null && document.get("failures") instanceof Document failures) {
            failures.keySet().forEach(eventId -> marked.add(mark(id, eventId.replace("%2E", ".").replace("%24", "$").replace("%25", "%"))));
        }
        // A retry that was going on when the process ended is not going on now; a halt stays.
        subscriptions.updateOne(Filters.and(byId(id), Filters.eq("state", "retrying")),
                Updates.combine(Updates.set("state", "running"), Updates.set("since", now()), Updates.unset("retryingSince")));
    }

    /** Called by a process manager at startup with the collection of its instances. */
    public void registerProcess(String id, String collection) {
        processes.put(id, collection);
    }

    /** A transient failure is being retried: shown, never counted. Best effort, since the store may be what is gone. */
    public void retrying(String id, EventRef event, String error) {
        if (outage.getOrDefault(id, Set.of()).contains(event.id())) {
            return;
        }
        try {
            subscriptions.updateOne(shown(id, event), Updates.combine(
                    Updates.set("state", "retrying"),
                    pos(event),
                    Updates.set("event_id", event.id()),
                    Updates.set("event_type", event.type()),
                    Updates.set("error", error)));
            subscriptions.updateOne(Filters.and(byId(id), Filters.exists("retryingSince", false)),
                    Updates.combine(Updates.set("retryingSince", now()), Updates.set("since", now())));
            marked.add(mark(id, event.id()));
            outage.computeIfAbsent(id, shown -> ConcurrentHashMap.newKeySet()).add(event.id());
        } catch (RuntimeException unavailable) {
            // the status store is out of reach too; the retry goes on and is shown once it is back
        }
    }

    /** One more failure that is not transient, stored before the pause; returns the attempts on this event. */
    public synchronized int failed(String id, EventRef event, String error) {
        outage.remove(id);
        Document after = subscriptions.findOneAndUpdate(byId(id),
                Updates.inc(field(event.id()), 1),
                new com.mongodb.client.model.FindOneAndUpdateOptions().upsert(true)
                        .returnDocument(com.mongodb.client.model.ReturnDocument.AFTER));
        marked.add(mark(id, event.id()));
        int attempts = ((Number) ((Document) after.get("failures")).get(field(event.id()).substring("failures.".length())))
                .intValue();
        subscriptions.updateOne(shown(id, event), Updates.combine(
                Updates.set("state", "retrying"),
                pos(event),
                Updates.set("event_id", event.id()),
                Updates.set("event_type", event.type()),
                Updates.set("error", error),
                Updates.set("attempts", attempts),
                Updates.unset("retryingSince")));
        if (attempts == 1) {
            subscriptions.updateOne(Filters.and(byId(id), Filters.ne("state", "halted"), Filters.eq("event_id", event.id())),
                    Updates.set("since", now()));
        }
        return attempts;
    }

    // Lanes retry side by side: the status names the oldest event in trouble, where the cursor waits.
    private org.bson.conversions.Bson shown(String id, EventRef event) {
        Long position = position(event.id());
        return Filters.and(byId(id), Filters.ne("state", "halted"), Filters.or(Filters.ne("state", "retrying"),
                Filters.exists("event_pos", false),
                position == null ? Filters.exists("_id") : Filters.gte("event_pos", position)));
    }

    private static org.bson.conversions.Bson pos(EventRef event) {
        Long position = position(event.id());
        return position == null ? Updates.unset("event_pos") : Updates.set("event_pos", position);
    }

    // Both stores number their events; any other id is still counted, only not ordered.
    static Long position(String id) {
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    /** The event passed: its count is dropped, and the status it names is cleared. */
    public void passed(String id, EventRef event) {
        outage.remove(id);
        if (!marked.remove(mark(id, event.id()))) {
            return;
        }
        subscriptions.updateOne(byId(id), Updates.unset(field(event.id())));
        subscriptions.updateOne(
                Filters.and(byId(id), Filters.eq("state", "retrying"), Filters.eq("event_id", event.id())),
                Updates.combine(Updates.set("state", "running"), Updates.set("since", now()), Updates.set("attempts", 0),
                        Updates.unset("event_id"), Updates.unset("event_pos"), Updates.unset("event_type"), Updates.unset("error"),
                        Updates.unset("retryingSince")));
    }

    /**
     * A halt stays until a repair (ops retry or ops skip), a restart included. When two lanes halt, the
     * oldest event is named: the cursor waits before it, so that is the one a skip must pass over.
     */
    public void halt(String id, EventRef event, String error, int attempts) {
        outage.remove(id);
        Long position = position(event.id());
        subscriptions.updateOne(Filters.and(byId(id), Filters.or(Filters.ne("state", "halted"),
                Filters.exists("event_pos", false), position == null ? Filters.exists("_id") : Filters.gt("event_pos", position))),
                Updates.combine(
                Updates.set("state", "halted"),
                position == null ? Updates.unset("event_pos") : Updates.set("event_pos", position),
                Updates.set("event_id", event.id()),
                Updates.set("event_type", event.type()),
                Updates.set("error", error),
                Updates.set("attempts", attempts),
                Updates.set("since", now()),
                Updates.unset("retryingSince")));
    }

    /**
     * A process manager instance halts; written on its own, outside the step that failed. A failure on the first
     * event creates the record from {@code fresh} (a fresh instance's fields), so the halt is never lost.
     */
    public void haltProcess(String collection, String key, Map<String, Object> command, EventRef event, String error,
            int attempts, Document fresh) {
        Document insert = new Document(fresh);
        insert.remove("_id");
        insert.remove("halted");
        database.getCollection(collection).updateOne(Filters.eq("_id", key),
                Updates.combine(
                        Updates.set("halted", haltRecord(command, event, error, attempts)),
                        Updates.combine(insert.entrySet().stream().map(field -> Updates.setOnInsert(field.getKey(), field.getValue())).toList())),
                new UpdateOptions().upsert(true));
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
        Map<String, Object> command = null;
        if (instance.get("outbox") instanceof List<?> outbox && !outbox.isEmpty() && outbox.get(0) instanceof Map<?, ?> head) {
            command = new java.util.LinkedHashMap<>();
            command.put("id", String.valueOf(head.get("id")));
            Object type = head.get("command") != null ? head.get("command") : head.get("name");
            command.put("type", type == null ? null : String.valueOf(type));
        }
        String error = halted instanceof String text && !text.isBlank() ? text : "unknown";
        return haltRecord(command, null, error, Failure.DETERMINISTIC_ATTEMPTS);
    }

    /** The stored halt of an instance, in the shape /health reads back. */
    public static Document haltRecord(Map<String, Object> command, EventRef event, String error, int attempts) {
        return new Document("command", command == null ? null : new Document(command))
                .append("event", event == null ? null : new Document("id", event.id()).append("type", event.type()))
                .append("error", error).append("attempts", attempts).append("since", now());
    }


    /** ops retry: a halted subscription runs again from its cursor, with a fresh count. */
    public boolean retry(String id) {
        outage.remove(id);
        return subscriptions.updateOne(Filters.and(byId(id), Filters.in("state", "halted", "retrying")), Updates.combine(
                Updates.set("state", "running"),
                Updates.set("since", now()),
                Updates.set("attempts", 0),
                Updates.unset("failures"),
                Updates.unset("event_id"), Updates.unset("event_pos"),
                Updates.unset("event_type"),
                Updates.unset("error"),
                Updates.unset("retryingSince"))).getModifiedCount() == 1;
    }

    /** ops skip: only the event the subscription halted on is passed over, once, and only with this command. */
    public boolean skip(String id, String eventId) {
        outage.remove(id);
        boolean skipped = subscriptions.updateOne(
                Filters.and(byId(id), Filters.eq("state", "halted"), Filters.eq("event_id", eventId),
                        Filters.ne("event_type", READ_AFTER)),
                Updates.combine(
                        Updates.set("skip", eventId),
                        Updates.set("state", "running"),
                        Updates.set("since", now()),
                        Updates.set("attempts", 0),
                        Updates.unset("failures"),
                        Updates.unset("event_id"), Updates.unset("event_pos"),
                        Updates.unset("event_type"),
                        Updates.unset("error"))).getModifiedCount() == 1;
        if (skipped) {
            log.error("CRITICAL: subscription {} skips event {} by ops skip", id, eventId);
        }
        return skipped;
    }

    /** The event a repair told the subscription to pass over, or null. */
    public String skipping(String id) {
        Document document = subscriptions.find(byId(id)).first();
        return document == null ? null : document.getString("skip");
    }

    /** The skipped event was passed over: the order is used up. */
    public void skipped(String id, String eventId) {
        subscriptions.updateOne(Filters.and(byId(id), Filters.eq("skip", eventId)), Updates.unset("skip"));
    }

    public boolean isHalted(String id) {
        Document document = subscriptions.find(byId(id)).first();
        return document != null && "halted".equals(document.getString("state"));
    }

    private static Status status(Document document) {
        String state = document.getString("state") == null ? "running" : document.getString("state");
        boolean stuck = !state.equals("running") && document.getString("event_id") != null;
        Number attempts = (Number) document.get("attempts");
        return new Status(
                document.getString("_id"),
                state,
                stuck ? new EventRef(document.getString("event_id"), document.getString("event_type")) : null,
                state.equals("running") ? null : document.getString("error"),
                state.equals("running") || attempts == null ? 0 : attempts.intValue(),
                document.getString("since"));
    }

    public List<Status> statuses() {
        List<Status> all = new ArrayList<>();
        if (declared == null) {
            for (Document document : subscriptions.find().sort(new Document("_id", 1))) {
                all.add(status(document));
            }
            return all;
        }
        Map<String, Document> stored = new java.util.HashMap<>();
        for (Document document : subscriptions.find(Filters.in("_id", declared))) {
            stored.put(document.getString("_id"), document);
        }
        for (String id : declared) {
            Document document = stored.get(id);
            all.add(document != null ? status(document) : new Status(id, "running", null, null, 0, null));
        }
        return all;
    }

    public List<Status> halted() {
        return statuses().stream().filter(status -> status.state().equals("halted")).toList();
    }

    public List<Degraded> degraded() {
        Instant limit = Instant.now().minusMillis(DEGRADED_AFTER_MS);
        List<Degraded> out = new ArrayList<>();
        for (Document document : subscriptions.find(Filters.eq("state", "retrying"))) {
            if (!declares(document.getString("_id"))) {
                continue;
            }
            String since = document.getString("retryingSince");
            if (since != null && Instant.parse(since).isBefore(limit)) {
                out.add(new Degraded(document.getString("_id"), since, document.getString("error")));
            }
        }
        return out;
    }

    /** Every halted process manager instance, read from the store when asked. */
    public List<HaltedProcess> haltedProcesses() {
        return haltedProcesses(HALTED_LIST_CAP);
    }

    /** Every halted instance, for ops status. */
    public List<HaltedProcess> allHaltedProcesses() {
        return haltedProcesses(0);
    }

    // Halted instances per manager by instance id, at most {@code cap} of each (0: all).
    private List<HaltedProcess> haltedProcesses(int cap) {
        List<HaltedProcess> all = new ArrayList<>();
        processes.forEach((id, collection) -> {
            for (Document instance : database.getCollection(collection)
                    .find(Filters.and(Filters.exists("halted", true), Filters.nin("halted", false, null)))
                    .sort(new Document("_id", 1)).limit(cap)) {
                Document record = haltOf(instance);
                if (record != null) {
                    Number attempts = (Number) record.get("attempts");
                    Map<String, Object> command = null;
                    if (record.get("command") instanceof Document stored) {
                        command = new java.util.LinkedHashMap<>();
                        command.put("id", stored.get("id"));
                        command.put("type", stored.get("type"));
                    } else if (record.get("command") instanceof String legacy) {
                        command = new java.util.LinkedHashMap<>();
                        command.put("id", legacy);
                        command.put("type", null);
                    }
                    EventRef event = record.get("event") instanceof Document stored
                            ? new EventRef(stored.getString("id"), stored.getString("type")) : null;
                    all.add(new HaltedProcess(id, String.valueOf(instance.get("_id")), command, event,
                            record.getString("error"), attempts == null ? 0 : attempts.intValue(), record.getString("since")));
                }
            }
        });
        return all;
    }

    /** The registered process managers: subscription id to instance collection. */
    public Map<String, String> processes() {
        return Map.copyOf(processes);
    }
}
