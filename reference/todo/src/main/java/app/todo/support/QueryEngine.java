package app.todo.support;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;

/**
 * Query parameters (proposal 0008) and the search index (proposal 0009) over the rows of one read
 * model: parse and check the request, filter, search, score, sort, page and count. It runs in the
 * app, not in the store, so both targets answer alike.
 */
public final class QueryEngine {

    private QueryEngine() {}

    public enum Kind { TEXT, BYTES, NUMBER, RELEVANCE, DISTANCE }

    public record Param(
            String name,
            String type,
            String itemType,
            boolean required,
            Object defaultValue,
            Double minimum,
            Double maximum,
            List<Object> enumValues,
            Integer maxLength,
            String format) {}

    /** The store-side form of a constraint: row field {@code field} equals the parameter, or one of its items. */
    public record Narrow(String field, String parameter, boolean list) {}

    public record Constraint(
            String name,
            Set<String> parameters,
            Set<String> rowFields,
            BiPredicate<Map<String, Object>, Map<String, Object>> rule,
            Narrow narrow) {}

    /** A row passes when {@code field} equals one of {@code values}, or holds a list with one of them. */
    public record Term(String field, List<Object> values) {}

    /** Where the rows live; {@code find} may answer more rows than its AND of ORs admits, never fewer. */
    public interface Store {
        List<Map<String, Object>> find(List<List<Term>> filter);

        Set<String> distinct(String field);

        /** The words the rows of a search index hold, from the index's vocabulary; null without one (then the word fields are read). */
        default Set<String> vocabulary() {
            return null;
        }

        /** Whether {@link #vocabulary()} answers; asked before the reads of a search are started. */
        default boolean keepsVocabulary() {
            return false;
        }

        /**
         * The rows {@code filter} admits exactly, in {@code order}, from {@code from} on, at most {@code size}
         * of them, with the count of all; null when this store cannot order them itself.
         */
        default Page page(List<List<Term>> filter, List<SortKey> order, long from, long size) {
            return null;
        }

        /**
         * The rows {@code filter} admits as {@code find} does, each holding at least {@code columns}, with
         * the stored words of {@code wordFields} cut to {@code keep}; a store without stored words answers
         * whole rows and no words.
         */
        default List<Candidate> candidates(List<List<Term>> filter, Set<String> columns, Set<String> wordFields, Set<String> keep) {
            List<Candidate> out = new ArrayList<>();
            for (Map<String, Object> row : find(filter)) {
                out.add(new Candidate(row, null));
            }
            return out;
        }

        /** The whole rows of {@code page}, in its order; {@code key} is the column that names a row. */
        default List<Map<String, Object>> whole(List<Candidate> page, String key) {
            List<Map<String, Object>> out = new ArrayList<>();
            page.forEach(candidate -> out.add(candidate.row()));
            return out;
        }
    }

    /** A row as the engine filters, scores and sorts it, with its stored words when the store keeps them. */
    public record Candidate(Map<String, Object> row, Map<String, Object> words) {}

    public record Page(List<Map<String, Object>> rows, long total) {}

    public static final String WORDS = "_words";
    public static final String SECOND = "_second";

    public record SortKey(String field, boolean descending, Kind kind) {}

    public record SearchField(String name, double weight) {}

    /** The settings of a search index read model; zero switches prefix or typo matching off. */
    public record Search(
            List<SearchField> fields,
            int prefixMin,
            int oneTypo,
            int twoTypos,
            boolean secondSpelling,
            Map<String, Set<String>> synonyms,
            boolean stemming,
            List<String> prefixCutFields,
            String latField,
            String lngField) {}

    public record Spec(
            String name,
            boolean list,
            String key,
            List<Param> params,
            List<Constraint> constraints,
            Map<String, List<SortKey>> sorts,
            Search search,
            List<String> facets) {}

    public record Result(int status, Object body) {}

    @SafeVarargs
    public static Map<String, List<SortKey>> orderedMap(Map.Entry<String, List<SortKey>>... entries) {
        Map<String, List<SortKey>> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<SortKey>> entry : entries) {
            out.put(entry.getKey(), entry.getValue());
        }
        return out;
    }

    /** The synonym setting, one {@code a = b, c} per line, both directions, in the words of section 2. */
    public static Map<String, Set<String>> synonyms(String raw, boolean stemming) {
        Map<String, Set<String>> out = new HashMap<>();
        if (raw == null) {
            return out;
        }
        for (String line : raw.split("\\R")) {
            int equals = line.indexOf('=');
            if (equals < 0) {
                continue;
            }
            List<String> left = Text.words(line.substring(0, equals));
            if (left.isEmpty()) {
                continue;
            }
            String word = stemming ? Text.stem(left.get(0)) : left.get(0);
            for (String part : line.substring(equals + 1).split(",")) {
                for (String target : Text.words(part)) {
                    String other = stemming ? Text.stem(target) : target;
                    out.computeIfAbsent(word, k -> new LinkedHashSet<>()).add(other);
                    out.computeIfAbsent(other, k -> new LinkedHashSet<>()).add(word);
                }
            }
        }
        return out;
    }

    /** The names and values of a raw query string as plain text: the names and the order of the caller, and a wrong escape as it stands. */
    public static Map<String, List<String>> parameters(String query) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String part : query == null ? new String[0] : query.split("&")) {
            if (!part.isEmpty()) {
                int equals = part.indexOf('=');
                out.computeIfAbsent(decoded(equals < 0 ? part : part.substring(0, equals)), name -> new ArrayList<>())
                        .add(equals < 0 ? "" : decoded(part.substring(equals + 1)));
            }
        }
        return out;
    }

    private static String decoded(String text) {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            int high = bytes[i] == '%' && i + 2 < bytes.length ? Character.digit(bytes[i + 1], 16) : -1;
            int low = high < 0 ? -1 : Character.digit(bytes[i + 2], 16);
            if (low >= 0) {
                out.write(high * 16 + low);
                i += 2;
            } else {
                out.write(bytes[i] == '+' ? ' ' : bytes[i]);
            }
        }
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        final String parameter;
        final String errorCode;

        Refused(String parameter, String message) {
            this(parameter, message, "INVALID_PARAMETER");
        }

        Refused(String parameter, String message, String errorCode) {
            super(message);
            this.parameter = parameter;
            this.errorCode = errorCode;
        }
    }

    private static final Pattern POINT = Pattern.compile("^\\s*(-?\\d+(?:\\.\\d+)?)\\s*,\\s*(-?\\d+(?:\\.\\d+)?)\\s*$");
    private static final List<String> VERB_PREFIXES = List.of("be", "ge", "ver", "zer", "ent", "er", "miss");

    public static Result run(Spec spec, Map<String, List<String>> request, Store store) {
        Map<String, Object> params;
        double[] near;
        try {
            params = parseParams(spec, request);
            near = near(spec, params);
        } catch (Refused refused) {
            return refusal(spec, refused);
        }

        Matcher matcher = spec.search() == null ? null : new Matcher(spec.search(), store, (String) params.get("q"));
        Result paged = inStore(spec, params, matcher, near, store);
        if (paged != null) {
            return paged;
        }
        List<List<Term>> filter = narrowing(spec, params, matcher);
        Set<String> wordFields = new LinkedHashSet<>();
        if (matcher != null && matcher.hasWords()) {
            spec.search().fields().forEach(field -> wordFields.add(field.name()));
        }
        // Only what filtering, scoring, sorting and facets read leaves the store; the page is read whole after.
        List<Candidate> candidates = filter == null
                ? List.of()
                : store.candidates(filter, columns(spec, params), wordFields, matcher == null ? Set.of() : matcher.keep);
        Map<Map<String, Object>, Scored> scores = new java.util.IdentityHashMap<>();

        Map<Map<String, Object>, Scored> scored = new java.util.IdentityHashMap<>();
        List<Candidate> hits = new ArrayList<>();
        for (Candidate candidate : candidates) {
            Map<String, Object> row = candidate.row();
            if (!matches(spec, row, params, null)) {
                continue;
            }
            Scored score = score(matcher, candidate, scores);
            if (score == null) {
                continue;
            }
            if (near != null) {
                score = score.withDistance(distance(near, row.get(spec.search().latField()), row.get(spec.search().lngField())));
            }
            scored.put(row, score);
            hits.add(candidate);
        }

        List<SortKey> order = new ArrayList<>();
        Object sort = params.get("sort");
        if (sort != null && spec.sorts().containsKey(String.valueOf(sort))) {
            order.addAll(spec.sorts().get(String.valueOf(sort)));
        }
        order.add(new SortKey(spec.key(), false, Kind.BYTES));
        hits.sort(comparator(order, scored, textKeys(order, hits)));

        List<Candidate> shown;
        if (spec.list()) {
            // In double arithmetic, so a page far past the end answers no rows instead of overflowing.
            double page = ((Number) params.get("page")).doubleValue();
            double size = ((Number) params.get("pageSize")).doubleValue();
            int from = (int) Math.max(0, Math.min(hits.size(), (page - 1) * size));
            int to = (int) Math.max(from, Math.min(hits.size(), from + size));
            shown = hits.subList(from, to);
        } else {
            shown = hits.isEmpty() ? List.of() : hits.subList(0, 1);
        }
        // A row can change between the scoring read and this one: one that is gone, or no longer passes the
        // filter or the words, leaves the page. Total and facets stay as scored.
        Map<String, Map<String, Object>> whole = new HashMap<>();
        for (Map<String, Object> row : store.whole(shown, spec.key())) {
            whole.put(String.valueOf(row.get(spec.key())), row);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        List<Candidate> kept = new ArrayList<>();
        for (Candidate candidate : shown) {
            Map<String, Object> row = whole.get(String.valueOf(candidate.row().get(spec.key())));
            if (row == null || !matches(spec, row, params, null)
                    || (matcher != null && matcher.score(new Candidate(row, null)) == null)) {
                continue;
            }
            items.add(row);
            kept.add(candidate);
        }
        shown = kept;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", new ArrayList<>(items));
        // A one-row query with several matches still counts them all, so broken data shows.
        body.put("total", (long) hits.size());
        if (!spec.facets().isEmpty()) {
            body.put("facets", facets(spec, candidates, params, matcher, scores));
        }
        boolean words = matcher != null && matcher.hasWords();
        if (words || near != null) {
            List<Object> entries = new ArrayList<>();
            for (Candidate item : shown) {
                Scored score = scored.get(item.row());
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("matchedIn", score.matchedIn());
                if (score.distance() != null) {
                    entry.put("distance", score.distance());
                }
                entries.add(entry);
            }
            body.put("hits", entries);
        }
        return new Result(200, body);
    }

    /**
     * A list without words or distance whose every applied constraint the store applies exactly: the store filters,
     * orders, pages and counts, so only the page and what facets count leave it. Null when the app must.
     */
    private static Result inStore(Spec spec, Map<String, Object> params, Matcher matcher, double[] near, Store store) {
        if (!spec.list() || near != null || (matcher != null && matcher.active)) {
            return null;
        }
        List<List<Term>> filter = new ArrayList<>();
        for (Constraint constraint : spec.constraints()) {
            if (!params.keySet().containsAll(constraint.parameters())) {
                continue;
            }
            Narrow narrow = constraint.narrow();
            if (narrow == null) {
                return null;
            }
            Object value = params.get(narrow.parameter());
            List<Object> values = narrow.list() && value instanceof List<?> items ? new ArrayList<>(items) : List.of(value);
            filter.add(List.of(new Term(narrow.field(), values)));
        }
        List<SortKey> order = new ArrayList<>();
        Object sort = params.get("sort");
        if (sort != null && spec.sorts().containsKey(String.valueOf(sort))) {
            order.addAll(spec.sorts().get(String.valueOf(sort)));
        }
        order.add(new SortKey(spec.key(), false, Kind.BYTES));
        // Without words every row is as relevant as the next.
        order.removeIf(key -> key.kind() == Kind.RELEVANCE);
        if (order.stream().anyMatch(key -> key.kind() == Kind.DISTANCE)) {
            return null;
        }
        double page = ((Number) params.get("page")).doubleValue();
        double size = ((Number) params.get("pageSize")).doubleValue();
        double from = Math.max(0, (page - 1) * size);
        List<java.util.concurrent.Callable<Object>> reads = new ArrayList<>();
        reads.add(() -> store.page(filter, order, from >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) from, (long) size));
        if (!spec.facets().isEmpty()) {
            reads.add(() -> store.candidates(narrowing(spec, params, null), columns(spec, params), Set.of(), Set.of()));
        }
        List<Object> read = atOnce(reads);
        Page answer = (Page) read.get(0);
        if (answer == null) {
            return null;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", new ArrayList<>(answer.rows()));
        body.put("total", answer.total());
        if (!spec.facets().isEmpty()) {
            @SuppressWarnings("unchecked")
            List<Candidate> counted = (List<Candidate>) read.get(1);
            body.put("facets", facets(spec, counted, params, null, new java.util.IdentityHashMap<>()));
        }
        return new Result(200, body);
    }

    /** The columns a candidate must hold: the key, what constraints and facets read, the sort fields and the position. */
    private static Set<String> columns(Spec spec, Map<String, Object> params) {
        Set<String> columns = new LinkedHashSet<>();
        columns.add(spec.key());
        spec.constraints().forEach(constraint -> columns.addAll(constraint.rowFields()));
        columns.addAll(spec.facets());
        Object sort = params.get("sort");
        if (sort != null && spec.sorts().containsKey(String.valueOf(sort))) {
            for (SortKey key : spec.sorts().get(String.valueOf(sort))) {
                if (key.kind() != Kind.RELEVANCE && key.kind() != Kind.DISTANCE) {
                    columns.add(key.field());
                }
            }
        }
        if (spec.search() != null && spec.search().latField() != null) {
            columns.add(spec.search().latField());
            columns.add(spec.search().lngField());
        }
        return columns;
    }

    /** Per text sort key and hit the sort copy and the NFC form, computed once instead of per comparison. */
    private static Map<String, Map<Map<String, Object>, String[]>> textKeys(List<SortKey> order, List<Candidate> hits) {
        Map<String, Map<Map<String, Object>, String[]>> out = new HashMap<>();
        for (SortKey key : order) {
            if (key.kind() != Kind.TEXT || out.containsKey(key.field())) {
                continue;
            }
            Map<Map<String, Object>, String[]> copies = new java.util.IdentityHashMap<>();
            for (Candidate hit : hits) {
                String value = string(hit.row().get(key.field()));
                copies.put(hit.row(), new String[] {Text.sortCopy(value), Text.nfc(value)});
            }
            out.put(key.field(), copies);
        }
        return out;
    }

    /** The stored sort copy of a row's value under one sort key, ordered by the store as the app orders them. */
    public static Object sortValue(Kind kind, Object value) {
        return switch (kind) {
            case NUMBER -> number(value);
            case TEXT -> Text.sortCopy(string(value)) + "\u0001" + Text.nfc(string(value));
            default -> string(value);
        };
    }

    // ---- the request -------------------------------------------------------

    static Map<String, Object> parseParams(Spec spec, Map<String, List<String>> request) {
        Set<String> declared = new LinkedHashSet<>();
        spec.params().forEach(param -> declared.add(param.name()));
        for (String key : new java.util.TreeSet<>(request.keySet())) {
            if (!declared.contains(key)) {
                throw new Refused(key, key + " is not a parameter of " + spec.name(), "UNKNOWN_PARAMETER");
            }
        }

        Map<String, Object> params = new LinkedHashMap<>();
        for (Param param : spec.params()) {
            List<String> values = request.get(param.name());
            if (values == null || values.isEmpty()) {
                if (param.defaultValue() != null) {
                    params.put(param.name(), param.defaultValue());
                } else if (param.required()) {
                    throw new Refused(param.name(), param.name() + " is required");
                }
                continue;
            }
            if (param.type().equals("array")) {
                List<Object> items = new ArrayList<>();
                for (String value : values) {
                    items.add(scalar(param, param.itemType(), value));
                }
                items.forEach(item -> check(param, item));
                params.put(param.name(), items);
                continue;
            }
            if (values.size() > 1) {
                throw new Refused(param.name(), param.name() + " takes one value");
            }
            Object value = scalar(param, param.type(), values.get(0));
            check(param, value);
            params.put(param.name(), value);
        }
        return params;
    }

    private static final Pattern INTEGER = Pattern.compile("^-?(0|[1-9]\\d*)$");
    /** The largest integer that every client reads without loss. */
    private static final java.math.BigInteger LARGEST = java.math.BigInteger.valueOf((1L << 53) - 1);
    private static final Pattern NUMBER = Pattern.compile("^-?(0|[1-9]\\d*)(\\.\\d+)?([eE][-+]?\\d+)?$");

    private static Object scalar(Param param, String type, String value) {
        return switch (type == null ? "string" : type) {
            case "integer" -> {
                java.math.BigInteger whole = INTEGER.matcher(value).matches() ? new java.math.BigInteger(value) : null;
                // A page beyond the last one is empty, however large its number.
                if (whole == null || whole.abs().compareTo(LARGEST) > 0 && !(param.name().equals("page") && whole.signum() > 0)) {
                    throw new Refused(param.name(), param.name() + " must be an integer");
                }
                yield whole.min(LARGEST).longValue();
            }
            case "number" -> {
                if (!NUMBER.matcher(value).matches() || Double.isInfinite(Double.parseDouble(value))) {
                    throw new Refused(param.name(), param.name() + " must be a number");
                }
                // -0 reads as 0.
                yield Double.parseDouble(value) + 0.0;
            }
            case "boolean" -> switch (value) {
                case "true" -> true;
                case "false" -> false;
                default -> throw new Refused(param.name(), param.name() + " must be true or false");
            };
            default -> {
                if (param.format() == null) {
                    yield Text.nfc(value);
                }
                String day = Values.isDay(value) ? value : null;
                String time = param.format().equals("date") ? day : Values.inUtc(value);
                if (time == null) {
                    throw new Refused(param.name(), param.name() + " must be a " + param.format());
                }
                yield time;
            }
        };
    }

    private static void check(Param param, Object value) {
        if (value instanceof Number number) {
            if (param.minimum() != null && number.doubleValue() < param.minimum()) {
                throw new Refused(param.name(), param.name() + " must be at least " + plain(param.minimum()));
            }
            if (param.maximum() != null && number.doubleValue() > param.maximum()) {
                throw new Refused(param.name(), param.name() + " must be at most " + plain(param.maximum()));
            }
        }
        if (value instanceof String text && param.maxLength() != null && Text.length(text) > param.maxLength()) {
            throw new Refused(param.name(), param.name() + " must be at most " + param.maxLength() + " characters");
        }
        if (param.enumValues() != null && param.enumValues().stream().noneMatch(e -> Dyn.truthy(Dyn.eq(e, value)))) {
            List<String> names = param.enumValues().stream().map(QueryEngine::plain).toList();
            throw new Refused(param.name(), param.name() + " must be one of: " + String.join(" | ", names));
        }
    }

    /** A number as the family prints it in a message: {@code 50}, not {@code 50.0}. */
    private static String plain(Object value) {
        if (value instanceof Number number && number.doubleValue() == Math.rint(number.doubleValue())) {
            return String.valueOf(number.longValue());
        }
        return String.valueOf(value);
    }

    private static double[] near(Spec spec, Map<String, Object> params) {
        Object sort = params.get("sort");
        boolean byDistance = sort != null && spec.sorts().getOrDefault(String.valueOf(sort), List.of()).stream()
                .anyMatch(key -> key.kind() == Kind.DISTANCE);
        Object raw = params.get("near");
        if (raw == null) {
            if (byDistance) {
                throw new Refused("near", "sort by distance needs near");
            }
            return null;
        }
        java.util.regex.Matcher point = POINT.matcher(String.valueOf(raw));
        if (!point.matches()) {
            throw new Refused("near", "near must be a point <lat>,<lng>");
        }
        double lat = Double.parseDouble(point.group(1));
        double lng = Double.parseDouble(point.group(2));
        if (lat < -90 || lat > 90 || lng < -180 || lng > 180) {
            throw new Refused("near", "near must lie within latitude -90 to 90 and longitude -180 to 180");
        }
        return new double[] {lat, lng};
    }

    private static Result refusal(Spec spec, Refused refused) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("errorCode", refused.errorCode);
        details.put("query", spec.name());
        details.put("parameter", refused.parameter);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "INVALID_INPUT");
        body.put("message", refused.getMessage());
        body.put("details", details);
        return new Result(400, body);
    }

    // ---- filters -----------------------------------------------------------

    /** Every applied constraint holds; {@code ignoredField} drops the constraints naming that row field. */
    private static boolean matches(Spec spec, Map<String, Object> row, Map<String, Object> params, String ignoredField) {
        for (Constraint constraint : spec.constraints()) {
            if (!params.keySet().containsAll(constraint.parameters())) {
                continue;
            }
            if (ignoredField != null && constraint.rowFields().contains(ignoredField)) {
                continue;
            }
            if (!constraint.rule().test(row, params)) {
                return false;
            }
        }
        return true;
    }

    private static final Scored MISS = new Scored(0, List.of(), null);

    /** The score of a row, computed once per answer; null when the row is not a hit. */
    private static Scored score(Matcher matcher, Candidate candidate, Map<Map<String, Object>, Scored> scores) {
        if (matcher == null) {
            return Scored.NONE;
        }
        Scored score = scores.computeIfAbsent(candidate.row(), r -> {
            Scored computed = matcher.score(candidate);
            return computed == null ? MISS : computed;
        });
        return score == MISS ? null : score;
    }

    /**
     * What the store may leave out: per query word the stored words it matches, and every applied
     * constraint with a store-side form. A facet ignores its own filter, so constraints on a facet
     * field stay in the app. Null when no row can match.
     */
    private static List<List<Term>> narrowing(Spec spec, Map<String, Object> params, Matcher matcher) {
        List<List<Term>> filter = new ArrayList<>();
        if (matcher != null && matcher.active) {
            for (QueryWord word : matcher.words) {
                List<Object> stored = new ArrayList<>();
                for (String candidate : matcher.vocabulary) {
                    if (matcher.factors.kind(word.word(), candidate) > 0) {
                        stored.add(candidate);
                        matcher.keep.add(candidate);
                    }
                }
                if (stored.isEmpty()) {
                    return null;
                }
                List<Term> anyField = new ArrayList<>();
                for (SearchField field : spec.search().fields()) {
                    anyField.add(new Term(WORDS + "." + field.name(), stored));
                    if (spec.search().secondSpelling()) {
                        anyField.add(new Term(SECOND + "." + field.name(), stored));
                    }
                }
                filter.add(anyField);
            }
            if (matcher.words.isEmpty()) {
                return null;
            }
        }
        for (Constraint constraint : spec.constraints()) {
            Narrow narrow = constraint.narrow();
            if (narrow == null || !params.keySet().containsAll(constraint.parameters())
                    || spec.facets().stream().anyMatch(constraint.rowFields()::contains)) {
                continue;
            }
            Object value = params.get(narrow.parameter());
            List<Object> values = narrow.list() && value instanceof List<?> items ? new ArrayList<>(items) : List.of(value);
            filter.add(List.of(new Term(narrow.field(), values)));
        }
        return filter;
    }

    /** The words of one field of a row: the first spelling, and the second where the index keeps it. */
    public static Map<String, List<String>> words(Search search, String field, Map<String, Object> row) {
        Stored stored = new Matcher(search).stored(row, field);
        Map<String, List<String>> out = new LinkedHashMap<>();
        out.put(WORDS, List.copyOf(new LinkedHashSet<>(stored.words())));
        if (search.secondSpelling()) {
            out.put(SECOND, List.copyOf(new LinkedHashSet<>(stored.second())));
        }
        return out;
    }

    /** The row fields whose words make the vocabulary: the first spelling of each search field, the second where kept. */
    public static List<String> wordPaths(Search search) {
        List<String> out = new ArrayList<>();
        for (SearchField field : search.fields()) {
            out.add(WORDS + "." + field.name());
            if (search.secondSpelling()) {
                out.add(SECOND + "." + field.name());
            }
        }
        return out;
    }

    /** The search fields, then the prefix-cut fields that are not search fields. */
    public static List<String> indexedFields(Search search) {
        Set<String> fields = new LinkedHashSet<>();
        search.fields().forEach(field -> fields.add(field.name()));
        fields.addAll(search.prefixCutFields());
        return new ArrayList<>(fields);
    }

    /** Facets count the candidates; each row is scored at most once across the whole answer. */
    private static Map<String, Object> facets(Spec spec, List<Candidate> rows, Map<String, Object> params,
            Matcher matcher, Map<Map<String, Object>, Scored> scores) {
        Map<String, Object> facets = new LinkedHashMap<>();
        for (String field : spec.facets()) {
            Map<String, Long> counts = new HashMap<>();
            for (Candidate candidate : rows) {
                Map<String, Object> row = candidate.row();
                if (!matches(spec, row, params, field) || score(matcher, candidate, scores) == null) {
                    continue;
                }
                // 0009 E4: a facet value is a string, alone or in a list; anything else a row holds there is not counted.
                Object value = row.get(field);
                Set<String> distinct = new LinkedHashSet<>();
                for (Object item : value instanceof List<?> list ? list : java.util.Collections.singletonList(value)) {
                    if (item instanceof String text) {
                        distinct.add(text);
                    }
                }
                distinct.forEach(item -> counts.merge(item, 1L, Long::sum));
            }
            List<Map.Entry<String, Long>> entries = new ArrayList<>(counts.entrySet());
            entries.sort((a, b) -> a.getValue().equals(b.getValue())
                    ? Text.compareBytes(a.getKey(), b.getKey())
                    : Long.compare(b.getValue(), a.getValue()));
            List<Object> out = new ArrayList<>();
            for (Map.Entry<String, Long> entry : entries) {
                Map<String, Object> bucket = new LinkedHashMap<>();
                bucket.put("value", entry.getKey());
                bucket.put("count", entry.getValue());
                out.add(bucket);
            }
            facets.put(field, out);
        }
        return facets;
    }

    // ---- order -------------------------------------------------------------

    private static final Comparator<Long> NEAREST = Comparator.nullsLast(Comparator.naturalOrder());

    /** Whole meters from the point of the request, or null for a row that lacks its own. */
    private static Long distance(double[] near, Object lat, Object lng) {
        return lat instanceof Number && lng instanceof Number ? Text.distanceM(near[0], near[1], number(lat), number(lng)) : null;
    }

    private static Comparator<Candidate> comparator(List<SortKey> order, Map<Map<String, Object>, Scored> scored,
            Map<String, Map<Map<String, Object>, String[]>> textKeys) {
        return (leftHit, rightHit) -> {
            Map<String, Object> left = leftHit.row();
            Map<String, Object> right = rightHit.row();
            for (SortKey key : order) {
                int comparison = switch (key.kind()) {
                    case RELEVANCE -> Double.compare(scored.get(right).score(), scored.get(left).score());
                    case DISTANCE -> NEAREST.compare(scored.get(left).distance(), scored.get(right).distance());
                    case NUMBER -> Double.compare(number(left.get(key.field())), number(right.get(key.field())));
                    case TEXT -> compareText(textKeys.get(key.field()).get(left), textKeys.get(key.field()).get(right));
                    case BYTES -> Text.compareBytes(string(left.get(key.field())), string(right.get(key.field())));
                };
                if (key.descending()) {
                    comparison = -comparison;
                }
                if (comparison != 0) {
                    return comparison;
                }
            }
            return 0;
        };
    }

    /** {@link Text#compareText} on copies made once: the sort copy first, the NFC form on a tie. */
    private static int compareText(String[] left, String[] right) {
        int bySortCopy = Text.compareBytes(left[0], right[0]);
        return bySortCopy != 0 ? bySortCopy : Text.compareBytes(left[1], right[1]);
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static double number(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0;
    }

    // ---- word search -------------------------------------------------------

    private record Scored(double score, List<String> matchedIn, Long distance) {
        static final Scored NONE = new Scored(0, List.of(), null);

        Scored withDistance(Long meters) {
            return new Scored(score, matchedIn, meters);
        }
    }

    /** One row's stored words per search field: first spellings and second spellings. */
    private record Stored(List<String> words, List<String> second) {}

    /** Word factors kept per search across answers; a search's memo is cleared whole when it holds this many. */
    public static final int FACTOR_LIMIT = 200_000;
    // By identity: a search is one constant of the app, its value is never looked at.
    private static final Map<Search, Factors> FACTORS = java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    static Factors factors(Search search) {
        return FACTORS.computeIfAbsent(search, Factors::new);
    }

    /** Per query word and stored word how well they match, kept across the answers of one search. */
    static final class Factors {
        private final Search search;
        private final Map<String, Map<String, Double>> pairs = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.concurrent.atomic.AtomicInteger held = new java.util.concurrent.atomic.AtomicInteger();

        private Factors(Search search) {
            this.search = search;
        }

        int size() {
            return held.get();
        }

        Map<String, Double> of(String word) {
            return pairs.getOrDefault(word, Map.of());
        }

        double factor(Map<String, Double> known, String word, String stored) {
            Double hit = known.get(stored);
            return hit == null ? measure(word, stored) : hit;
        }

        private double measure(String word, String stored) {
            Map<String, Double> known = of(word);
            Double hit = known.get(stored);
            if (hit != null) {
                return hit;
            }
            if (held.get() >= FACTOR_LIMIT) {
                pairs.clear();
                held.set(0);
            }
            double measured = kind(word, stored);
            if (pairs.computeIfAbsent(word, none -> new java.util.concurrent.ConcurrentHashMap<>()).put(stored, measured) == null) {
                held.incrementAndGet();
            }
            return measured;
        }

        /** Exact 1, prefix 1/2, typo 1/4, no match 0. */
        private double kind(String word, String stored) {
            if (word.equals(stored) || search.synonyms().getOrDefault(word, Set.of()).contains(stored)) {
                return 1;
            }
            int length = Text.length(word);
            if (search.prefixMin() > 0 && length >= search.prefixMin() && stored.startsWith(word)) {
                return 0.5;
            }
            int typos = search.twoTypos() > 0 && length >= search.twoTypos()
                    ? 2
                    : search.oneTypo() > 0 && length >= search.oneTypo() ? 1 : 0;
            // The distance is at least the length difference, so the cheap check goes first.
            if (typos > 0 && Math.abs(length - Text.length(stored)) <= typos && Text.osaDistance(word, stored) <= typos) {
                return 0.25;
            }
            return 0;
        }
    }

    /** Runs independent reads of one request at once and returns their answers in order. */
    static <T> List<T> atOnce(List<java.util.concurrent.Callable<T>> reads) {
        if (reads.size() < 2) {
            List<T> out = new ArrayList<>();
            for (java.util.concurrent.Callable<T> read : reads) {
                out.add(call(read));
            }
            return out;
        }
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<T>> running = new ArrayList<>();
            for (java.util.concurrent.Callable<T> read : reads) {
                running.add(executor.submit(read));
            }
            List<T> out = new ArrayList<>();
            for (java.util.concurrent.Future<T> answer : running) {
                try {
                    out.add(answer.get());
                } catch (java.util.concurrent.ExecutionException failed) {
                    if (failed.getCause() instanceof RuntimeException runtime) {
                        throw runtime;
                    }
                    throw new IllegalStateException(failed.getCause());
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while reading", stopped);
                }
            }
            return out;
        }
    }

    private static <T> T call(java.util.concurrent.Callable<T> read) {
        try {
            return read.call();
        } catch (RuntimeException failed) {
            throw failed;
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** A query word as it is matched: possibly the rest after a verb prefix, at half weight. */
    private record QueryWord(String word, double factor) {}

    private static final class Matcher {
        private final Search search;
        private final List<QueryWord> words = new ArrayList<>();
        private final boolean active;
        /** Every stored word of the search fields, first and second spellings, across all rows. */
        private final Set<String> vocabulary = new LinkedHashSet<>();
        /** The stored words some query word earns points on; a row's other words cannot change its score. */
        private final Set<String> keep = new LinkedHashSet<>();
        private final Factors factors;

        Matcher(Search search) {
            this.search = search;
            this.active = false;
            this.factors = factors(search);
        }

        Matcher(Search search, Store store, String q) {
            this.search = search;
            this.factors = factors(search);
            this.active = q != null && !q.isBlank();
            if (!active) {
                return;
            }
            Set<String> unique = new LinkedHashSet<>();
            for (String word : Text.words(q)) {
                unique.add(search.stemming() ? Text.stem(word) : word);
            }
            if (unique.isEmpty()) {
                return;
            }

            // The vocabulary and the branch word lists are independent reads: all of them at once.
            List<String> vocabularyFields = wordPaths(search);
            List<java.util.concurrent.Callable<Set<String>>> reads = new ArrayList<>();
            if (store.keepsVocabulary()) {
                reads.add(store::vocabulary);
            } else {
                vocabularyFields.forEach(field -> reads.add(() -> store.distinct(field)));
            }
            int vocabularyReads = reads.size();
            for (String field : search.prefixCutFields()) {
                reads.add(() -> store.distinct(WORDS + "." + field));
            }
            List<Set<String>> lists = atOnce(reads);
            Set<String> branchWords = new LinkedHashSet<>();
            for (int i = 0; i < lists.size(); i++) {
                (i < vocabularyReads ? vocabulary : branchWords).addAll(lists.get(i));
            }
            for (String word : unique) {
                words.add(cut(word, vocabulary, branchWords));
            }
        }

        private QueryWord cut(String word, Set<String> vocabulary, Set<String> branchWords) {
            if (search.prefixCutFields().isEmpty() || vocabulary.contains(word)) {
                return new QueryWord(word, 1);
            }
            for (String prefix : VERB_PREFIXES) {
                if (word.startsWith(prefix) && branchWords.contains(word.substring(prefix.length()))) {
                    return new QueryWord(word.substring(prefix.length()), 0.5);
                }
            }
            return new QueryWord(word, 1);
        }

        boolean hasWords() {
            return active && !words.isEmpty();
        }

        /** Null when the row is not a hit. */
        Scored score(Candidate candidate) {
            if (!active) {
                return Scored.NONE;
            }
            if (words.isEmpty()) {
                return null;
            }
            Map<String, Stored> fields = new LinkedHashMap<>();
            for (SearchField field : search.fields()) {
                fields.put(field.name(), candidate.words() == null
                        ? stored(candidate.row(), field.name())
                        : new Stored(storedList(candidate.words(), WORDS, field.name()), storedList(candidate.words(), SECOND, field.name())));
            }
            double total = 0;
            Set<String> matched = new LinkedHashSet<>();
            for (QueryWord word : words) {
                double best = 0;
                for (SearchField field : search.fields()) {
                    double points = points(word, fields.get(field.name()), field.weight());
                    if (points > 0) {
                        matched.add(field.name());
                        best = Math.max(best, points);
                    }
                }
                if (best == 0) {
                    return null;
                }
                total += best;
            }
            List<String> matchedIn = new ArrayList<>();
            for (SearchField field : search.fields()) {
                if (matched.contains(field.name())) {
                    matchedIn.add(field.name());
                }
            }
            return new Scored(total, matchedIn, null);
        }

        private double points(QueryWord word, Stored stored, double weight) {
            double best = 0;
            Map<String, Double> known = factors.of(word.word());
            for (String candidate : stored.words()) {
                best = Math.max(best, factors.factor(known, word.word(), candidate) * weight);
            }
            for (String candidate : stored.second()) {
                if (candidate != null) {
                    best = Math.max(best, factors.factor(known, word.word(), candidate) * weight / 2);
                }
            }
            return best * word.factor();
        }

        private static List<String> storedList(Map<String, Object> words, String root, String field) {
            List<String> out = new ArrayList<>();
            if (words.get(root) instanceof Map<?, ?> group && group.get(field) instanceof List<?> list) {
                list.forEach(item -> out.add(item == null ? null : String.valueOf(item)));
            }
            return out;
        }

        private Stored stored(Map<String, Object> row, String field) {
            List<String> texts = new ArrayList<>();
            Object value = row.get(field);
            if (value instanceof List<?> list) {
                list.forEach(item -> texts.add(item == null ? "" : String.valueOf(item)));
            } else if (value != null) {
                texts.add(String.valueOf(value));
            }
            List<String> words = new ArrayList<>();
            List<String> second = new ArrayList<>();
            for (String text : texts) {
                for (String word : Text.words(text)) {
                    words.add(search.stemming() ? Text.stem(word) : word);
                }
                if (search.secondSpelling()) {
                    for (String alternative : Text.secondSpellings(text)) {
                        if (alternative != null) {
                            second.add(search.stemming() ? Text.stem(alternative) : alternative);
                        }
                    }
                }
            }
            return new Stored(words, second);
        }
    }
}
