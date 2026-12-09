package app.todo.support;

import com.mongodb.MongoCommandException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Facet;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UnwindOptions;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.bson.BsonValue;
import org.bson.Document;
import org.bson.conversions.Bson;

/** A read model's MongoDB collection as the {@link QueryEngine} reads it: only the rows that can match leave the store. */
public final class MongoStore implements QueryEngine.Store {

    private static final Document NO_WORDS =
            new Document(QueryEngine.WORDS, 0).append(QueryEngine.SECOND, 0).append(ReadModel.SORT, 0);

    /** What the store answers when the items of a facet are more than its 100 MB. */
    private static final int FACET_TOO_LARGE = 4_031_700;
    private static final int LARGE_PAGE_ATTEMPTS = 3;

    private final MongoCollection<Document> collection;
    private final ReadModel model;
    private final Vocabulary vocabulary;

    public MongoStore(MongoDatabase database, ReadModel model) {
        this.collection = database.getCollection(model.collection());
        this.model = model;
        this.vocabulary = model.vocabulary() ? Vocabulary.of(database, model) : null;
    }

    @Override
    public Set<String> vocabulary() {
        return vocabulary == null ? null : vocabulary.words();
    }

    @Override
    public boolean keepsVocabulary() {
        return vocabulary != null;
    }

    @Override
    public QueryEngine.Page page(List<List<QueryEngine.Term>> filter, List<QueryEngine.SortKey> order, long from, long size) {
        List<Bson> keys = new ArrayList<>();
        for (QueryEngine.SortKey key : order) {
            if (model.sorted().get(key.field()) != key.kind()) {
                return null;
            }
            String field = ReadModel.SORT + "." + key.field();
            keys.add(key.descending() ? Sorts.descending(field) : Sorts.ascending(field));
        }
        List<Bson> admitted = new ArrayList<>();
        admitted.add(Aggregates.match(filter(filter)));
        if (!keys.isEmpty()) {
            admitted.add(Aggregates.sort(Sorts.orderBy(keys)));
        }
        List<Bson> cut = new ArrayList<>();
        if (from > 0) {
            cut.add(new Document("$skip", from));
        }
        cut.add(new Document("$limit", Math.max(1, size)));
        try {
            return rows(counted(admitted, cut, NO_WORDS), size);
        } catch (MongoCommandException failure) {
            if (failure.getErrorCode() != FACET_TOO_LARGE) {
                throw failure;
            }
            return largePage(admitted, cut, size);
        }
    }

    private record Counted(List<Document> items, long total) {}

    private QueryEngine.Page rows(Counted read, long size) {
        return new QueryEngine.Page(size > 0 ? read.items().stream().map(model::row).toList() : List.of(), read.total());
    }

    // Rows and total from one aggregate: a row projected meanwhile is in both or in neither.
    private Counted counted(List<Bson> admitted, List<Bson> cut, Document projection) {
        List<Bson> items = new ArrayList<>(cut);
        items.add(new Document("$project", projection));
        List<Bson> pipeline = new ArrayList<>(admitted);
        pipeline.add(Aggregates.facet(new Facet("items", items), new Facet("total", Aggregates.count("n"))));
        // One document holds 16 MB only, so each row becomes one.
        pipeline.add(Aggregates.unwind("$items", new UnwindOptions().preserveNullAndEmptyArrays(true)));
        List<Document> out = new ArrayList<>();
        long total = 0;
        for (Document answer : collection.aggregate(pipeline).allowDiskUse(true)) {
            List<Document> count = answer.getList("total", Document.class);
            total = count.isEmpty() ? 0 : count.get(0).get("n", Number.class).longValue();
            if (answer.get("items") instanceof Document item) {
                out.add(item);
            }
        }
        return new Counted(out, total);
    }

    /** A page of very large rows: keys and total first, then exactly these versions; a row changed meanwhile starts it again. */
    private QueryEngine.Page largePage(List<Bson> admitted, List<Bson> cut, long size) {
        for (int attempt = 1; ; attempt++) {
            Counted keys = counted(admitted, cut, new Document(Rows.POSITION, 1));
            if (keys.items().isEmpty()) {
                return rows(keys, size);
            }
            List<Document> versions = keys.items().stream()
                    .map(key -> new Document("_id", key.get("_id")).append(Rows.POSITION, key.get(Rows.POSITION))).toList();
            Map<Object, Document> found = new HashMap<>();
            for (Document document : collection.find(new Document("$or", versions)).projection(NO_WORDS)) {
                found.put(document.get("_id"), document);
            }
            if (found.size() == versions.size() || attempt == LARGE_PAGE_ATTEMPTS) {
                List<Document> items = versions.stream().map(key -> found.get(key.get("_id"))).filter(Objects::nonNull).toList();
                return rows(new Counted(items, keys.total()), size);
            }
        }
    }

    @Override
    public List<Map<String, Object>> find(List<List<QueryEngine.Term>> filter) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Document document : collection.find(filter(filter)).projection(NO_WORDS)) {
            rows.add(model.row(document));
        }
        return rows;
    }

    @Override
    public List<QueryEngine.Candidate> candidates(
            List<List<QueryEngine.Term>> filter, Set<String> columns, Set<String> wordFields, Set<String> keep) {
        Document projection = new Document();
        for (String column : columns) {
            projection.append(model.field(column), 1);
        }
        // The word arrays come back cut to the words a query word can earn points on.
        List<Object> kept = new ArrayList<>(keep);
        for (String field : wordFields) {
            for (String root : List.of(QueryEngine.WORDS, QueryEngine.SECOND)) {
                projection.append(root + "." + field, new Document("$filter", new Document("input", "$" + root + "." + field)
                        .append("cond", new Document("$in", List.of("$$this", kept)))));
            }
        }
        List<QueryEngine.Candidate> out = new ArrayList<>();
        for (Document document : collection.find(filter(filter)).projection(projection)) {
            Map<String, Object> words = null;
            if (!wordFields.isEmpty()) {
                words = new HashMap<>();
                words.put(QueryEngine.WORDS, document.get(QueryEngine.WORDS));
                words.put(QueryEngine.SECOND, document.get(QueryEngine.SECOND));
            }
            out.add(new QueryEngine.Candidate(model.row(document), words));
        }
        return out;
    }

    @Override
    public List<Map<String, Object>> whole(List<QueryEngine.Candidate> page, String key) {
        if (page.isEmpty()) {
            return List.of();
        }
        List<Object> keys = new ArrayList<>();
        page.forEach(candidate -> keys.add(candidate.row().get(key)));
        Map<String, Map<String, Object>> byKey = new HashMap<>();
        for (Document document : collection.find(filter(List.of(List.of(new QueryEngine.Term(key, keys)))))
                .projection(NO_WORDS)) {
            Map<String, Object> row = model.row(document);
            byKey.put(String.valueOf(row.get(key)), row);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object name : keys) {
            Map<String, Object> row = byKey.get(String.valueOf(name));
            // A row deleted since it was read drops out of the page.
            if (row != null) {
                rows.add(row);
            }
        }
        return rows;
    }

    @Override
    public Set<String> distinct(String field) {
        Set<String> out = new LinkedHashSet<>();
        // An empty word list comes back as undefined; only strings are words.
        for (BsonValue value : collection.distinct(field, BsonValue.class)) {
            if (value.isString()) {
                out.add(value.asString().getValue());
            }
        }
        return out;
    }

    /** The AND of ORs as a MongoDB filter. */
    private Bson filter(List<List<QueryEngine.Term>> filter) {
        List<Bson> all = new ArrayList<>();
        for (List<QueryEngine.Term> any : filter) {
            List<Bson> terms = new ArrayList<>();
            any.forEach(term -> terms.add(Filters.in(model.field(term.field()), term.values())));
            all.add(terms.size() == 1 ? terms.get(0) : Filters.or(terms));
        }
        return all.isEmpty() ? new Document() : all.size() == 1 ? all.get(0) : Filters.and(all);
    }
}
