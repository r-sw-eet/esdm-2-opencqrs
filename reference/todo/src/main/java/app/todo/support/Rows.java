package app.todo.support;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.bson.conversions.Bson;
import tools.jackson.databind.JsonNode;

/**
 * The read store port a projection writes its rows through: one MongoDB collection per read model. A write lands only
 * on a row whose {@code _position} is absent or older, so an event handled again never sets a row back.
 */
public final class Rows {

    public static final String POSITION = "_position";

    private final ReadModel model;
    private final MongoCollection<Document> rows;
    private final MongoCollection<Document> deleted;
    private final Vocabulary vocabulary;

    public Rows(MongoDatabase database, ReadModel model) {
        this.model = model;
        this.rows = database.getCollection(model.collection());
        this.deleted = database.getCollection(model.deleted());
        this.vocabulary = model.vocabulary() ? Vocabulary.of(database, model) : null;
    }

    /** States a column of an insert: the value of the event, else the default. */
    public static void insert(Map<String, Object> columns, String column, Object value, Object otherwise) {
        columns.put(column, value == null ? otherwise : plain(value));
    }

    /** States a column of an update; an optional field the event leaves out states nothing. */
    public static void state(Map<String, Object> columns, String column, Object value) {
        if (value != null) {
            columns.put(column, plain(value));
        }
    }

    private static Object plain(Object value) {
        return value instanceof JsonNode node ? Json.value(node) : Numbers.plain(value);
    }

    /** The whole row of the key as of the event at {@code position}; a row that a later event removed stays removed. */
    public void upsert(Object key, Map<String, Object> columns, long position) {
        if (removedLater(key, position)) {
            return;
        }
        Map<String, Object> whole = new LinkedHashMap<>(columns);
        whole.put(model.key(), key);
        Document row = new Document();
        model.stored().forEach((column, field) -> row.append(field, whole.get(column)));
        model.reindex(whole).forEach((path, value) -> nest(row, path, value));
        row.append(POSITION, position);
        settled(key, () -> {
            if (rows.replaceOne(olderThan(key, position), row).getMatchedCount() == 0) {
                // Either no row of the key yet, or one at least as new: only the first is written.
                rows.updateOne(Filters.eq("_id", key), new Document("$setOnInsert", row), new UpdateOptions().upsert(true));
            }
        });
        // Again, since another worker may have removed it while it was written.
        removedLater(key, position);
    }

    /** Some columns of the row of the key as of the event at {@code position}. */
    public void update(Object key, Map<String, Object> columns, long position) {
        Document fields = new Document();
        columns.forEach((column, value) -> fields.append(model.field(column), value));
        fields.putAll(model.reindex(columns));
        fields.append(POSITION, position);
        settled(key, () -> rows.updateOne(olderThan(key, position), new Document("$set", fields)));
    }

    /** Removes the row of the key, unless a newer event wrote it, and keeps the position of the delete. */
    public void delete(Object key, long position) {
        deleted.updateOne(Filters.eq("_id", key),
                Updates.combine(Updates.max("position", position), Updates.set("at", Times.now())),
                new UpdateOptions().upsert(true));
        settled(key, () -> rows.deleteOne(olderThan(key, position)));
    }

    // Removed later than this event: a worker may have written the row after the delete and ended, so it goes here.
    private boolean removedLater(Object key, long position) {
        Document removed = deleted.find(Filters.eq("_id", key)).first();
        Object at = removed == null ? null : removed.getOrDefault("position", removed.get(POSITION));
        if (!(at instanceof Number removedAt) || removedAt.longValue() < position) {
            return false;
        }
        settled(key, () -> rows.deleteOne(olderThan(key, removedAt.longValue())));
        return true;
    }

    private void settled(Object key, Runnable write) {
        if (vocabulary == null) {
            write.run();
        } else {
            vocabulary.write(key, write);
        }
    }

    private static Bson olderThan(Object key, long position) {
        return Filters.and(Filters.eq("_id", key),
                Filters.or(Filters.exists(POSITION, false), Filters.lt(POSITION, position)));
    }

    static void nest(Document document, String path, Object value) {
        int dot = path.indexOf('.');
        String part = path.substring(0, dot);
        ((Document) document.computeIfAbsent(part, missing -> new Document())).append(path.substring(dot + 1), value);
    }

    /** How long a delete is remembered at least, and how often the worker looks for older ones. */
    public static final long DELETED_KEEP_MS = 86_400_000;

    public static final long DELETED_SWEEP_MS = 3_600_000;

    /** Forgets the deletes no redelivery can ask for any more: old ones, below the stored cursor. */
    static void forgetDeletes(MongoDatabase database, List<ReadModel> models, Cursor cursor) {
        for (ReadModel model : models) {
            // The deletes an earlier release kept had no time: they count from now.
            database.getCollection(model.deleted()).updateMany(Filters.exists("at", false),
                    Updates.combine(Updates.rename(POSITION, "position"), Updates.set("at", Times.now())));
            Long position = cursor.load(model.subscription());
            if (position != null) {
                database.getCollection(model.deleted()).deleteMany(Filters.and(
                        Filters.lt("at", Times.text(Instant.now().minusMillis(DELETED_KEEP_MS))),
                        Filters.lt("position", position)));
            }
        }
    }
}
