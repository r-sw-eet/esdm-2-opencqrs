package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelException;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.feel.FeelType;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Query;
import io.github.rsweet.esdm2opencqrs.model.Query.NamedRule;
import io.github.rsweet.esdm2opencqrs.model.Raw;
import io.github.rsweet.esdm2opencqrs.model.ReadModel;
import io.github.rsweet.esdm2opencqrs.support.Values;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A query over its read model (proposals 0008 and 0009), resolved for code generation.
 *
 * @param constraints its FEEL selectors, or the lookup of the key by the first parameter
 * @param sorts the orders by the value of {@code sort}
 * @param search the settings of the search index, null when the read model is none
 */
public record QueryPlan(
        Query query, List<Param> params, List<CompiledRule> constraints, Map<String, List<SortKey>> sorts, SearchPlan search, List<String> facets) {

    /** A parameter with the words that are checked, which a list declares on its items; {@code items} is null for a single value. */
    public record Param(
            String name,
            String type,
            String items,
            boolean required,
            Object defaultValue,
            Number minimum,
            Number maximum,
            List<Object> values,
            Number maxLength,
            String format) {

        String single() {
            return items == null ? type : items;
        }
    }

    public enum Kind { TEXT, BYTES, NUMBER, RELEVANCE, DISTANCE }

    public record SortKey(String field, boolean descending, Kind kind) {}

    private static final List<String> RESERVED = List.of("page", "pageSize", "sort");
    private static final List<String> SEARCH_RESERVED = List.of("q", "near");
    private static final List<String> COMPARISONS = List.of("=", "!=", "<", "<=", ">", ">=");
    private static final String FACETS = "esdm-extensions.io/facets";

    /** Words that check nothing, and those that are checked, by the type of the parameter. */
    private static final Set<String> ABOUT = Set.of("type", "description", "title", "default", "examples", "$comment");

    private static final Map<String, Set<String>> CHECKED = Map.of(
            "string", Set.of("enum", "maxLength", "format"),
            "integer", Set.of("enum", "minimum", "maximum"),
            "number", Set.of("enum", "minimum", "maximum"),
            "boolean", Set.of(),
            "array", Set.of("items"));

    private static final class SelectorException extends RuntimeException {

        private static final long serialVersionUID = 1L;
        private final String code;

        SelectorException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    public static QueryPlan of(Query query, ReadModel readModel) {
        return of(query, readModel, new Findings());
    }

    public boolean needsAParameter() {
        return params.stream().anyMatch(param -> param.required() && param.defaultValue() == null);
    }

    static QueryPlan of(Query query, ReadModel readModel, Findings findings) {
        String at = ": query \"" + query.name() + "\": ";
        query.constraints().stream().filter(rule -> !rule.feel())
                .forEach(rule -> findings.warn("0008 W1" + at + "constraint \"" + rule.name() + "\" is prose, so it is not applied"));
        if (!query.resultIsList() && "array".equals(Raw.record(Raw.record(query.result().get("properties")).get("items")).get("type"))) {
            findings.warn("0008 W3" + at + "a one-row result has an array property \"items\"");
        }
        SearchPlan index = SearchPlan.of(readModel);
        SearchPlan search = index == null || index.fields().isEmpty() ? null : index;
        return new QueryPlan(
                query,
                params(query, search, at, findings),
                constraints(query, readModel, at, findings),
                sorts(query, readModel, search, at, findings),
                search,
                facets(query, readModel, search, at, findings));
    }

    // ---- parameters -----------------------------------------------------------------------------------------

    /** The parameters a request may have, with the paging ones that every list query takes. */
    private static List<Param> params(Query query, SearchPlan search, String at, Findings findings) {
        List<Param> params = new ArrayList<>();
        for (Field field : query.parameters().fields()) {
            Param param = param(field);
            judge(field, param, at, findings);
            reserved(query, field, param, search, at, findings);
            params.add(param);
        }
        if (query.resultIsList()) {
            if (!query.parameters().has("page")) {
                params.add(new Param("page", "integer", null, false, 1, 1, null, null, null, null));
            }
            if (!query.parameters().has("pageSize")) {
                params.add(new Param("pageSize", "integer", null, false, 50, 1, 200, null, null, null));
            }
        } else if (query.constraints().stream().noneMatch(NamedRule::feel) && params.size() > 1) {
            findings.warn("0008 W2" + at + "only the first parameter looks up the key");
        }
        if (search != null && !query.parameters().has("q")) {
            params.stream().map(Param::name).filter(List.of("search", "query", "text")::contains)
                    .forEach(name -> findings.warn("0009 W2" + at + "\"" + name + "\" probably means q"));
        }
        return params;
    }

    /** A parameter of the model; a default date-time is in UTC, as the parser gives a value. */
    public static Param param(Field field) {
        Map<String, Object> schema = field.element() == null ? field.schema() : field.element().schema();
        String format = Raw.stringOrNull(schema.get("format"));
        boolean moment = "date-time".equals(format);
        Object value = field.defaultValue() instanceof Collection<?> items
                ? items.stream().map(item -> moment ? inUtc(item) : item).toList()
                : moment ? inUtc(field.defaultValue()) : field.defaultValue();
        return new Param(
                field.name(),
                field.jsonType(),
                field.element() == null ? null : field.element().jsonType(),
                field.required(),
                value,
                number(schema.get("minimum")),
                number(schema.get("maximum")),
                schema.get("enum") instanceof Collection<?> values ? new ArrayList<>(values) : null,
                number(schema.get("maxLength")),
                moment || "date".equals(format) ? format : null);
    }

    private static Number number(Object value) {
        return value instanceof Number number ? number : null;
    }

    private static Object inUtc(Object value) {
        String utc = value instanceof String text ? Values.inUtc(text) : null;
        return utc == null ? value : utc;
    }

    /** 0008 E7 and E8: no word of a parameter is left unchecked at run time, and a default fits its own schema. */
    private static void judge(Field field, Param param, String at, Findings findings) {
        List<String> unchecked = new ArrayList<>(unchecked("parameter \"" + field.name() + "\"", field.schema(), false));
        if (field.element() != null) {
            unchecked.addAll(unchecked("an item of \"" + field.name() + "\"", field.element().schema(), true));
        }
        unchecked.forEach(message -> findings.error("0008 E7" + at + message));
        boolean aboveMaximum = field.name().equals("pageSize") && param.maximum() != null && field.defaultValue() instanceof Number size
                && size.doubleValue() > param.maximum().doubleValue();
        if (unchecked.isEmpty() && field.hasDefault() && !aboveMaximum && !fits(field, param)) {
            findings.error("0008 E8" + at + "the default " + Values.text(field.defaultValue()) + " of \"" + field.name() + "\" breaks its own schema");
        }
    }

    private static List<String> unchecked(String what, Map<String, Object> schema, boolean nested) {
        String type = String.valueOf(schema.get("type"));
        Set<String> words = nested && type.equals("array") ? null : CHECKED.get(type);
        if (words == null) {
            return List.of(what + " has the type \"" + type + "\", which no query string carries");
        }
        List<String> messages = new ArrayList<>();
        schema.keySet().stream().filter(word -> !ABOUT.contains(word) && !words.contains(word))
                .forEach(word -> messages.add(what + " has \"" + word + "\", which no target checks"));
        Object format = schema.get("format");
        if (format != null && !format.equals("date") && !format.equals("date-time")) {
            messages.add(what + " has the format \"" + format + "\", which no target checks");
        }
        return messages;
    }

    private static boolean fits(Field field, Param param) {
        if (field.isCollection() != field.defaultValue() instanceof Collection<?>) {
            return false;
        }
        Map<String, Object> schema = new LinkedHashMap<>(Map.of("type", param.single()));
        Map<String, Object> declared = field.element() == null ? field.schema() : field.element().schema();
        List.of("enum", "minimum", "maximum", "maxLength", "format").stream().filter(declared::containsKey)
                .forEach(word -> schema.put(word, declared.get(word)));
        List<Values.Issue> issues = new ArrayList<>();
        for (Object value : field.defaultValue() instanceof Collection<?> items ? items : java.util.Arrays.asList(field.defaultValue())) {
            Values.judge(schema, value, List.of(), issues);
        }
        return issues.isEmpty();
    }

    private static void reserved(Query query, Field field, Param param, SearchPlan search, String at, Findings findings) {
        boolean list = query.resultIsList();
        boolean text = field.jsonType().equals("string");
        String name = field.name();
        if (RESERVED.contains(name)) {
            if (!list) {
                findings.error("0008 E6" + at + "a one-row query declares the reserved \"" + name + "\"");
            }
            String type = name.equals("sort") ? "string" : "integer";
            if (!field.jsonType().equals(type)) {
                findings.error("0008 E6" + at + "\"" + name + "\" must be of type " + type);
            }
        }
        if (name.equals("pageSize")) {
            if (param.maximum() == null) {
                findings.error("0008 E4" + at + "pageSize is declared without maximum");
            } else if (param.defaultValue() instanceof Number size && size.doubleValue() > param.maximum().doubleValue()) {
                findings.error("0008 E4" + at + "the default of pageSize is above its maximum");
            }
        }
        if (SEARCH_RESERVED.contains(name) && !list) {
            findings.error("0009 E8" + at + "a one-row query declares " + name);
        }
        if (name.equals("q")) {
            if (search == null) {
                findings.error("0009 E3" + at + "q without search fields");
            }
            if (!text || param.maxLength() == null) {
                findings.error("0009 E3" + at + "q must be a string with a maxLength");
            }
        }
        if (name.equals("near")) {
            if (!text) {
                findings.error("0009 E6" + at + "near must be a string");
            }
            if (search == null || search.geo().isEmpty()) {
                findings.error("0009 E6" + at + "near without a geo-point on the read model");
            }
        }
    }

    // ---- constraints ----------------------------------------------------------------------------------------

    private static List<CompiledRule> constraints(Query query, ReadModel readModel, String at, Findings findings) {
        List<String> names = query.parameters().fields().stream().map(Field::name).toList();
        Map<String, FeelType> scope = FeelType.scope(query.parameters());
        scope.put("row", FeelType.object(FeelType.scope(readModel.columns())));
        List<CompiledRule> constraints = new ArrayList<>();
        Set<String> read = new HashSet<>();
        for (NamedRule rule : query.constraints()) {
            if (rule.feel()) {
                try {
                    FeelNode node = Feel.parse(rule.rule());
                    selector(node, names, readModel, read);
                    Feel.check(node, scope, FeelType.PREDICATE)
                            .forEach(error -> findings.error("0008 E2" + at + "constraint \"" + rule.name() + "\": " + error));
                    constraints.add(new CompiledRule(rule.name(), node));
                } catch (SelectorException unfit) {
                    findings.error(unfit.code + at + "constraint \"" + rule.name() + "\": " + unfit.getMessage());
                } catch (FeelException syntax) {
                    findings.error("0008 E1" + at + "constraint \"" + rule.name() + "\": " + syntax.getMessage());
                }
            }
        }
        if (!constraints.isEmpty()) {
            names.stream().filter(name -> !RESERVED.contains(name) && !SEARCH_RESERVED.contains(name) && !read.contains(name))
                    .forEach(name -> findings.error("0008 E5" + at + "parameter \"" + name + "\" is named by no constraint"));
        } else if (!query.resultIsList() && !names.isEmpty()) {
            // 0008, backwards compatibility: a one-row query without constraints looks up the key.
            FeelNode lookup = Feel.parse("row." + readModel.key() + " = " + names.getFirst());
            Feel.check(lookup, scope, FeelType.PREDICATE);
            return List.of(new CompiledRule("key-lookup", lookup));
        }
        return constraints;
    }

    private static String rowField(FeelNode node, ReadModel readModel) {
        if (!(node instanceof FeelNode.Path path) || !(path.target() instanceof FeelNode.Id id) || !id.name().equals("row")) {
            return null;
        }
        if (!readModel.columns().has(path.property())) {
            throw new SelectorException("0008 E2", "\"row." + path.property() + "\" is not a field of the read model");
        }
        return path.property();
    }

    private static boolean isParameter(FeelNode node, List<String> names, Set<String> read) {
        if (!(node instanceof FeelNode.Id id)) {
            return false;
        }
        if (!names.contains(id.name())) {
            throw new SelectorException("0008 E2", "\"" + id.name() + "\" is neither row nor a parameter");
        }
        read.add(id.name());
        return true;
    }

    private static boolean isLiteral(FeelNode node) {
        return node instanceof FeelNode.Str || node instanceof FeelNode.Num || node instanceof FeelNode.Bool || node instanceof FeelNode.NullLiteral;
    }

    /** Refuses what is not a selector of 0008 section 2, and collects the parameters that are read. */
    private static void selector(FeelNode node, List<String> names, ReadModel readModel, Set<String> read) {
        boolean known = switch (node) {
            case FeelNode.And and -> {
                selector(and.left(), names, readModel, read);
                selector(and.right(), names, readModel, read);
                yield true;
            }
            case FeelNode.Or or -> {
                selector(or.left(), names, readModel, read);
                selector(or.right(), names, readModel, read);
                yield true;
            }
            case FeelNode.Not not -> {
                selector(not.expression(), names, readModel, read);
                yield true;
            }
            case FeelNode.Binary binary when COMPARISONS.contains(binary.operator()) -> {
                boolean left = rowField(binary.left(), readModel) != null;
                boolean right = rowField(binary.right(), readModel) != null;
                boolean first = !left && isParameter(binary.left(), names, read);
                boolean second = !right && isParameter(binary.right(), names, read);
                // One side is a field or a parameter, and the other one is a single value for it.
                yield left ? second || isLiteral(binary.right())
                        : right ? first || isLiteral(binary.left())
                        : first && isLiteral(binary.right()) || second && isLiteral(binary.left());
            }
            case FeelNode.Call call when call.function().equals("list contains") && call.arguments().size() == 2 -> {
                FeelNode list = call.arguments().getFirst();
                FeelNode value = call.arguments().getLast();
                yield rowField(value, readModel) != null ? isParameter(list, names, read)
                        : rowField(list, readModel) != null && isParameter(value, names, read);
            }
            case FeelNode.Quantified some when !some.everyone() && rowField(some.collection(), readModel) != null
                    && some.predicate() instanceof FeelNode.Call call && call.function().equals("list contains") && call.arguments().size() == 2
                    && call.arguments().getLast().equals(new FeelNode.Id(some.variable())) -> isParameter(call.arguments().getFirst(), names, read);
            default -> false;
        };
        if (!known) {
            throw new SelectorException("0008 E1", "not a selector of 0008 section 2");
        }
    }

    // ---- orders and facets ----------------------------------------------------------------------------------

    private static Map<String, List<SortKey>> sorts(Query query, ReadModel readModel, SearchPlan search, String at, Findings findings) {
        Map<String, List<SortKey>> sorts = new LinkedHashMap<>();
        Field sort = query.parameters().field("sort");
        if (sort == null) {
            return sorts;
        }
        if (!(sort.schema().get("enum") instanceof Collection<?> values)) {
            findings.error("0008 E6" + at + "\"sort\" has no enum, so no order is defined");
            return sorts;
        }
        for (Object value : values) {
            List<SortKey> keys = new ArrayList<>();
            for (String part : String.valueOf(value).split(",", -1)) {
                boolean descending = part.startsWith("-");
                SortKey key = sortKey(descending ? part.substring(1) : part, descending, query, readModel, search,
                        at + "sort \"" + value + "\": ", findings);
                if (key != null) {
                    keys.add(key);
                }
            }
            sorts.put(String.valueOf(value), keys);
        }
        return sorts;
    }

    private static SortKey sortKey(
            String name, boolean descending, Query query, ReadModel readModel, SearchPlan search, String at, Findings findings) {
        if (name.equals("relevance") || name.equals("distance")) {
            String code = name.equals("relevance") ? "0009 E5" : "0009 E6";
            if (descending) {
                findings.error(code + at + "\"-" + name + "\" is not allowed");
            }
            if (name.equals("relevance") && !query.parameters().has("q")) {
                findings.error(code + at + "relevance without q");
            }
            if (name.equals("distance") && (search == null || search.geo().isEmpty() || !query.parameters().has("near"))) {
                findings.error(code + at + "distance needs a geo-point and near");
            }
            return new SortKey(name, false, name.equals("relevance") ? Kind.RELEVANCE : Kind.DISTANCE);
        }
        Field column = readModel.columns().field(name);
        if (column == null || !column.required()) {
            findings.error("0008 E3" + at + "\"" + name + "\" is not a required field");
            return null;
        }
        return switch (column.jsonType()) {
            case "string" -> new SortKey(name, descending, column.isTemporal() ? Kind.BYTES : Kind.TEXT);
            case "number", "integer" -> new SortKey(name, descending, Kind.NUMBER);
            case "boolean" -> new SortKey(name, descending, Kind.BYTES);
            default -> {
                findings.error("0008 E3" + at + "\"" + name + "\" has the type " + column.jsonType() + ", which has no order");
                yield null;
            }
        };
    }

    private static List<String> facets(Query query, ReadModel readModel, SearchPlan search, String at, Findings findings) {
        String raw = query.annotation(FACETS);
        if (raw == null) {
            return List.of();
        }
        if (search == null) {
            findings.error("0009 E4" + at + "facets \"" + raw + "\" on \"" + readModel.name() + "\", which is no search index");
            return List.of();
        }
        if (!query.resultIsList()) {
            findings.error("0009 E8" + at + "a one-row query carries facets");
        }
        List<String> facets = SearchPlan.split(raw);
        facets.stream().filter(facet -> !SearchPlan.isTexts(readModel.columns().field(facet)))
                .forEach(facet -> findings.error("0009 E4" + at + "facet \"" + facet + "\" is not a string or string array"));
        return facets;
    }
}
