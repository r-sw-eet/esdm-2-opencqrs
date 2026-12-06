package app.todo.support;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Facet;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.bson.BsonValue;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;

/** A read model's MongoDB collection as the {@link QueryEngine} reads it: only the rows that can match leave the store. */
public final class MongoStore implements QueryEngine.Store {

    /** Where a row keeps the sort copies of its sorted columns, and the version of the set it was written with. */
    public static final String SORT = "_sort";
    static final String SORT_VERSION = "_v";

    private static final Document NO_WORDS =
            new Document(QueryEngine.WORDS, 0).append(QueryEngine.SECOND, 0).append(SORT, 0);

    private final MongoCollection<Document> collection;
    private final Map<String, String> storedNames;
    private final Function<Document, Map<String, Object>> decode;
    private final Map<String, QueryEngine.Kind> sorted;
    private final Supplier<Set<String>> vocabulary;
    private final Set<String> indexedOrders = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** {@code storedNames} maps a column to its document field where they differ (the key is {@code _id}). */
    public MongoStore(
            MongoCollection<Document> collection, Map<String, String> storedNames, Function<Document, Map<String, Object>> decode) {
        this(collection, storedNames, decode, Map.of());
    }

    /** {@code sorted}: the columns every row keeps a sort copy of, with the order they sort in. */
    public MongoStore(
            MongoCollection<Document> collection,
            Map<String, String> storedNames,
            Function<Document, Map<String, Object>> decode,
            Map<String, QueryEngine.Kind> sorted) {
        this(collection, storedNames, decode, sorted, null);
    }

    /** {@code vocabulary}: the words a search index's rows hold, read instead of the words of every row. */
    public MongoStore(
            MongoCollection<Document> collection,
            Map<String, String> storedNames,
            Function<Document, Map<String, Object>> decode,
            Map<String, QueryEngine.Kind> sorted,
            Supplier<Set<String>> vocabulary) {
        this.collection = collection;
        this.storedNames = storedNames;
        this.decode = decode;
        this.sorted = sorted;
        this.vocabulary = vocabulary;
    }

    @Override
    public Set<String> vocabulary() {
        return vocabulary == null ? null : vocabulary.get();
    }

    @Override
    public boolean keepsVocabulary() {
        return vocabulary != null;
    }

    @Override
    public QueryEngine.Page page(List<List<QueryEngine.Term>> filter, List<QueryEngine.SortKey> order, long from, long size) {
        List<Bson> keys = new ArrayList<>();
        Document index = new Document();
        for (QueryEngine.SortKey key : order) {
            if (sorted.get(key.field()) != key.kind()) {
                return null;
            }
            String field = SORT + "." + key.field();
            keys.add(key.descending() ? Sorts.descending(field) : Sorts.ascending(field));
            index.append(field, key.descending() ? -1 : 1);
        }
        if (indexedOrders.add(index.toJson())) {
            collection.createIndex(index);
        }
        // Rows and total from one aggregate: a row projected meanwhile is in both or in neither.
        List<Bson> items = new ArrayList<>();
        if (from > 0) {
            items.add(new Document("$skip", from));
        }
        items.add(new Document("$limit", Math.max(1, size)));
        items.add(new Document("$project", NO_WORDS));
        List<Bson> pipeline = new ArrayList<>();
        pipeline.add(Aggregates.match(filter(filter, storedNames)));
        if (!keys.isEmpty()) {
            pipeline.add(Aggregates.sort(Sorts.orderBy(keys)));
        }
        pipeline.add(Aggregates.facet(new Facet("items", items), new Facet("total", Aggregates.count("n"))));
        Document answer = collection.aggregate(pipeline).allowDiskUse(true).first();
        List<Map<String, Object>> rows = new ArrayList<>();
        long total = 0;
        if (answer != null) {
            List<Document> counted = answer.getList("total", Document.class);
            total = counted.isEmpty() ? 0 : ((Number) counted.get(0).get("n")).longValue();
            if (size > 0) {
                for (Document document : answer.getList("items", Document.class)) {
                    rows.add(decode.apply(document));
                }
            }
        }
        return new QueryEngine.Page(rows, total);
    }

    /** The sort copies a row is stored with, plus the version of the sorted set, so a changed set is written again. */
    public static Document sortCopies(Map<String, QueryEngine.Kind> sorted, Map<String, Object> row) {
        Document copies = new Document(SORT_VERSION, version(sorted));
        sorted.forEach((column, kind) -> copies.append(column, QueryEngine.sortValue(kind, row.get(column))));
        return copies;
    }

    static String version(Map<String, QueryEngine.Kind> sorted) {
        return new java.util.TreeMap<>(sorted).toString();
    }

    /** Writes the sort copies of rows stored before the read model kept them, or with another sorted set. */
    public static void backfillSortCopies(
            MongoCollection<Document> collection, Map<String, QueryEngine.Kind> sorted, Function<Document, Map<String, Object>> decode) {
        String version = version(sorted);
        for (Document document : collection.find(Filters.ne(SORT + "." + SORT_VERSION, version))) {
            collection.updateOne(
                    Filters.and(Filters.eq("_id", document.get("_id")), Filters.ne(SORT + "." + SORT_VERSION, version)),
                    Updates.set(SORT, sortCopies(sorted, decode.apply(document))));
        }
    }

    @Override
    public List<Map<String, Object>> find(List<List<QueryEngine.Term>> filter) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Document document : collection.find(filter(filter, storedNames)).projection(NO_WORDS)) {
            rows.add(decode.apply(document));
        }
        return rows;
    }

    @Override
    public List<QueryEngine.Candidate> candidates(
            List<List<QueryEngine.Term>> filter, Set<String> columns, Set<String> wordFields, Set<String> keep) {
        Document projection = new Document();
        for (String column : columns) {
            projection.append(storedNames.getOrDefault(column, column), 1);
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
        for (Document document : collection.find(filter(filter, storedNames)).projection(projection)) {
            Map<String, Object> words = null;
            if (!wordFields.isEmpty()) {
                words = new java.util.HashMap<>();
                words.put(QueryEngine.WORDS, document.get(QueryEngine.WORDS));
                words.put(QueryEngine.SECOND, document.get(QueryEngine.SECOND));
            }
            out.add(new QueryEngine.Candidate(decode.apply(document), words));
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
        Map<String, Map<String, Object>> byKey = new java.util.HashMap<>();
        for (Document document : collection.find(filter(List.of(List.of(new QueryEngine.Term(key, keys))), storedNames))
                .projection(NO_WORDS)) {
            Map<String, Object> row = decode.apply(document);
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

    /** The AND of ORs as a MongoDB filter; an {@code _id} also matches the ObjectId a string key may be stored as. */
    public static Bson filter(List<List<QueryEngine.Term>> filter, Map<String, String> storedNames) {
        List<Bson> all = new ArrayList<>();
        for (List<QueryEngine.Term> any : filter) {
            List<Bson> terms = new ArrayList<>();
            for (QueryEngine.Term term : any) {
                String field = storedNames.getOrDefault(term.field(), term.field());
                List<Object> values = new ArrayList<>(term.values());
                if (field.equals("_id")) {
                    for (Object value : term.values()) {
                        if (value instanceof String text && ObjectId.isValid(text)) {
                            values.add(new ObjectId(text));
                        }
                    }
                }
                terms.add(Filters.in(field, values));
            }
            all.add(terms.size() == 1 ? terms.get(0) : Filters.or(terms));
        }
        return all.isEmpty() ? new Document() : all.size() == 1 ? all.get(0) : Filters.and(all);
    }

    /** Creates the ascending indexes a collection's queries use; creating an existing one is a no-op. */
    public static void ensureIndexes(MongoCollection<Document> collection, List<String> fields) {
        for (String field : fields) {
            collection.createIndex(new Document(field, 1));
        }
    }

    /** Adds the words to rows stored before the read model kept them; a row saved since is left alone. */
    public static void reindex(MongoCollection<Document> collection, Function<Document, Map<String, Object>> words) {
        for (Document document : collection.find(Filters.exists(QueryEngine.WORDS, false))) {
            Map<String, Object> computed = words.apply(document);
            collection.updateOne(
                    Filters.and(Filters.eq("_id", document.get("_id")), Filters.exists(QueryEngine.WORDS, false)),
                    Updates.combine(
                            Updates.set(QueryEngine.WORDS, computed.get(QueryEngine.WORDS)),
                            Updates.set(QueryEngine.SECOND, computed.get(QueryEngine.SECOND))));
        }
    }
}
