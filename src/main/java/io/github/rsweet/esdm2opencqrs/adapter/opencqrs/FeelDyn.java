package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Compiles a FEEL AST to a Java expression over untyped values ({@code Map}, {@code List},
 * {@code String}, {@code Number}, {@code Boolean}), evaluated by the emitted {@code support.Dyn}.
 * Guards read typed records through {@link FeelJava}; query selectors (0008), boundary rules (0007),
 * process manager rules (0006) and webhook mappings (0010) read maps, so they compile here.
 *
 * <p>{@code roots} turns a free name into a Java expression; it returns null for a name that is
 * not bound, which the compiler reports.
 */
public final class FeelDyn {

    private final String dyn;
    private final Function<String, String> roots;
    private int filters;

    public FeelDyn(String basePackage, Function<String, String> roots) {
        this.dyn = basePackage + ".support.Dyn.";
        this.roots = roots;
    }

    /** The expression as an {@code Object}. */
    public String value(FeelNode node) {
        filters = 0;
        return compile(node, Scope.EMPTY);
    }

    /** The expression as a Java {@code boolean}: only {@code true} is true, as FEEL says. */
    public String test(FeelNode node) {
        filters = 0;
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

    private record Scope(Set<String> locals, String item) {
        static final Scope EMPTY = new Scope(Set.of(), null);

        Scope withLocal(String name) {
            Set<String> next = new LinkedHashSet<>(locals);
            next.add(name);
            return new Scope(next, item);
        }

        Scope withItem(String variable) {
            return new Scope(locals, variable);
        }
    }

    private String compile(FeelNode node, Scope scope) {
        return switch (node) {
            case FeelNode.Or or -> "(" + bool(or.left(), scope) + " || " + bool(or.right(), scope) + ")";
            case FeelNode.And and -> "(" + bool(and.left(), scope) + " && " + bool(and.right(), scope) + ")";
            case FeelNode.Not not -> "!" + bool(not.expression(), scope);
            case FeelNode.Binary binary -> binary(binary, scope);
            case FeelNode.In in -> dyn + "in(" + compile(in.expression(), scope) + ", java.util.Arrays.asList("
                    + in.list().stream().map(item -> object(compile(item, scope))).collect(Collectors.joining(", "))
                    + "))";
            case FeelNode.Id id -> identifier(id.name(), scope);
            case FeelNode.Path path -> dyn + "get(" + compile(path.target(), scope) + ", " + Q.string(path.property()) + ")";
            case FeelNode.Quantified quantified -> {
                String variable = local(quantified.variable());
                yield "(Object) " + dyn + "list(" + compile(quantified.collection(), scope) + ").stream()."
                        + (quantified.everyone() ? "allMatch" : "anyMatch") + "(" + variable + " -> "
                        + bool(quantified.predicate(), scope.withLocal(quantified.variable())) + ")";
            }
            case FeelNode.Filter filter -> {
                String variable = "item" + (++filters);
                yield dyn + "filter(" + compile(filter.list(), scope) + ", " + variable + " -> "
                        + bool(filter.condition(), scope.withItem(variable)) + ")";
            }
            case FeelNode.Str str -> Q.string(str.value());
            case FeelNode.Num num -> "(Object) " + number(num.value());
            case FeelNode.Bool bool -> bool.value() ? "(Object) true" : "(Object) false";
            case FeelNode.NullLiteral ignored -> "(Object) null";
            case FeelNode.Negate negate -> dyn + "negate(" + compile(negate.expression(), scope) + ")";
            case FeelNode.Conditional conditional -> "(" + bool(conditional.condition(), scope) + " ? "
                    + object(compile(conditional.whenTrue(), scope)) + " : " + object(compile(conditional.whenFalse(), scope)) + ")";
            case FeelNode.Call call -> call(call, scope);
            case FeelNode.Context context -> dyn + "context(" + context.entries().entrySet().stream()
                    .map(entry -> Q.string(entry.getKey()) + ", " + object(compile(entry.getValue(), scope)))
                    .collect(Collectors.joining(", ")) + ")";
        };
    }

    // Calls of the dynamic runtime that answer Object already: a cast on them is redundant (javac -Xlint:cast).
    private static final List<String> OBJECT_CALLS =
            List.of("get(", "member(", "ordered(", "count(", "sum(", "add(", "subtract(", "multiply(", "divide(", "negate(");

    /** The compiled expression typed as Object, cast only when it is not Object already. */
    private String object(String code) {
        if (code.startsWith("(Object) ")) {
            return code;
        }
        if (code.startsWith(dyn)) {
            String call = code.substring(dyn.length());
            if (OBJECT_CALLS.stream().anyMatch(call::startsWith) && closesAtEnd(code, code.indexOf('(', dyn.length()))) {
                return code;
            }
        }
        return "(Object) " + code;
    }

    // Whether the parenthesis at `open` is closed by the last character, so the code is one call; skips string literals.
    private static boolean closesAtEnd(String code, int open) {
        int depth = 0;
        boolean quoted = false;
        for (int i = open; i < code.length(); i++) {
            char c = code.charAt(i);
            if (quoted) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    quoted = false;
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i == code.length() - 1;
            }
        }
        return false;
    }

    private String bool(FeelNode node, Scope scope) {
        return dyn + "truthy(" + compile(node, scope) + ")";
    }

    private String binary(FeelNode.Binary binary, Scope scope) {
        String left = compile(binary.left(), scope);
        String right = compile(binary.right(), scope);
        return switch (binary.operator()) {
            case "=" -> "(Object) " + dyn + "equal(" + left + ", " + right + ")";
            case "!=" -> "(Object) !" + dyn + "equal(" + left + ", " + right + ")";
            case "+" -> dyn + "add(" + left + ", " + right + ")";
            case "-" -> dyn + "subtract(" + left + ", " + right + ")";
            case "*" -> dyn + "multiply(" + left + ", " + right + ")";
            case "/" -> dyn + "divide(" + left + ", " + right + ")";
            default -> dyn + "ordered(" + Q.string(binary.operator()) + ", " + left + ", " + right + ")";
        };
    }

    private String call(FeelNode.Call call, Scope scope) {
        List<String> arguments = call.arguments().stream().map(argument -> compile(argument, scope)).toList();
        return switch (call.function()) {
            case "today" -> "(Object) java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString()";
            case "now" -> "(Object) java.time.Instant.now().toString()";
            case "date" -> arguments.get(0);
            case "count" -> dyn + "count(" + arguments.get(0) + ")";
            case "sum" -> dyn + "sum(" + arguments.get(0) + ")";
            case "list contains" -> "(Object) " + dyn + "listContains(" + arguments.get(0) + ", " + arguments.get(1) + ")";
            case "contains" -> "(Object) String.valueOf(" + arguments.get(0) + ").contains(String.valueOf(" + arguments.get(1) + "))";
            case "starts with" -> "(Object) String.valueOf(" + arguments.get(0) + ").startsWith(String.valueOf(" + arguments.get(1) + "))";
            case "ends with" -> "(Object) String.valueOf(" + arguments.get(0) + ").endsWith(String.valueOf(" + arguments.get(1) + "))";
            default -> throw new IllegalStateException("unsupported function " + call.function());
        };
    }

    private String identifier(String name, Scope scope) {
        if (scope.locals().contains(name)) {
            return local(name);
        }
        String root = roots.apply(name);
        if (scope.item() != null) {
            // Inside a list filter a bare name is a property of the current item first.
            return dyn + "member(" + scope.item() + ", " + Q.string(name) + ", " + (root == null ? "null" : root) + ")";
        }
        if (root == null) {
            throw new IllegalStateException("unbound name \"" + name + "\"");
        }
        return root;
    }

    private static String local(String name) {
        return "v_" + name;
    }

    private static String number(double value) {
        return value == Math.rint(value) && !Double.isInfinite(value)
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
            case FeelNode.Filter filter -> collect(filter.list(), bound, names);
            default -> children(node).forEach(child -> collect(child, bound, names));
        }
    }

    private static void walk(FeelNode node, java.util.function.Consumer<FeelNode> visitor) {
        visitor.accept(node);
        children(node).forEach(child -> walk(child, visitor));
    }

    static List<FeelNode> children(FeelNode node) {
        return switch (node) {
            case FeelNode.Or or -> List.of(or.left(), or.right());
            case FeelNode.And and -> List.of(and.left(), and.right());
            case FeelNode.Not not -> List.of(not.expression());
            case FeelNode.Binary binary -> List.of(binary.left(), binary.right());
            case FeelNode.In in -> {
                List<FeelNode> all = new java.util.ArrayList<>(in.list());
                all.add(0, in.expression());
                yield all;
            }
            case FeelNode.Path path -> List.of(path.target());
            case FeelNode.Quantified quantified -> List.of(quantified.collection(), quantified.predicate());
            case FeelNode.Filter filter -> List.of(filter.list(), filter.condition());
            case FeelNode.Negate negate -> List.of(negate.expression());
            case FeelNode.Conditional c -> List.of(c.condition(), c.whenTrue(), c.whenFalse());
            case FeelNode.Call call -> call.arguments();
            case FeelNode.Context context -> List.copyOf(context.entries().values());
            default -> List.of();
        };
    }
}
