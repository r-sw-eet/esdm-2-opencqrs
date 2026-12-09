package app.todo.support;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.bson.Document;

/**
 * One read model as the store keeps it: its collection, the column that names a row (stored as {@code _id}), the other
 * columns, and what its queries filter, sort and search by.
 */
public record ReadModel(
        String collection,
        String subscription,
        String key,
        Map<String, String> stored,
        List<String> filtered,
        Map<String, QueryEngine.Kind> sorted,
        List<List<QueryEngine.SortKey>> orders,
        QueryEngine.Search search,
        boolean vocabulary) {

    /** Where a row keeps the sort copies of its sorted columns. */
    public static final String SORT = "_sort";

    /** Counts the releases that derive other values from the same definition. */
    private static final String DERIVATION = "v1";

    /** Columns and their document fields, in turn and in the order of the model. */
    public static Map<String, String> columns(String... columnsAndFields) {
        Map<String, String> stored = new LinkedHashMap<>();
        for (int i = 0; i < columnsAndFields.length; i += 2) {
            stored.put(columnsAndFields[i], columnsAndFields[i + 1]);
        }
        return java.util.Collections.unmodifiableMap(stored);
    }

    /** Where the deletes of the rows are remembered, so an older event handled again brings none back. */
    public String deleted() {
        return collection + "_deleted";
    }

    /** The document field of a column. */
    public String field(String column) {
        return column.equals(key) ? "_id" : stored.getOrDefault(column, column);
    }

    /** What the derived fields of a row follow; rows of another definition are upgraded at boot. */
    public String definition() {
        StringBuilder out = new StringBuilder(DERIVATION).append(" sort ").append(new TreeMap<>(sorted));
        if (search != null) {
            out.append(" words ").append(QueryEngine.indexedFields(search));
            if (search.secondSpelling()) {
                out.append(" second");
            }
            if (search.stemming()) {
                out.append(" stem");
            }
        }
        return out.toString();
    }

    public boolean derives() {
        return !sorted.isEmpty() || search != null;
    }

    /** The derived fields of the given columns by their path; a column that is not given derives nothing. */
    public Map<String, Object> reindex(Map<String, Object> columns) {
        Map<String, Object> out = new LinkedHashMap<>();
        sorted.forEach((column, kind) -> {
            if (columns.containsKey(column)) {
                out.put(SORT + "." + column, QueryEngine.sortValue(kind, columns.get(column)));
            }
        });
        if (search != null) {
            for (String field : QueryEngine.indexedFields(search)) {
                if (columns.containsKey(field)) {
                    QueryEngine.words(search, field, columns).forEach((root, words) -> out.put(root + "." + field, words));
                }
            }
        }
        return out;
    }

    /** The document as the engine and the caller see it: every column, and no field with a leading underscore. */
    public Map<String, Object> row(Document document) {
        Map<String, Object> row = new LinkedHashMap<>();
        if (document.containsKey("_id")) {
            row.put(key, Numbers.plain(document.get("_id")));
        }
        stored.forEach((column, field) -> row.put(column, Numbers.plain(document.get(field))));
        return row;
    }

    /** The indexes its queries use, each as the keys of one index. */
    public List<Document> indexes() {
        List<Document> out = new ArrayList<>();
        for (String column : filtered) {
            if (!column.equals(key)) {
                out.add(new Document(field(column), 1));
            }
        }
        for (List<QueryEngine.SortKey> order : orders) {
            Document index = new Document();
            // MongoDB refuses a field twice in one index, as a list sorted by its own key has it.
            order.forEach(sort -> index.putIfAbsent(SORT + "." + sort.field(), sort.descending() ? -1 : 1));
            out.add(index);
        }
        if (search != null) {
            QueryEngine.indexedFields(search).forEach(field -> out.add(new Document(QueryEngine.WORDS + "." + field, 1)));
            if (search.secondSpelling()) {
                search.fields().forEach(field -> out.add(new Document(QueryEngine.SECOND + "." + field.name(), 1)));
            }
        }
        return out.stream().distinct().toList();
    }
}
