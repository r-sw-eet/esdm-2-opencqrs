package app.todo.support;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;
import org.bson.Document;

/** Every subscription's durable cursor: the position of the newest event it is done with, in {@code subscriptions}. */
public final class Cursor {

    // Where the framework's processors kept their progress before the cursor moved beside the status.
    static final String LEGACY = "event_handling_progress";

    private final MongoCollection<Document> subscriptions;
    private final MongoCollection<Document> legacy;

    public Cursor(MongoDatabase database) {
        this.subscriptions = database.getCollection(Registry.COLLECTION);
        this.legacy = database.getCollection(LEGACY);
    }

    /** The position after which the subscription reads, or null to read from the first event. */
    public Long load(String id) {
        Document document = subscriptions.find(Filters.eq("_id", id)).first();
        return document == null || document.get("position") == null ? null : ((Number) document.get("position")).longValue();
    }

    /** Moves the cursor forward; it never moves back, so a late save of an older prefix changes nothing. */
    public void save(String id, long position) {
        long matched = subscriptions.updateOne(
                Filters.and(Filters.eq("_id", id),
                        Filters.or(Filters.eq("position", null), Filters.lt("position", position))),
                Updates.set("position", position)).getMatchedCount();
        if (matched == 0) {
            // No record at all (removed by hand, say) must not stop the cursor for good; a newer one is kept.
            subscriptions.updateOne(Filters.eq("_id", id),
                    Updates.combine(Updates.setOnInsert("id", id), Updates.setOnInsert("position", position),
                            Updates.setOnInsert("state", "running"), Updates.setOnInsert("attempts", 0)),
                    new UpdateOptions().upsert(true));
        }
    }

    /**
     * Creates the cursor of every subscription that has none: at the start of the stream, or at its head for
     * one that only reacts to what happens from now on. Runs before the app serves its first request.
     */
    public void ensure(Map<String, Subscription.Start> starts, Supplier<Long> head) {
        Long now = null;
        boolean headRead = false;
        for (Map.Entry<String, Subscription.Start> entry : starts.entrySet()) {
            if (subscriptions.find(Filters.eq("_id", entry.getKey())).first() != null) {
                continue;
            }
            if (entry.getValue() == Subscription.Start.END && !headRead) {
                now = head.get();
                headRead = true;
            }
            Long position = entry.getValue() == Subscription.Start.END ? now : null;
            subscriptions.updateOne(Filters.eq("_id", entry.getKey()),
                    Updates.combine(
                            Updates.setOnInsert("id", entry.getKey()),
                            Updates.setOnInsert("position", position),
                            Updates.setOnInsert("state", "running"),
                            Updates.setOnInsert("attempts", 0),
                            Updates.setOnInsert("since", Instant.now().toString())),
                    new UpdateOptions().upsert(true));
        }
    }

    /** A subscription renamed once: its cursor moves to the new id, so it does not read its history again. */
    public void carryOver(String oldId, String newId) {
        if (subscriptions.find(Filters.eq("_id", newId)).first() != null) {
            return;
        }
        Long position = null;
        Document old = subscriptions.find(Filters.eq("_id", oldId)).first();
        if (old != null && old.get("position") != null) {
            position = ((Number) old.get("position")).longValue();
        }
        Document older = legacy.find(Filters.eq("_id", oldId + ":0")).first();
        if (position == null && older != null && older.getString("eventId") != null) {
            position = Long.parseLong(older.getString("eventId"));
        }
        if (old == null && older == null) {
            return;
        }
        subscriptions.updateOne(Filters.eq("_id", newId),
                Updates.combine(
                        Updates.setOnInsert("id", newId),
                        Updates.setOnInsert("position", position),
                        Updates.setOnInsert("state", "running"),
                        Updates.setOnInsert("attempts", 0),
                        Updates.setOnInsert("since", Instant.now().toString())),
                new UpdateOptions().upsert(true));
        subscriptions.deleteOne(Filters.eq("_id", oldId));
        legacy.deleteOne(Filters.eq("_id", oldId + ":0"));
    }
}
