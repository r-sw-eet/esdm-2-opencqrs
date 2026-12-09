package app.todo.support;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bson.Document;
import org.bson.conversions.Bson;

/**
 * The words the rows of a search index hold now (proposal 0009), one document per word in
 * {@code <collection>_vocabulary} beside one version document that moves with every change of the word set.
 * A search reads the words from here, cached per process behind that version.
 */
public final class Vocabulary {

    public static final String SUFFIX = "_vocabulary";

    // A word is a string, so the version document can never be taken for one.
    private static final int VERSION_ID = 0;
    private static final Bson WORD_DOCS = Filters.type("_id", "string");
    private static final String LEAVING = "leaving";
    private static final String UNANNOUNCED = "unannounced";
    private static final int ROWS_BATCH = 10_000;
    private static final int ADD_BATCH = 1000;
    private static final int DROP_BATCH = 16;

    /** What this process remembers of one vocabulary between a row write and its settled words. */
    private static final class State {
        /** Per row whose write is not settled yet: the words it may have given up. A failed attempt leaves its entry. */
        final Map<String, Set<String>> open = new ConcurrentHashMap<>();
        /** The word set changed, or may have, since the version last moved. */
        final AtomicBoolean changed = new AtomicBoolean();
    }

    private record Cached(long version, Set<String> words) {}

    private static final Map<String, State> STATES = new ConcurrentHashMap<>();
    private static final Map<String, Cached> CACHED = new ConcurrentHashMap<>();

    private final MongoCollection<Document> rows;
    private final MongoCollection<Document> words;
    private final List<String> paths;
    private final State state;
    private final String name;

    /** {@code paths}: the row fields that carry stored words, first and second spellings of the search fields. */
    public Vocabulary(MongoCollection<Document> rows, MongoCollection<Document> words, List<String> paths) {
        this.rows = rows;
        this.words = words;
        this.paths = List.copyOf(paths);
        this.name = words.getNamespace().getFullName();
        this.state = STATES.computeIfAbsent(name, n -> new State());
    }

    /** The vocabulary of a search index, kept in {@code <collection>_vocabulary}. */
    public static Vocabulary of(com.mongodb.client.MongoDatabase database, ReadModel model) {
        return new Vocabulary(database.getCollection(model.collection()), database.getCollection(model.collection() + SUFFIX),
                QueryEngine.wordPaths(model.search()));
    }

    /**
     * One write of the row under {@code key}, which changes it in one step. Then the vocabulary gains the words
     * the row gained and loses those it gave up that no row holds. The row is read back after the write, so a
     * write the row refused (a replayed older event) changes nothing.
     */
    public void write(Object key, Runnable write) {
        String rowKey = String.valueOf(key);
        Set<String> old = storedWords(key);
        // An entry still open is a failed attempt: its write may have landed, so every word settles again.
        Set<String> retried = state.open.get(rowKey);
        Set<String> pending = new LinkedHashSet<>(old);
        if (retried != null) {
            pending.addAll(retried);
        }
        state.open.put(rowKey, pending);
        write.run();
        Set<String> now = storedWords(key);
        Set<String> lost = retried == null ? new LinkedHashSet<>() : new LinkedHashSet<>(retried);
        for (String word : old) {
            if (!now.contains(word)) {
                lost.add(word);
            }
        }
        state.open.put(rowKey, lost);
        List<String> gained = new ArrayList<>();
        for (String word : now) {
            if (retried != null || !old.contains(word)) {
                gained.add(word);
            }
        }
        addWords(gained);
        lost.removeAll(now);
        dropWords(new ArrayList<>(lost));
        state.open.remove(rowKey);
        announce();
    }

    /** Makes the vocabulary equal to the words the rows hold; run at start, before the projections write. */
    public void reconcile() {
        Set<String> held = held();
        List<String> known = known();
        Set<String> kept = new LinkedHashSet<>(known);
        List<String> missing = held.stream().filter(word -> !kept.contains(word)).toList();
        for (int i = 0; i < missing.size(); i += ADD_BATCH) {
            addWords(missing.subList(i, Math.min(missing.size(), i + ADD_BATCH)));
        }
        List<String> stale = known.stream().filter(word -> !held.contains(word)).toList();
        for (int i = 0; i < stale.size(); i += DROP_BATCH) {
            dropWords(stale.subList(i, Math.min(stale.size(), i + DROP_BATCH)));
        }
        Document version = words.find(Filters.eq("_id", VERSION_ID)).first();
        if (version != null && Boolean.TRUE.equals(version.get(UNANNOUNCED))) {
            state.changed.set(true);
        }
        announce();
    }

    // Through a cursor and in steps: all words as one answer may exceed 16 MB, and one read over all rows its time.
    private Set<String> held() {
        Set<String> held = new LinkedHashSet<>();
        List<Document> lists = paths.stream().map(path -> new Document("$ifNull", List.of("$" + path, List.of()))).toList();
        for (Document after = new Document(); ; ) {
            Document last = rows.find(after).projection(new Document("_id", 1)).sort(new Document("_id", 1)).skip(ROWS_BATCH - 1).first();
            Document step = last == null ? after : new Document("$and", List.of(after, new Document("_id", new Document("$lte", last.get("_id")))));
            for (Document word : rows.aggregate(List.of(new Document("$match", step),
                    new Document("$project", new Document("word", new Document("$concatArrays", lists))),
                    new Document("$unwind", "$word"), new Document("$group", new Document("_id", "$word")))).allowDiskUse(true)) {
                if (word.get("_id") instanceof String text) {
                    held.add(text);
                }
            }
            if (last == null) {
                return held;
            }
            after = new Document("_id", new Document("$gt", last.get("_id")));
        }
    }

    /** The words of the index; the version is read before the words, so a later change moves it again. */
    public Set<String> words() {
        Document versionDoc = words.find(Filters.eq("_id", VERSION_ID)).first();
        long version = versionDoc != null && versionDoc.get("version") instanceof Number n ? n.longValue() : 0;
        Cached hit = CACHED.get(name);
        if (hit != null && hit.version() == version) {
            return hit.words();
        }
        Set<String> read = java.util.Collections.unmodifiableSet(new LinkedHashSet<>(known()));
        CACHED.put(name, new Cached(version, read));
        return read;
    }

    private List<String> known() {
        List<String> out = new ArrayList<>();
        for (Document word : words.find(WORD_DOCS).projection(Projections.include("_id"))) {
            out.add(word.getString("_id"));
        }
        return out;
    }

    /** The stored words of the row under {@code key}; empty without a row. */
    private Set<String> storedWords(Object key) {
        Document row = rows.find(Filters.eq("_id", key))
                .projection(Projections.include(QueryEngine.WORDS, QueryEngine.SECOND)).first();
        Set<String> out = new LinkedHashSet<>();
        if (row == null) {
            return out;
        }
        for (String path : paths) {
            int dot = path.indexOf('.');
            if (row.get(path.substring(0, dot)) instanceof Document group
                    && group.get(path.substring(dot + 1)) instanceof List<?> list) {
                list.forEach(word -> {
                    if (word instanceof String text) {
                        out.add(text);
                    }
                });
            }
        }
        return out;
    }

    /** Moves the version after a change of the word set, so every reader drops its copy. */
    private void announce() {
        if (!state.changed.getAndSet(false)) {
            return;
        }
        try {
            words.updateOne(Filters.eq("_id", VERSION_ID), Updates.combine(Updates.inc("version", 1L), Updates.unset(UNANNOUNCED)), new UpdateOptions().upsert(true));
        } catch (RuntimeException failed) {
            state.changed.set(true);
            throw failed;
        }
    }

    // Called by the lane that just wrote the row holding the words; it also clears the mark of a drop
    // in flight, which then finds its mark gone and keeps the word.
    private void addWords(List<String> added) {
        if (added.isEmpty()) {
            return;
        }
        List<UpdateOneModel<Document>> writes = new ArrayList<>();
        for (String word : added) {
            writes.add(new UpdateOneModel<>(Filters.eq("_id", word), Updates.unset(LEAVING), new UpdateOptions().upsert(true)));
        }
        // A worker that dies before it announces leaves this mark for the next boot.
        writes.add(new UpdateOneModel<>(Filters.eq("_id", VERSION_ID), Updates.set(UNANNOUNCED, true), new UpdateOptions().upsert(true)));
        boolean none = false;
        try {
            none = words.bulkWrite(writes, new BulkWriteOptions().ordered(false)).getUpserts().stream()
                    .noneMatch(upsert -> upsert.getId().isString());
        } finally {
            // An answer that never came may have added words all the same.
            if (!none) {
                state.changed.set(true);
            }
        }
    }

    private boolean held(String word) {
        List<Bson> any = new ArrayList<>();
        for (String path : paths) {
            any.add(Filters.eq(path, word));
        }
        return rows.find(Filters.or(any)).projection(Projections.include("_id")).limit(1).first() != null;
    }

    /** Drops a word no row holds any more. A row that takes the word in between clears the mark and keeps it. */
    private void dropWord(String word) {
        if (held(word)) {
            return;
        }
        String mark = UUID.randomUUID().toString();
        if (words.updateOne(Filters.eq("_id", word), Updates.set(LEAVING, mark)).getMatchedCount() == 0 || held(word)) {
            return;
        }
        long dropped = -1;
        try {
            dropped = words.deleteOne(Filters.and(Filters.eq("_id", word), Filters.eq(LEAVING, mark))).getDeletedCount();
        } finally {
            if (dropped != 0) {
                state.changed.set(true);
            }
        }
    }

    // Every drop runs to its end before a failure is told (the reads' executor closes only when all are done),
    // so a retry never meets one still in flight.
    private void dropWords(List<String> dropped) {
        List<java.util.concurrent.Callable<Void>> drops = new ArrayList<>();
        for (String word : dropped) {
            drops.add(() -> {
                dropWord(word);
                return null;
            });
        }
        QueryEngine.atOnce(drops);
    }
}
