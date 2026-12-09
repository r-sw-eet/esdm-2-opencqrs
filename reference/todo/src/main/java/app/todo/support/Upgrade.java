package app.todo.support;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gives the rows of an older release the derived fields of this one. A mark per collection in {@value #MARKS} names
 * the definition its rows follow, so a boot whose mark matches reads no row.
 */
public final class Upgrade {

    public static final String MARKS = "derived_fields";

    /** Rows of one batch. */
    public static final int UPGRADE_BATCH = 500;

    /** The derived fields that are held before they are written, as they weigh in memory. */
    private static final long HELD_BYTES = 8_388_608;

    // A word is an object of its own, which weighs more than most words.
    private static final int WORD_BYTES = 56;

    private static final Logger log = LoggerFactory.getLogger(Upgrade.class);

    private final MongoCollection<Document> marks;
    private final MongoDatabase database;

    public Upgrade(MongoDatabase database) {
        this.database = database;
        this.marks = database.getCollection(MARKS);
    }

    /** Creates the indexes of the read models; an existing one of the same keys and options is kept. */
    public void ensureIndexes(List<ReadModel> models) {
        for (ReadModel model : models) {
            for (Document index : model.indexes()) {
                database.getCollection(model.collection()).createIndex(index);
            }
        }
    }

    /** Whether the rows of every read model follow the definitions of this release. */
    public boolean done(List<ReadModel> models) {
        return models.stream().filter(ReadModel::derives).allMatch(model -> {
            Document mark = marks.find(Filters.eq("_id", model.collection())).first();
            return mark != null && model.definition().equals(mark.getString("definition"));
        });
    }

    /**
     * Runs before the projections write. It goes on where an upgrade before it stopped, and two workers may do it at
     * once: a row is written only while it is as it was read.
     */
    public void run(List<ReadModel> models) {
        models.stream().filter(ReadModel::derives).forEach(this::run);
    }

    private void run(ReadModel model) {
        String id = model.collection();
        String definition = model.definition();
        Document mark = marks.find(Filters.eq("_id", id)).first();
        if (mark != null && definition.equals(mark.getString("definition"))) {
            settle(model);
            return;
        }
        Document fresh = new Document("definition", definition).append("after", null);
        marks.updateOne(Filters.eq("_id", id), Updates.setOnInsert("upgrading", fresh), new UpdateOptions().upsert(true));
        marks.updateOne(Filters.and(Filters.eq("_id", id), Filters.ne("upgrading.definition", definition)),
                Updates.set("upgrading", fresh));
        Document upgrading = marks.find(Filters.eq("_id", id)).first();
        Object after = upgrading != null && upgrading.get("upgrading") instanceof Document progress ? progress.get("after") : null;
        MongoCollection<Document> rows = database.getCollection(id);
        log.info("{}: upgrade of the rows to \"{}\" starts {}", id, definition, after == null ? "at the first row" : "after " + after);
        if (after == null) {
            renameObjectIds(rows);
        }
        long seen = 0;
        while (true) {
            int count = 0;
            long held = 0;
            List<UpdateOneModel<Document>> writes = new ArrayList<>();
            try (MongoCursor<Document> batch = rows.find(after == null ? new Document() : Filters.gt("_id", after))
                    .sort(Sorts.ascending("_id")).limit(UPGRADE_BATCH).iterator()) {
                while (batch.hasNext()) {
                    Document row = batch.next();
                    count++;
                    after = row.get("_id");
                    Document changed = changed(model, row);
                    if (changed.isEmpty()) {
                        continue;
                    }
                    // A row that a projection wrote since the read has its derived fields already.
                    writes.add(new UpdateOneModel<>(Filters.and(Filters.eq("_id", after), Filters.eq(Rows.POSITION, row.get(Rows.POSITION))),
                            new Document("$set", changed)));
                    held += weight(changed);
                    if (held >= HELD_BYTES) {
                        write(rows, writes);
                        writes.clear();
                        held = 0;
                    }
                }
            }
            write(rows, writes);
            seen += count;
            if (count < UPGRADE_BATCH) {
                break;
            }
            marks.updateOne(Filters.and(Filters.eq("_id", id), Filters.eq("upgrading.definition", definition)),
                    Updates.max("upgrading.after", after));
            log.info("{}: {} rows looked at", id, seen);
        }
        settle(model);
        // Another release that upgrades to its own definition keeps its progress.
        marks.updateOne(Filters.and(Filters.eq("_id", id), Filters.eq("upgrading.definition", definition)),
                Updates.combine(Updates.set("definition", definition), Updates.unset("upgrading")));
        log.info("{}: upgrade done, {} rows looked at", id, seen);
    }

    /** The derived fields the row lacks or has with another value. */
    private static Document changed(ReadModel model, Document row) {
        Document derived = new Document();
        if (!model.sorted().isEmpty()) {
            derived.append(ReadModel.SORT, new Document());
        }
        model.reindex(model.row(row)).forEach((path, value) -> Rows.nest(derived, path, value));
        derived.entrySet().removeIf(part -> part.getValue().equals(row.get(part.getKey())));
        return derived;
    }

    private static long weight(Object value) {
        return switch (value) {
            case Map<?, ?> fields -> fields.values().stream().mapToLong(Upgrade::weight).sum();
            case List<?> words -> words.stream().mapToLong(Upgrade::weight).sum();
            case String text -> WORD_BYTES + text.length();
            case null, default -> WORD_BYTES;
        };
    }

    private static void write(MongoCollection<Document> rows, List<UpdateOneModel<Document>> writes) {
        if (!writes.isEmpty()) {
            rows.bulkWrite(writes, new BulkWriteOptions().ordered(false));
        }
    }

    // An earlier release stored a key of 24 hexadecimal digits as an ObjectId, where no text finds it.
    private static void renameObjectIds(MongoCollection<Document> rows) {
        for (Document row : rows.find(Filters.type("_id", org.bson.BsonType.OBJECT_ID))) {
            ObjectId old = row.getObjectId("_id");
            Document renamed = new Document(row);
            renamed.remove("_id");
            rows.updateOne(Filters.eq("_id", old.toHexString()), new Document("$setOnInsert", renamed), new UpdateOptions().upsert(true));
            rows.deleteOne(Filters.eq("_id", old));
        }
    }

    private void settle(ReadModel model) {
        if (model.vocabulary()) {
            Vocabulary.of(database, model).reconcile();
        }
    }
}
