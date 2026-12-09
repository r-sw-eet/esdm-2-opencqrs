package app.todo.support;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import java.util.Map;
import java.util.function.Supplier;
import org.bson.Document;

/** Every subscription's durable cursor: the position of the newest event it is done with, in {@code subscriptions}. */
public final class Cursor {

    // Where the framework's processors kept their progress before the cursor moved beside the status.
    static final String LEGACY = "event_handling_progress";

    private static final UpdateOptions UPSERT = new UpdateOptions().upsert(true);

    private final MongoCollection<Document> subscriptions;
    private final MongoCollection<Document> legacy;

    public Cursor(MongoDatabase database) {
        this.subscriptions = database.getCollection(Registry.COLLECTION);
        this.legacy = database.getCollection(LEGACY);
    }

    /** The document of a subscription that runs, as the store keeps it. */
    static Document running() {
        return new Document("state", "running").append("event_id", null).append("event_type", null).append("error", null)
                .append("attempts", 0).append("since", Times.now());
    }

    /** The newest handled event the cursor knows by its hash; an older release moves the position without it. */
    public record Last(String id, String hash) {}

    /** Where a subscription goes on: after {@code position}, without the events an operator skipped. */
    public record Resume(Long position, Last last, java.util.Set<String> skipped) {}

    private static Resume resume(Document document) {
        if (document == null) {
            return new Resume(null, null, java.util.Set.of());
        }
        Long position = document.get("position") instanceof Number at ? (Long) at.longValue() : null;
        Last last = document.get("last") instanceof Document known && known.getString("hash") != null
                ? new Last(known.getString("id"), known.getString("hash")) : null;
        return new Resume(position, last, java.util.Set.copyOf(document.getList("skipped", String.class, java.util.List.of())));
    }

    public Resume resume(String id) {
        return resume(subscriptions.find(Filters.eq("_id", id)).first());
    }

    /** The position after which the subscription reads, or null to read from the first event. */
    public Long load(String id) {
        return resume(id).position();
    }

    /**
     * Moves the cursor forward with the event it stands on, and drops the skipped events it passes. It never moves
     * back, so a late save of an older prefix changes nothing; an event without a hash leaves {@code last} as it is.
     */
    public void save(String id, long position, Last last, java.util.Collection<String> passed) {
        Document moved = new Document("position", position);
        if (last != null) {
            moved.append("last", new Document("id", last.id()).append("hash", last.hash()));
        }
        Document update = new Document("$set", moved);
        if (!passed.isEmpty()) {
            update.append("$pull", new Document("skipped", new Document("$in", java.util.List.copyOf(passed))));
        }
        // Null matches a missing position too.
        subscriptions.updateOne(Filters.and(Filters.eq("_id", id), Filters.or(Filters.lt("position", position), Filters.eq("position", null))), update);
    }

    /** What a cursor says when its event store was restored to an older moment or replaced. */
    static final String ANOTHER_STORE = "the event store is not the one this read store has read";

    static Worker.Misconfigured anotherStore(String detail) {
        return new Worker.Misconfigured(ANOTHER_STORE + ": " + detail, null);
    }

    /** Compares a cursor with the store: nothing it has read may be missing or different there. */
    static void compare(String id, Resume at, Store store) {
        if (at.position() != null) {
            compare(id, at, store, store.head());
        }
    }

    private static void compare(String id, Resume at, Store store, Long head) {
        if (at.position() == null) {
            return;
        }
        if (head == null || at.position() > head) {
            throw anotherStore(id + " is at " + at.position() + ", and the newest event is " + (head == null ? "none" : head));
        }
        // By the id of the event and not by the position, which an older release moves alone.
        if (at.last() != null && !at.last().hash().equals(store.hashAt(Long.parseLong(at.last().id())))) {
            throw anotherStore("event " + at.last().id() + " is not the one " + id + " has handled");
        }
    }

    /** At boot, before any feed runs. The cursors are read before the head: another worker may move both meanwhile. */
    public void check(java.util.Collection<String> ids, Store store) {
        java.util.List<Document> stored = subscriptions.find(Filters.in("_id", ids)).into(new java.util.ArrayList<>());
        Long head = store.head();
        for (Document document : stored) {
            compare(document.getString("_id"), resume(document), store, head);
        }
    }

    /**
     * Creates the cursor of every subscription that has none: at the start of the stream, or at its head for
     * one that only reacts to what happens from now on. The api takes no command before this is done.
     */
    public void ensure(Map<String, Subscription.Start> starts, Supplier<Long> head) {
        Long end = null;
        boolean read = false;
        for (Map.Entry<String, Subscription.Start> entry : starts.entrySet()) {
            if (subscriptions.find(Filters.eq("_id", entry.getKey())).first() != null) {
                continue;
            }
            if (entry.getValue() == Subscription.Start.END && !read) {
                end = head.get();
                read = true;
            }
            Document fresh = running().append("position", entry.getValue() == Subscription.Start.END ? end : null);
            subscriptions.updateOne(Filters.eq("_id", entry.getKey()), new Document("$setOnInsert", fresh), UPSERT);
        }
    }

    /** True once every subscription has its document, so a command cannot store an event before a start position. */
    public boolean ensured(java.util.Collection<String> ids) {
        return subscriptions.countDocuments(Filters.in("_id", ids)) == ids.size();
    }

    /** A subscription renamed once: its cursor moves to the new id, so it does not read its history again. */
    public void carryOver(String oldId, String newId) {
        Document old = subscriptions.find(Filters.eq("_id", oldId)).first();
        Document older = legacy.find(Filters.eq("_id", oldId + ":0")).first();
        if (old == null && older == null) {
            return;
        }
        Long position = old != null && old.get("position") != null ? (Long) ((Number) old.get("position")).longValue()
                : older != null && older.getString("eventId") != null ? (Long) Long.parseLong(older.getString("eventId")) : null;
        if (position == null) {
            subscriptions.updateOne(Filters.eq("_id", newId), new Document("$setOnInsert", running().append("position", null)), UPSERT);
        } else {
            Document fresh = running();
            for (String kept : java.util.List.of("last", "skipped")) {
                if (old != null && old.get(kept) != null) {
                    fresh.append(kept, old.get(kept));
                }
            }
            subscriptions.updateOne(Filters.eq("_id", newId),
                    new Document("$max", new Document("position", position)).append("$setOnInsert", fresh), UPSERT);
        }
        subscriptions.deleteOne(Filters.eq("_id", oldId));
        legacy.deleteOne(Filters.eq("_id", oldId + ":0"));
    }
}
