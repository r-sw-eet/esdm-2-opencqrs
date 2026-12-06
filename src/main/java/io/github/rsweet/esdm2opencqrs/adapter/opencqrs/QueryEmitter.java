package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Query;
import io.github.rsweet.esdm2opencqrs.model.Raw;
import io.github.rsweet.esdm2opencqrs.model.ReadModel;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Emits the {@code QueryEngine.Spec} of a query that opts into proposal 0008 (and, on a search
 * index, 0009): its parameters, its constraints compiled to predicates, its sort orders and its
 * search settings. The engine itself is the emitted {@code support.QueryEngine}.
 */
final class QueryEmitter {

    static final String SEARCH_FIELDS = "esdm-extensions.io/search-fields";
    static final String GEO_POINT = "esdm-extensions.io/geo-point";
    static final String FACETS = "esdm-extensions.io/facets";

    private QueryEmitter() {}

    /** The parameters a request may carry, the implicit paging ones of a list query included. */
    static List<Map<String, Object>> parameters(Query query) {
        Map<String, Object> properties = Raw.record(query.rawParameters().get("properties"));
        List<Object> required = Raw.list(query.rawParameters().get("required"));
        List<Map<String, Object>> out = new ArrayList<>();
        properties.forEach((name, raw) -> {
            Map<String, Object> definition = new LinkedHashMap<>(Raw.record(raw));
            definition.put("name", name);
            definition.put("required", required.contains(name));
            out.add(definition);
        });
        if (query.resultIsList()) {
            if (!properties.containsKey("page")) {
                out.add(implicit("page", 1L, null));
            }
            if (!properties.containsKey("pageSize")) {
                out.add(implicit("pageSize", 50L, 200L));
            }
        }
        return out;
    }

    private static Map<String, Object> implicit(String name, long defaultValue, Long maximum) {
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("type", "integer");
        definition.put("minimum", 1L);
        if (maximum != null) {
            definition.put("maximum", maximum);
        }
        definition.put("default", defaultValue);
        definition.put("name", name);
        definition.put("required", false);
        return definition;
    }

    /** A Java expression building the spec, for a {@code static final} field. */
    static String spec(Query query, ReadModel readModel, String primaryKey, String basePackage) {
        String engine = "QueryEngine.";
        List<String> params = new ArrayList<>();
        List<String> declared = new ArrayList<>();
        for (Map<String, Object> definition : parameters(query)) {
            declared.add(String.valueOf(definition.get("name")));
            params.add(param(definition));
        }

        List<String> constraints = new ArrayList<>();
        for (Query.NamedRule constraint : constraints(query, primaryKey)) {
            FeelNode rule = Feel.parse(constraint.rule());
            FeelDyn compiler = new FeelDyn(basePackage, name -> name.equals("row")
                    ? "(Object) row"
                    : declared.contains(name) ? "p.get(" + Q.string(name) + ")" : null);
            Set<String> names = new java.util.LinkedHashSet<>(FeelDyn.freeNames(rule));
            names.remove("row");
            Narrow narrow = narrow(rule, query, readModel);
            constraints.add("new " + engine + "Constraint(" + Q.string(constraint.name()) + ", " + stringSet(names)
                    + ", " + stringSet(FeelDyn.paths(rule, "row")) + ", (row, p) -> " + compiler.test(rule) + ", "
                    + (narrow == null ? "null" : "new " + engine + "Narrow(" + Q.string(narrow.field()) + ", "
                            + Q.string(narrow.parameter()) + ", " + narrow.list() + ")") + ")");
        }

        List<String> sorts = new ArrayList<>();
        Map<String, Object> sortParameter =
                Raw.record(Raw.record(query.rawParameters().get("properties")).get("sort"));
        for (Object value : Raw.list(sortParameter.get("enum"))) {
            List<String> keys = new ArrayList<>();
            for (String part : String.valueOf(value).split(",")) {
                String field = part.trim();
                boolean descending = field.startsWith("-");
                if (descending) {
                    field = field.substring(1);
                }
                keys.add("new " + engine + "SortKey(" + Q.string(field) + ", " + descending + ", " + engine + "Kind."
                        + kind(field, readModel) + ")");
            }
            sorts.add("java.util.Map.entry(" + Q.string(String.valueOf(value)) + ", java.util.List.of("
                    + String.join(", ", keys) + "))");
        }

        return "new " + engine + "Spec(\n                " + Q.string(query.name()) + ",\n                "
                + query.resultIsList() + ",\n                " + Q.string(primaryKey) + ",\n                "
                + list(params) + ",\n                " + list(constraints) + ",\n                "
                + engine + "orderedMap(" + String.join(", ", sorts) + "),\n                " + search(readModel) + ",\n                "
                + "java.util.List.of(" + String.join(", ", facets(query).stream().map(Q::string).toList()) + "))";
    }

    /**
     * 0008 backwards compatibility: a one-row query with one parameter and no constraints is a key
     * lookup; a query without the annotation applies none of its prose constraints (W1).
     */
    static List<Query.NamedRule> constraints(Query query, String primaryKey) {
        boolean keyLookup = !query.resultIsList() && query.constraints().isEmpty()
                && query.parameters().fields().size() == 1 && primaryKey != null;
        if (keyLookup) {
            String parameter = query.parameters().fields().get(0).name();
            return List.of(new Query.NamedRule("key-lookup", "row." + primaryKey + " = " + parameter));
        }
        return query.isParameterized() ? query.constraints() : List.of();
    }

    /** A constraint the store can apply: {@code field} equals the parameter, or one of its items when {@code list}. */
    record Narrow(String field, String parameter, boolean list) {}

    /**
     * The store-side form of the rule shapes {@code row.f = p}, {@code list contains(ps, row.f)},
     * {@code list contains(row.fs, p)} and {@code some x in row.fs satisfies list contains(ps, x)}.
     * Null for any other rule; the engine checks every rule in the app either way.
     */
    static Narrow narrow(FeelNode rule, Query query, ReadModel readModel) {
        Map<String, String> types = new LinkedHashMap<>();
        for (Map<String, Object> definition : parameters(query)) {
            types.put(String.valueOf(definition.get("name")), Raw.string(definition.get("type"), "string"));
        }
        Narrow narrow = switch (rule) {
            case FeelNode.Binary binary when binary.operator().equals("=") -> {
                String field = rowField(binary.left(), readModel);
                String parameter = parameter(binary.right(), types);
                if (field == null || parameter == null) {
                    field = rowField(binary.right(), readModel);
                    parameter = parameter(binary.left(), types);
                }
                yield field == null || parameter == null ? null : new Narrow(field, parameter, false);
            }
            case FeelNode.Call call when call.function().equals("list contains") && call.arguments().size() == 2 -> {
                String field = rowField(call.arguments().get(1), readModel);
                String parameter = parameter(call.arguments().get(0), types);
                if (field != null && parameter != null && types.get(parameter).equals("array")) {
                    yield new Narrow(field, parameter, true);
                }
                field = rowField(call.arguments().get(0), readModel);
                parameter = parameter(call.arguments().get(1), types);
                yield field == null || parameter == null || types.get(parameter).equals("array")
                        ? null
                        : new Narrow(field, parameter, false);
            }
            case FeelNode.Quantified some when !some.everyone()
                    && some.predicate() instanceof FeelNode.Call call
                    && call.function().equals("list contains") && call.arguments().size() == 2
                    && call.arguments().get(1) instanceof FeelNode.Id item && item.name().equals(some.variable()) -> {
                String field = rowField(some.collection(), readModel);
                String parameter = parameter(call.arguments().get(0), types);
                yield field == null || parameter == null || !types.get(parameter).equals("array")
                        ? null
                        : new Narrow(field, parameter, true);
            }
            default -> null;
        };
        if (narrow != null && !narrow.list() && types.get(narrow.parameter()).equals("array")) {
            return null;
        }
        // The store matches a list field by its items: exact only where the rule reads the field as a list.
        if (narrow != null && readModel.columns().field(narrow.field()).isCollection() != readsAsList(rule)) {
            return null;
        }
        return narrow;
    }

    /** True for the shapes that read the row field as a list: {@code list contains(row.fs, p)} and {@code some x in row.fs}. */
    private static boolean readsAsList(FeelNode rule) {
        return switch (rule) {
            case FeelNode.Call call -> call.arguments().get(0) instanceof FeelNode.Path path
                    && path.target() instanceof FeelNode.Id id && id.name().equals("row");
            case FeelNode.Quantified ignored -> true;
            default -> false;
        };
    }

    /**
     * The columns a read model's list queries sort on in the store, with their order: every sort
     * key plus the primary key that breaks ties. Each row keeps their sort copies.
     */
    static Map<String, String> sortedColumns(List<Query> queries, ReadModel readModel, String primaryKey) {
        Map<String, String> sorted = new LinkedHashMap<>();
        if (queries.stream().noneMatch(Query::resultIsList) || primaryKey == null) {
            return sorted;
        }
        for (Query query : queries) {
            if (!query.resultIsList()) {
                continue;
            }
            Map<String, Object> sortParameter = Raw.record(Raw.record(query.rawParameters().get("properties")).get("sort"));
            for (Object value : Raw.list(sortParameter.get("enum"))) {
                for (String part : String.valueOf(value).split(",")) {
                    String field = part.trim().replaceFirst("^-", "");
                    String kind = kind(field, readModel);
                    if (!kind.equals("RELEVANCE") && !kind.equals("DISTANCE")) {
                        sorted.putIfAbsent(field, kind);
                    }
                }
            }
        }
        sorted.putIfAbsent(primaryKey, "BYTES");
        return sorted;
    }

    private static String rowField(FeelNode node, ReadModel readModel) {
        return node instanceof FeelNode.Path path && path.target() instanceof FeelNode.Id id && id.name().equals("row")
                && readModel.columns().field(path.property()) != null
                ? path.property()
                : null;
    }

    private static String parameter(FeelNode node, Map<String, String> types) {
        return node instanceof FeelNode.Id id && types.containsKey(id.name()) && !id.name().equals("row") ? id.name() : null;
    }

    /** The row fields the store filters a read model's queries on, in query order. */
    static List<String> narrowedFields(List<Query> queries, ReadModel readModel, String primaryKey) {
        Set<String> fields = new java.util.LinkedHashSet<>();
        for (Query query : queries) {
            for (Query.NamedRule constraint : constraints(query, primaryKey)) {
                FeelNode rule = Feel.parse(constraint.rule());
                Narrow narrow = narrow(rule, query, readModel);
                // A constraint on a facet field stays in the app, so its field needs no index.
                if (narrow != null && facets(query).stream().noneMatch(FeelDyn.paths(rule, "row")::contains)) {
                    fields.add(narrow.field());
                }
            }
        }
        return new ArrayList<>(fields);
    }

    static boolean isSearchIndex(ReadModel readModel) {
        return readModel.annotation(SEARCH_FIELDS) != null || readModel.annotation(GEO_POINT) != null;
    }

    static List<String> facets(Query query) {
        return split(query.annotation(FACETS));
    }

    static boolean declaresSort(Query query) {
        return Raw.record(query.rawParameters().get("properties")).containsKey("sort");
    }

    private static String kind(String field, ReadModel readModel) {
        if (field.equals("relevance")) {
            return "RELEVANCE";
        }
        if (field.equals("distance")) {
            return "DISTANCE";
        }
        Field column = readModel.columns().field(field);
        if (column == null) {
            throw new IllegalStateException("sort field \"" + field + "\" is not a column of " + readModel.name());
        }
        return switch (column.jsonType()) {
            case "number", "integer" -> "NUMBER";
            case "string" -> column.isTemporal() ? "BYTES" : "TEXT";
            default -> "BYTES";
        };
    }

    static String search(ReadModel readModel) {
        String fields = readModel.annotation(SEARCH_FIELDS);
        String geo = readModel.annotation(GEO_POINT);
        if (fields == null && geo == null) {
            return "null";
        }
        List<String> searchFields = new ArrayList<>();
        for (String entry : split(fields)) {
            String[] parts = entry.split("\\^");
            searchFields.add("new QueryEngine.SearchField(" + Q.string(parts[0].trim()) + ", "
                    + (parts.length > 1 ? Double.parseDouble(parts[1].trim()) : 1.0) + "d)");
        }

        String prefix = setting(readModel, "search-prefix", "3");
        String typos = setting(readModel, "search-typos", "5, 9");
        int oneTypo = 0;
        int twoTypos = 0;
        if (!typos.equals("off")) {
            String[] limits = typos.split(",");
            oneTypo = Integer.parseInt(limits[0].trim());
            twoTypos = Integer.parseInt(limits[1].trim());
        }
        boolean stemming = setting(readModel, "search-stemming", "off").equals("light");
        String prefixes = setting(readModel, "search-prefixes", "");
        List<String> cutFields = new ArrayList<>();
        if (prefixes.startsWith("branches")) {
            int colon = prefixes.indexOf(':');
            cutFields.addAll(colon < 0 ? List.of("branchTitles") : split(prefixes.substring(colon + 1)));
        }
        List<String> point = split(geo);

        return "new QueryEngine.Search(\n                        java.util.List.of(" + String.join(", ", searchFields) + "),\n"
                + "                        " + (prefix.equals("off") ? 0 : Integer.parseInt(prefix.trim())) + ", "
                + oneTypo + ", " + twoTypos + ", "
                + !setting(readModel, "search-second-spelling", "on").equals("off") + ",\n"
                + "                        QueryEngine.synonyms(" + Q.string(setting(readModel, "search-synonyms", "")) + ", "
                + stemming + "),\n                        " + stemming + ",\n                        java.util.List.of("
                + String.join(", ", cutFields.stream().map(Q::string).toList()) + "),\n                        "
                + (point.size() == 2 ? Q.string(point.get(0)) + ", " + Q.string(point.get(1)) : "null, null") + ")";
    }

    private static String setting(ReadModel readModel, String name, String fallback) {
        String value = readModel.annotation("esdm-extensions.io/" + name);
        return value == null ? fallback : value.trim();
    }

    private static String param(Map<String, Object> definition) {
        String type = Raw.string(definition.get("type"), "string");
        String itemType = type.equals("array")
                ? Raw.string(Raw.record(definition.get("items")).get("type"), "string")
                : null;
        List<Object> enums = definition.containsKey("enum") ? Raw.list(definition.get("enum")) : null;
        return "new QueryEngine.Param(" + Q.string(String.valueOf(definition.get("name"))) + ", " + Q.string(type) + ", "
                + (itemType == null ? "null" : Q.string(itemType)) + ", " + definition.get("required") + ", "
                + literal(type, definition.get("default")) + ", " + number(definition.get("minimum")) + ", "
                + number(definition.get("maximum")) + ", "
                + (enums == null
                        ? "null"
                        : "java.util.List.of(" + String.join(", ", enums.stream().map(e -> literal(type, e)).toList()) + ")")
                + ", " + (definition.get("maxLength") == null ? "null" : definition.get("maxLength")) + ")";
    }

    private static String literal(String type, Object value) {
        if (value == null) {
            return "null";
        }
        return switch (type) {
            case "integer" -> "(Object) " + Long.parseLong(String.valueOf(value)) + "L";
            case "number" -> "(Object) " + Double.parseDouble(String.valueOf(value)) + "d";
            case "boolean" -> "(Object) " + Boolean.parseBoolean(String.valueOf(value));
            default -> "(Object) " + Q.string(String.valueOf(value));
        };
    }

    private static String number(Object value) {
        return value == null ? "null" : Double.parseDouble(String.valueOf(value)) + "d";
    }

    private static String stringSet(Set<String> values) {
        return "java.util.Set.of(" + String.join(", ", values.stream().map(Q::string).toList()) + ")";
    }

    private static String list(List<String> items) {
        return items.isEmpty() ? "java.util.List.of()" : "java.util.List.of(\n                        "
                + String.join(",\n                        ", items) + ")";
    }

    static List<String> split(String value) {
        List<String> out = new ArrayList<>();
        if (value == null) {
            return out;
        }
        for (String part : value.split(",")) {
            if (!part.isBlank()) {
                out.add(part.trim());
            }
        }
        return out;
    }
}
