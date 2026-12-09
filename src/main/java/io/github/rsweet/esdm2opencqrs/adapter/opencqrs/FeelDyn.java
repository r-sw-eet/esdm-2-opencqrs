package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Compiles a FEEL AST to a Java expression of type {@code Object}, evaluated by the emitted {@code support.Dyn}. Every
 * place of a model that holds FEEL compiles here, so an expression means the same in all of them.
 *
 * <p>{@code roots} turns a free name into a Java expression; it returns null for a name that is
 * not bound, which the compiler reports.
 */
public final class FeelDyn {

    private final String dyn;
    private final Function<String, String> roots;
    private int variables;

    public FeelDyn(String basePackage, Function<String, String> roots) {
        this.dyn = basePackage + ".support.Dyn.";
        this.roots = roots;
    }

    /** The expression as an {@code Object}. */
    public String value(FeelNode node) {
        variables = 0;
        return compile(node, Scope.EMPTY);
    }

    /** The expression as a Java {@code boolean}: only {@code true} is true, as FEEL says. */
    public String test(FeelNode node) {
        variables = 0;
        return dyn + "truthy(" + compile(node, Scope.EMPTY) + ")";
    }

    /** The free names an expression reads, for "skip the constraint when its parameter is absent". */
    public static Set<String> freeNames(FeelNode node) {
        Set<String> names = new LinkedHashSet<>();
        collect(node, Set.of(), names);
        return names;
    }

    /** {@code row.<field>} paths an expression reads. */
    public static Set<String> paths(FeelNode node, String root) {
        Set<String> fields = new LinkedHashSet<>();
        walk(node, n -> {
            if (n instanceof FeelNode.Path path && path.target() instanceof FeelNode.Id id && id.name().equals(root)) {
                fields.add(path.property());
            }
        });
        return fields;
    }

    /** The Java expression of each name that a quantifier or a filter binds. */
    private record Scope(Map<String, String> locals) {

        static final Scope EMPTY = new Scope(Map.of());

        Scope with(Map<String, String> more) {
            Map<String, String> inner = new HashMap<>(locals);
            inner.putAll(more);
            return new Scope(inner);
        }
    }

    private String compile(FeelNode node, Scope scope) {
        return switch (node) {
            case FeelNode.Or or -> runtime("or", or.left(), or.right(), scope);
            case FeelNode.And and -> runtime("and", and.left(), and.right(), scope);
            case FeelNode.Not not -> dyn + "not(" + compile(not.expression(), scope) + ")";
            case FeelNode.Binary binary -> binary(binary, scope);
            case FeelNode.In in -> dyn + (in.marks().time ? "inTime(" : "in(") + compile(in.expression(), scope)
                    + in.list().stream().map(item -> ", " + compile(item, scope)).collect(Collectors.joining()) + ")";
            case FeelNode.Id id -> identifier(id.name(), scope);
            case FeelNode.Path path -> dyn + "get(" + compile(path.target(), scope) + ", " + Q.string(path.property()) + ")";
            case FeelNode.Quantified quantified -> {
                String variable = "each" + (++variables);
                yield dyn + (quantified.everyone() ? "every(" : "some(") + compile(quantified.collection(), scope) + ", "
                        + variable + " -> " + compile(quantified.predicate(), scope.with(Map.of(quantified.variable(), variable))) + ")";
            }
            case FeelNode.Filter filter -> {
                if (filter.marks().names == null) {
                    throw new IllegalStateException("a filter is checked before it is compiled");
                }
                String variable = "item" + (++variables);
                Map<String, String> names = new HashMap<>();
                filter.marks().names.forEach(name -> names.put(name, dyn + "get(" + variable + ", " + Q.string(name) + ")"));
                names.put("item", variable);
                yield dyn + "filter(" + compile(filter.list(), scope) + ", " + variable + " -> "
                        + compile(filter.condition(), scope.with(names)) + ")";
            }
            case FeelNode.Str str -> "(Object) " + Q.string(str.value());
            case FeelNode.Num num -> "(Object) (" + number(num.value()) + ")";
            case FeelNode.Bool bool -> "(Object) " + bool.value();
            case FeelNode.NullLiteral ignored -> "(Object) null";
            case FeelNode.Negate negate -> dyn + "negate(" + compile(negate.expression(), scope) + ")";
            case FeelNode.Conditional conditional -> "(" + dyn + "truthy(" + compile(conditional.condition(), scope) + ") ? "
                    + compile(conditional.whenTrue(), scope) + " : " + compile(conditional.whenFalse(), scope) + ")";
            case FeelNode.Call call -> call(call, scope);
        };
    }

    private String runtime(String function, FeelNode left, FeelNode right, Scope scope) {
        return dyn + function + "(" + compile(left, scope) + ", " + compile(right, scope) + ")";
    }

    private String binary(FeelNode.Binary binary, Scope scope) {
        if (binary.right() instanceof FeelNode.Call call && call.function().equals("duration")) {
            long days = Feel.durationDays(call.arguments());
            return dyn + "shift(" + compile(binary.left(), scope) + ", " + (binary.operator().equals("-") ? -days : days) + "L)";
        }
        String time = binary.marks().time ? "Time" : "";
        return runtime(switch (binary.operator()) {
            case "=" -> "eq" + time;
            case "!=" -> "ne" + time;
            case "<" -> "lt" + time;
            case "<=" -> "le" + time;
            case ">" -> "gt" + time;
            case ">=" -> "ge" + time;
            case "+" -> "add";
            case "-" -> "subtract";
            case "*" -> "multiply";
            case "/" -> "divide";
            default -> throw new IllegalStateException("unknown operator " + binary.operator());
        }, binary.left(), binary.right(), scope);
    }

    private static final Map<String, String> FUNCTIONS = Map.of("today", "today", "now", "now", "date", "date", "count", "count",
            "sum", "sum", "list contains", "listContains", "contains", "contains", "starts with", "startsWith", "ends with", "endsWith");

    private String call(FeelNode.Call call, Scope scope) {
        String function = FUNCTIONS.get(call.function());
        if (function == null) {
            throw new IllegalStateException(call.function() + "() stands only after a date and + or -");
        }
        return dyn + function + (call.marks().time ? "Time" : "") + "(" + call.arguments().stream().map(argument -> compile(argument, scope)).collect(Collectors.joining(", "))
                + ")";
    }

    private String identifier(String name, Scope scope) {
        String bound = scope.locals().get(name);
        if (bound != null) {
            return bound;
        }
        String outer = roots.apply(name);
        if (outer == null) {
            throw new IllegalStateException("unbound name \"" + name + "\"");
        }
        return outer;
    }

    private static String number(double value) {
        return value == Math.rint(value) && Math.abs(value) < 9.0e15
                ? (long) value + "L"
                : value + "d";
    }

    private static void collect(FeelNode node, Set<String> bound, Set<String> names) {
        switch (node) {
            case FeelNode.Id id -> {
                if (!bound.contains(id.name())) {
                    names.add(id.name());
                }
            }
            case FeelNode.Quantified quantified -> {
                collect(quantified.collection(), bound, names);
                Set<String> inner = new LinkedHashSet<>(bound);
                inner.add(quantified.variable());
                collect(quantified.predicate(), inner, names);
            }
            case FeelNode.Filter filter -> {
                collect(filter.list(), bound, names);
                Set<String> inner = new LinkedHashSet<>(bound);
                inner.add("item");
                if (filter.marks().names != null) {
                    inner.addAll(filter.marks().names);
                }
                collect(filter.condition(), inner, names);
            }
            default -> node.children().forEach(child -> collect(child, bound, names));
        }
    }

    private static void walk(FeelNode node, java.util.function.Consumer<FeelNode> visitor) {
        visitor.accept(node);
        node.children().forEach(child -> walk(child, visitor));
    }
}
