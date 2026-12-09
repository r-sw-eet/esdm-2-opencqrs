package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Query;
import io.github.rsweet.esdm2opencqrs.model.ReadModel;
import io.github.rsweet.esdm2opencqrs.plan.CompiledRule;
import io.github.rsweet.esdm2opencqrs.plan.QueryPlan;
import io.github.rsweet.esdm2opencqrs.plan.QueryPlan.Kind;
import io.github.rsweet.esdm2opencqrs.plan.QueryPlan.SortKey;
import io.github.rsweet.esdm2opencqrs.plan.SearchPlan;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Emits the {@code QueryEngine.Spec} of a query that opts into proposal 0008 (and, on a search
 * index, 0009): its parameters, its constraints compiled to predicates, its sort orders and its
 * search settings. The engine itself is the emitted {@code support.QueryEngine}.
 */
final class QueryEmitter {

    private QueryEmitter() {}

    private static List<QueryPlan> plans(List<Query> queries, ReadModel readModel) {
        return queries.stream().map(query -> QueryPlan.of(query, readModel)).toList();
    }

    /** A Java expression building the spec, for a {@code static final} field. */
    static String spec(Query query, ReadModel readModel, String primaryKey, String basePackage) {
        QueryPlan plan = QueryPlan.of(query, readModel);
        List<String> constraints = new ArrayList<>();
        for (CompiledRule constraint : plan.constraints()) {
            FeelDyn compiler = new FeelDyn(basePackage, name -> name.equals("row") ? "(Object) row" : "p.get(" + Q.string(name) + ")");
            Set<String> names = new LinkedHashSet<>(FeelDyn.freeNames(constraint.node()));
            names.remove("row");
            Narrow narrow = narrow(constraint.node(), query, readModel);
            constraints.add("new QueryEngine.Constraint(" + Q.string(constraint.name()) + ", " + stringSet(names)
                    + ", " + stringSet(FeelDyn.paths(constraint.node(), "row")) + ", (row, p) -> " + compiler.test(constraint.node()) + ", "
                    + (narrow == null ? "null" : "new QueryEngine.Narrow(" + Q.string(narrow.field()) + ", "
                            + Q.string(narrow.parameter()) + ", " + narrow.list() + ")") + ")");
        }
        List<String> sorts = new ArrayList<>();
        plan.sorts().forEach((value, keys) -> sorts.add("java.util.Map.entry(" + Q.string(value) + ", java.util.List.of("
                + String.join(", ", keys.stream().map(QueryEmitter::sortKey).toList()) + "))"));

        return "new QueryEngine.Spec(\n                " + Q.string(query.name()) + ",\n                "
                + query.resultIsList() + ",\n                " + Q.string(primaryKey) + ",\n                "
                + list(plan.params().stream().map(QueryEmitter::param).toList()) + ",\n                " + list(constraints) + ",\n                "
                + "QueryEngine.orderedMap(" + String.join(", ", sorts) + "),\n                " + search(readModel) + ",\n                "
                + "java.util.List.of(" + String.join(", ", plan.facets().stream().map(Q::string).toList()) + "))";
    }

    /** A constraint the store can apply: {@code field} equals the parameter, or one of its items when {@code list}. */
    record Narrow(String field, String parameter, boolean list) {}

    /**
     * The store-side form of the rule shapes {@code row.f = p}, {@code list contains(ps, row.f)},
     * {@code list contains(row.fs, p)} and {@code some x in row.fs satisfies list contains(ps, x)}.
     * Null for any other rule; the engine checks every rule in the app either way.
     */
    static Narrow narrow(FeelNode rule, Query query, ReadModel readModel) {
        Narrow narrow = switch (rule) {
            case FeelNode.Binary binary when binary.operator().equals("=") -> rowField(binary.left()) != null
                    ? narrow(binary.left(), binary.right(), false)
                    : narrow(binary.right(), binary.left(), false);
            case FeelNode.Call call when call.function().equals("list contains") -> rowField(call.arguments().getLast()) != null
                    ? narrow(call.arguments().getLast(), call.arguments().getFirst(), true)
                    : narrow(call.arguments().getFirst(), call.arguments().getLast(), false);
            case FeelNode.Quantified some when some.predicate() instanceof FeelNode.Call call ->
                    narrow(some.collection(), call.arguments().getFirst(), true);
            default -> null;
        };
        if (narrow == null) {
            return null;
        }
        Field column = readModel.columns().field(narrow.field());
        Field parameter = query.parameters().field(narrow.parameter());
        // The store compares the stored values: not an item with a list, and not a date with a date-time.
        boolean fits = narrow.list() == parameter.isCollection() && column.isCollection() == readsAsList(rule)
                && Objects.equals(single(column).format(), single(parameter).format());
        return fits ? narrow : null;
    }

    private static Narrow narrow(FeelNode field, FeelNode parameter, boolean list) {
        return rowField(field) != null && parameter instanceof FeelNode.Id id ? new Narrow(rowField(field), id.name(), list) : null;
    }

    private static Field single(Field field) {
        return field.element() == null ? field : field.element();
    }

    /** True for the shapes that read the row field as a list: {@code list contains(row.fs, p)} and {@code some x in row.fs}. */
    private static boolean readsAsList(FeelNode rule) {
        return rule instanceof FeelNode.Quantified || rule instanceof FeelNode.Call call && rowField(call.arguments().getFirst()) != null;
    }

    /**
     * The columns a read model's list queries sort on in the store, with their order: every sort
     * key plus the primary key that breaks ties. Each row keeps their sort copies.
     */
    static Map<String, String> sortedColumns(List<Query> queries, ReadModel readModel, String primaryKey) {
        Map<String, String> sorted = new LinkedHashMap<>();
        if (queries.stream().noneMatch(Query::resultIsList)) {
            return sorted;
        }
        plans(queries, readModel).stream().flatMap(plan -> plan.sorts().values().stream()).flatMap(List::stream).filter(QueryEmitter::isStored)
                .forEach(key -> sorted.putIfAbsent(key.field(), key.kind().name()));
        sorted.putIfAbsent(primaryKey, Kind.BYTES.name());
        return sorted;
    }

    private static boolean isStored(SortKey key) {
        return key.kind() != Kind.RELEVANCE && key.kind() != Kind.DISTANCE;
    }

    /** The orders the store gives its lists in, each ending with the key; the same lists as {@link #sortedColumns}. */
    static List<String> storedOrders(List<Query> queries, ReadModel readModel, String primaryKey) {
        Set<String> orders = new LinkedHashSet<>();
        String tie = sortKey(new SortKey(primaryKey, false, Kind.BYTES));
        for (QueryPlan plan : plans(queries, readModel)) {
            if (plan.query().resultIsList()) {
                orders.add("List.of(" + tie + ")");
                plan.sorts().values().stream().filter(keys -> keys.stream().allMatch(QueryEmitter::isStored)).forEach(keys ->
                        orders.add("List.of(" + String.join(", ", Stream.concat(keys.stream().map(QueryEmitter::sortKey), Stream.of(tie)).toList()) + ")"));
            }
        }
        return new ArrayList<>(orders);
    }

    private static String sortKey(SortKey key) {
        return "new QueryEngine.SortKey(" + Q.string(key.field()) + ", " + key.descending() + ", QueryEngine.Kind." + key.kind() + ")";
    }

    private static String rowField(FeelNode node) {
        return node instanceof FeelNode.Path path && path.target() instanceof FeelNode.Id id && id.name().equals("row") ? path.property() : null;
    }

    /** The row fields the store filters a read model's queries on, in query order. */
    static List<String> narrowedFields(List<Query> queries, ReadModel readModel, String primaryKey) {
        Set<String> fields = new LinkedHashSet<>();
        for (QueryPlan plan : plans(queries, readModel)) {
            for (CompiledRule constraint : plan.constraints()) {
                Narrow narrow = narrow(constraint.node(), plan.query(), readModel);
                // A constraint on a facet field stays in the app, so its field needs no index.
                if (narrow != null && plan.facets().stream().noneMatch(FeelDyn.paths(constraint.node(), "row")::contains)) {
                    fields.add(narrow.field());
                }
            }
        }
        return new ArrayList<>(fields);
    }

    static boolean isSearchIndex(ReadModel readModel) {
        return SearchPlan.of(readModel) != null;
    }

    static String search(ReadModel readModel) {
        SearchPlan plan = SearchPlan.of(readModel);
        if (plan == null) {
            return "null";
        }
        String synonyms = plan.synonyms().entrySet().stream().map(entry -> entry.getKey() + " = " + String.join(", ", entry.getValue()))
                .collect(Collectors.joining("\n"));
        return "new QueryEngine.Search(\n                        java.util.List.of(" + String.join(", ", plan.fields().stream()
                        .map(field -> "new QueryEngine.SearchField(" + Q.string(field.name()) + ", " + field.weight() + "d)").toList()) + "),\n"
                + "                        " + plan.prefix() + ", " + (plan.typos().isEmpty() ? "0, 0" : plan.typos().getFirst() + ", " + plan.typos().getLast())
                + ", " + plan.secondSpelling() + ",\n"
                + "                        QueryEngine.synonyms(" + Q.string(synonyms) + ", " + plan.stemming() + "),\n                        "
                + plan.stemming() + ",\n                        java.util.List.of("
                + (plan.prefixFields() == null ? "" : String.join(", ", plan.prefixFields().stream().map(Q::string).toList())) + "),\n                        "
                + (plan.geo().isEmpty() ? "null, null" : Q.string(plan.geo().getFirst()) + ", " + Q.string(plan.geo().getLast())) + ")";
    }

    static String param(QueryPlan.Param param) {
        String single = param.items() == null ? param.type() : param.items();
        String given = param.defaultValue() instanceof Collection<?> values ? "(Object) " + literals(single, values) : literal(single, param.defaultValue());
        return "new QueryEngine.Param(" + Q.string(param.name()) + ", " + Q.string(param.type()) + ", "
                + (param.items() == null ? "null" : Q.string(param.items())) + ", " + param.required() + ", " + given + ", "
                + number(param.minimum()) + ", " + number(param.maximum()) + ", "
                + (param.values() == null ? "null" : literals(single, param.values())) + ", "
                + (param.maxLength() == null ? "null" : param.maxLength().intValue()) + ", "
                + (param.format() == null ? "null" : Q.string(param.format())) + ")";
    }

    private static String literals(String type, Collection<?> values) {
        return "java.util.List.of(" + String.join(", ", values.stream().map(value -> literal(type, value)).toList()) + ")";
    }

    private static String literal(String type, Object value) {
        if (value == null) {
            return "null";
        }
        return switch (type) {
            case "integer" -> "(Object) " + ((Number) value).longValue() + "L";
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
}
