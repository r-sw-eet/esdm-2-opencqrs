package io.github.rsweet.esdm2opencqrs.feel;

import static io.github.rsweet.esdm2opencqrs.feel.FeelType.ANY;
import static io.github.rsweet.esdm2opencqrs.feel.FeelType.BOOLEAN;

import io.github.rsweet.esdm2opencqrs.feel.FeelType.Is;
import io.github.rsweet.esdm2opencqrs.support.Values;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The model-aware gate of 0002: every name exists, the types fit, and the result is what the place asks for. It also marks
 * the nodes (dates compare as instants, a filter knows the properties of its items), so a check comes before a compilation.
 */
final class FeelCheck {

    private static final List<String> ARITHMETIC = List.of("+", "-", "*", "/");
    private static final List<String> ORDER = List.of("<", "<=", ">", ">=");
    private static final Pattern DURATION = Pattern.compile("P([0-9]{1,9})([DW])");
    private static final Pattern TIME_TEXT = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}T.*", Pattern.DOTALL);

    private static final Map<String, Integer> ARITY = Map.of(
            "today", 0, "now", 0, "date", 1, "duration", 1, "starts with", 2, "ends with", 2, "contains", 2,
            "count", 1, "sum", 1, "list contains", 2);

    private final List<String> errors = new ArrayList<>();

    private FeelCheck() {}

    static List<String> errors(FeelNode node, Map<String, FeelType> scope, FeelType wanted) {
        FeelCheck check = new FeelCheck();
        FeelType type = check.type(node, scope);
        if (!check.errors.isEmpty()) {
            return check.errors;
        }
        if (wanted == FeelType.PREDICATE) {
            if (type.is() != Is.BOOLEAN && type.is() != Is.ANY) {
                check.fail("the rule gives " + (type.is() == Is.NULL ? "null" : type.article()) + ", not a boolean");
            }
        } else if (wanted == FeelType.ANY_VALUE) {
            if (type.is() == Is.DURATION) {
                check.fail("a duration alone is no value");
            }
        } else {
            check.wanted(type, wanted, node);
        }
        return check.errors;
    }

    /** Whole days of a duration literal; months and years have no fixed length, so there are none here. */
    static long durationDays(List<FeelNode> arguments) {
        if (arguments.size() == 1 && arguments.getFirst() instanceof FeelNode.Str text) {
            Matcher literal = DURATION.matcher(text.value());
            if (literal.matches()) {
                return Long.parseLong(literal.group(1)) * (literal.group(2).equals("W") ? 7 : 1);
            }
        }
        throw new FeelException("duration() takes a literal of the form P<n>D or P<n>W");
    }

    private FeelType fail(String message) {
        errors.add(message);
        return ANY;
    }

    /** The text of a name or a path, else what the expression is. */
    private static String told(FeelNode node) {
        return switch (node) {
            case FeelNode.Id id -> "\"" + id.name() + "\"";
            case FeelNode.Path path -> {
                String target = told(path.target());
                yield target.endsWith("\"") ? target.substring(0, target.length() - 1) + "." + path.property() + "\"" : "\"" + path.property() + "\"";
            }
            case FeelNode.Str text -> "the text \"" + text.value() + "\"";
            case FeelNode.Num number -> plain(number.value());
            case FeelNode.Bool bool -> String.valueOf(bool.value());
            case FeelNode.Call call -> call.function() + "()";
            default -> "the expression";
        };
    }

    private static String plain(double value) {
        return value == Math.rint(value) && Math.abs(value) < 9.0e15 ? String.valueOf((long) value) : String.valueOf(value);
    }

    private static boolean isName(FeelNode node) {
        return node instanceof FeelNode.Id || node instanceof FeelNode.Path;
    }

    private static boolean isLiteralDate(FeelType type) {
        return type.is() == Is.STRING && type.literal() && Values.moment(String.valueOf(type.values().getFirst())) != null;
    }

    private static boolean isTimeText(FeelType type) {
        return type.literal() && TIME_TEXT.matcher(String.valueOf(type.values().getFirst())).matches();
    }

    private static Map<String, FeelType> with(Map<String, FeelType> scope, Map<String, FeelType> more) {
        Map<String, FeelType> inner = new LinkedHashMap<>(scope);
        inner.putAll(more);
        return inner;
    }

    private FeelType type(FeelNode node, Map<String, FeelType> scope) {
        return switch (node) {
            case FeelNode.Str text -> FeelType.text(null, List.of(text.value()), true);
            case FeelNode.Num number -> FeelType.number(number.value() == Math.rint(number.value()), List.of(number.value()), true);
            case FeelNode.Bool ignored -> BOOLEAN;
            case FeelNode.NullLiteral ignored -> FeelType.NULL;
            case FeelNode.Id id -> {
                FeelType known = scope.getOrDefault(id.name(), scope.get(FeelType.EVERY_NAME));
                yield known != null ? known : fail("unknown field \"" + id.name() + "\"");
            }
            case FeelNode.Path path -> path(path, scope);
            case FeelNode.Or or -> sides("or", or.left(), or.right(), scope);
            case FeelNode.And and -> sides("and", and.left(), and.right(), scope);
            case FeelNode.Not not -> {
                truth(not.expression(), scope, "the argument of not()");
                yield BOOLEAN;
            }
            case FeelNode.Negate negate -> {
                FeelType number = number(negate.expression(), scope);
                yield number == null ? ANY : number;
            }
            case FeelNode.Conditional conditional -> {
                truth(conditional.condition(), scope, "the condition of \"if\"");
                yield FeelType.merged(type(conditional.whenTrue(), scope), type(conditional.whenFalse(), scope));
            }
            case FeelNode.Quantified quantified -> {
                FeelType item = list(quantified.collection(), scope, quantified.everyone() ? "\"every\"" : "\"some\"");
                truth(quantified.predicate(), with(scope, Map.of(quantified.variable(), item)), "the condition after \"satisfies\"");
                yield BOOLEAN;
            }
            case FeelNode.Filter filter -> {
                FeelType item = list(filter.list(), scope, "a filter");
                Map<String, FeelType> properties = item.is() == Is.OBJECT && item.of() != null ? item.of() : Map.of();
                filter.marks().names = new LinkedHashSet<>(properties.keySet());
                truth(filter.condition(), with(with(scope, properties), Map.of("item", item)), "the condition of a filter");
                yield FeelType.list(item);
            }
            case FeelNode.In in -> {
                FeelType value = type(in.expression(), scope);
                boolean timed = value.timed();
                for (FeelNode each : in.list()) {
                    FeelType item = type(each, scope);
                    equal(in.expression(), value, each, item, "=");
                    timed |= item.timed();
                }
                in.marks().time |= timed;
                yield BOOLEAN;
            }
            case FeelNode.Call call -> call(call, scope);
            case FeelNode.Binary binary -> binary(binary, scope);
        };
    }

    private FeelType sides(String word, FeelNode left, FeelNode right, Map<String, FeelType> scope) {
        truth(left, scope, "a side of \"" + word + "\"");
        truth(right, scope, "a side of \"" + word + "\"");
        return BOOLEAN;
    }

    private void truth(FeelNode node, Map<String, FeelType> scope, String what) {
        FeelType type = type(node, scope);
        if (!type.open() && type.is() != Is.BOOLEAN) {
            fail(what + " is " + type.article() + ", not a boolean");
        }
    }

    private FeelType path(FeelNode.Path node, Map<String, FeelType> scope) {
        FeelType target = type(node.target(), scope);
        if (target.open()) {
            return ANY;
        }
        if (target.is() != Is.OBJECT) {
            return fail("unknown field \"" + node.property() + "\": " + told(node.target()) + " is " + target.article() + ", not an object");
        }
        if (target.of() == null) {
            return ANY;
        }
        FeelType property = target.of().get(node.property());
        return property != null ? property : fail("unknown field \"" + node.property() + "\" in " + told(node));
    }

    /** The item type of a list; what is no list is an error. */
    private FeelType list(FeelNode node, Map<String, FeelType> scope, String what) {
        FeelType type = type(node, scope);
        return type.is() == Is.LIST ? type.item() : type.open() ? ANY : fail(what + " needs a list, " + told(node) + " is " + type.article());
    }

    /** An operand of arithmetic; null after an error. */
    private FeelType number(FeelNode node, Map<String, FeelType> scope) {
        int before = errors.size();
        FeelType type = type(node, scope);
        if (type.is() == Is.NUMBER) {
            return type;
        }
        if (type.open()) {
            return errors.size() == before ? FeelType.NUMBER : null;
        }
        fail(isName(node) ? "arithmetic on the " + type.is() + " field " + told(node)
                : "arithmetic on a " + type.is() + (node instanceof FeelNode.Str || node instanceof FeelNode.Bool ? " literal" : " value"));
        return null;
    }

    private FeelType binary(FeelNode.Binary node, Map<String, FeelType> scope) {
        if (!ARITHMETIC.contains(node.operator())) {
            FeelType left = type(node.left(), scope);
            FeelType right = type(node.right(), scope);
            node.marks().time |= left.timed() || right.timed();
            if (!equal(node.left(), left, node.right(), right, node.operator())) {
                return ANY;
            }
            List<Is> unordered = List.of(Is.BOOLEAN, Is.LIST, Is.OBJECT);
            if (ORDER.contains(node.operator()) && (unordered.contains(left.is()) || unordered.contains(right.is()))) {
                fail("\"" + node.operator() + "\" has no order between a " + left.is() + " and a " + right.is());
            }
            return BOOLEAN;
        }
        if (node.right() instanceof FeelNode.Call call && call.function().equals("duration")) {
            FeelType value = type(node.left(), scope);
            type(node.right(), scope);
            if (!node.operator().equals("+") && !node.operator().equals("-")) {
                return fail("arithmetic on a duration: only a date plus or minus a duration is known");
            }
            if (!value.open() && !value.timed() && !isLiteralDate(value)) {
                return fail("arithmetic on a date: " + told(node.left()) + " is " + value.article() + " without the format date or date-time");
            }
            return FeelType.text(value.time(), null, false);
        }
        FeelType left = number(node.left(), scope);
        FeelType right = number(node.right(), scope);
        if (node.operator().equals("/") && node.right() instanceof FeelNode.Num zero && zero.value() == 0) {
            return fail("division by a literal zero");
        }
        if (left == null || right == null) {
            return ANY;
        }
        Boolean whole = node.operator().equals("/") || Boolean.FALSE.equals(left.whole()) || Boolean.FALSE.equals(right.whole()) ? Boolean.FALSE
                : Boolean.TRUE.equals(left.whole()) && Boolean.TRUE.equals(right.whole()) ? Boolean.TRUE : null;
        return FeelType.number(whole, null, false);
    }

    /** Whether two values can be equal at all: the same type, a declared value, a date with a date. */
    private boolean equal(FeelNode left, FeelType l, FeelNode right, FeelType r, String operator) {
        if (l.open() || r.open()) {
            return true;
        }
        if (l.is() == Is.DURATION || r.is() == Is.DURATION || l.is() != r.is()) {
            fail(told(left) + " is " + l.article() + " and " + told(right) + " is " + r.article() + ", they do not compare");
            return false;
        }
        if (l.is() == Is.STRING && (strange(left, l, right, r) || strange(right, r, left, l))) {
            return false;
        }
        return ORDER.contains(operator) || !(foreign(l, right, r) || foreign(r, left, l));
    }

    // A date that an expression gives is compared with dates only; a field with the format also takes a text.
    private boolean strange(FeelNode date, FeelType type, FeelNode other, FeelType given) {
        if (!type.timed() || isName(date) || given.timed() || isLiteralDate(given) || isTimeText(given)) {
            return false;
        }
        fail(told(other) + " is compared with a date, but has not the format date or date-time");
        return true;
    }

    private boolean foreign(FeelType known, FeelNode node, FeelType given) {
        if (known.values() == null || known.literal() || !given.literal() || known.declares(given.values().getFirst())) {
            return false;
        }
        fail(told(node) + " is none of the declared values (" + known.declared() + ")");
        return true;
    }

    private void text(FeelNode.Call node, int index, FeelType type) {
        if (!type.open() && type.is() != Is.STRING) {
            fail(node.function() + "() needs a text, " + told(node.arguments().get(index)) + " is " + type.article());
        }
    }

    private FeelType call(FeelNode.Call node, Map<String, FeelType> scope) {
        Integer arity = ARITY.get(node.function());
        if (arity == null) {
            return fail("unknown function \"" + node.function() + "\"");
        }
        List<FeelNode> arguments = node.arguments();
        boolean overList = node.function().equals("count") || node.function().equals("sum");
        List<FeelType> types = overList ? List.of() : arguments.stream().map(argument -> type(argument, scope)).toList();
        if (arity != arguments.size()) {
            return fail(node.function() + " takes " + arity + " argument" + (arity == 1 ? "" : "s") + ", got " + arguments.size());
        }
        return switch (node.function()) {
            case "today" -> FeelType.text("date", null, false);
            case "now" -> FeelType.text("date-time", null, false);
            case "date" -> {
                text(node, 0, types.getFirst());
                if (arguments.getFirst() instanceof FeelNode.Str day && Values.moment(day.value()) == null) {
                    fail("date(\"" + day.value() + "\") is no existing day");
                }
                yield FeelType.text("date", null, false);
            }
            case "duration" -> {
                try {
                    durationDays(arguments);
                } catch (FeelException unfit) {
                    fail(unfit.getMessage());
                }
                yield FeelType.of(Is.DURATION);
            }
            case "count" -> {
                list(arguments.getFirst(), scope, "count()");
                yield FeelType.number(true, null, false);
            }
            case "sum" -> {
                FeelType item = list(arguments.getFirst(), scope, "sum()");
                if (!item.open() && item.is() != Is.NUMBER) {
                    fail("sum() needs a list of numbers, " + told(arguments.getFirst()) + " is a list of " + item.is() + " items");
                }
                yield FeelType.number(item.is() == Is.NUMBER ? item.whole() : null, null, false);
            }
            case "list contains" -> {
                FeelType list = types.getFirst();
                if (list.is() == Is.LIST) {
                    equal(arguments.getFirst(), list.item(), arguments.getLast(), types.getLast(), "=");
                    node.marks().time |= list.item().timed() || types.getLast().timed();
                } else if (!list.open()) {
                    fail("list contains() needs a list, " + told(arguments.getFirst()) + " is " + list.article());
                }
                yield BOOLEAN;
            }
            default -> {
                text(node, 0, types.getFirst());
                text(node, 1, types.getLast());
                yield BOOLEAN;
            }
        };
    }

    private void wanted(FeelType type, FeelType wanted, FeelNode node) {
        if (type.open() || wanted.open()) {
            return;
        }
        if (type.is() != wanted.is()) {
            fail(told(node) + " is " + type.article() + ", the field is " + wanted.article());
            return;
        }
        String inner = type.mismatch(wanted);
        if (inner != null) {
            fail(told(node) + " " + inner + ", as the field is");
        }
        if (type.is() == Is.NUMBER && Boolean.TRUE.equals(wanted.whole()) && Boolean.FALSE.equals(type.whole())) {
            fail("a division or a fraction cannot fill an integer field");
        }
        if (wanted.values() != null && type.values() != null) {
            type.values().stream().filter(value -> !wanted.declares(value)).findFirst()
                    .ifPresent(value -> fail("\"" + (value instanceof Double number ? plain(number) : value) + "\" is none of the declared values ("
                            + wanted.declared() + ")"));
        }
    }
}
