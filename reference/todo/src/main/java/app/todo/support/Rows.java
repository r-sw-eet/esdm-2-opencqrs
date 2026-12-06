package app.todo.support;

import java.util.Optional;
import java.util.function.BiConsumer;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

/**
 * The read store port a projection writes its rows through: one MongoDB collection per read model. Inside
 * {@link #at} every row carries the position of the event that wrote it ({@code _position}), and a write
 * of an older event than the one the row (or its deletion) already holds changes nothing.
 */
public final class Rows<R> {

    public static final String POSITION = "_position";

    /** Where a row's deletion is remembered, so a replayed older event does not bring it back. */
    public static final String DELETED_SUFFIX = "_deleted";

    private static final ThreadLocal<Long> APPLYING = new ThreadLocal<>();

    private final MongoTemplate mongo;
    private final Class<R> type;
    private final BiConsumer<Object, Runnable> vocabulary;

    public Rows(MongoTemplate mongo, Class<R> type) {
        this(mongo, type, null);
    }

    /** The rows of a search index: {@code vocabulary} runs each write (key, write) and settles the index's words with it. */
    public Rows(MongoTemplate mongo, Class<R> type, BiConsumer<Object, Runnable> vocabulary) {
        this.mongo = mongo;
        this.type = type;
        this.vocabulary = vocabulary;
    }

    /** Applies one event's writes at its position. */
    public static void at(long position, Runnable apply) {
        Long outer = APPLYING.get();
        APPLYING.set(position);
        try {
            apply.run();
        } finally {
            if (outer == null) {
                APPLYING.remove();
            } else {
                APPLYING.set(outer);
            }
        }
    }

    /** The position of the event being applied on this thread, or null outside a projection. */
    public static Long applying() {
        return APPLYING.get();
    }

    /** Writes the whole row under its key, unless a newer event already wrote or deleted it. */
    public void upsert(R row) {
        Long position = APPLYING.get();
        if (position == null && vocabulary == null) {
            mongo.save(row);
            return;
        }
        Document written = new Document();
        mongo.getConverter().write(row, written);
        Object key = written.get("_id");
        settled(key, () -> {
            if (position == null || !newer(key, position)) {
                mongo.save(row);
            }
        });
    }

    public void delete(Object key) {
        settled(key, () -> remove(key));
    }

    private void settled(Object key, Runnable write) {
        if (vocabulary == null) {
            write.run();
        } else {
            vocabulary.accept(key, write);
        }
    }

    private void remove(Object key) {
        Long position = APPLYING.get();
        if (position != null) {
            if (newer(key, position)) {
                return;
            }
            mongo.upsert(byKey(key), Update.update(POSITION, position), deleted());
        }
        mongo.remove(byKey(key), type);
    }

    public Optional<R> find(Object key) {
        return Optional.ofNullable(mongo.findById(key, type));
    }

    // Lanes keep one key's events in order, so a check before the write is enough within one subscription.
    private boolean newer(Object key, long position) {
        return later(mongo.findOne(byKey(key), Document.class, mongo.getCollectionName(type)), position)
                || later(mongo.findOne(byKey(key), Document.class, deleted()), position);
    }

    private static boolean later(Document stored, long position) {
        return stored != null && stored.get(POSITION) instanceof Number held && held.longValue() > position;
    }

    private String deleted() {
        return mongo.getCollectionName(type) + DELETED_SUFFIX;
    }

    private static Query byKey(Object key) {
        return Query.query(Criteria.where("_id").is(key));
    }
}
