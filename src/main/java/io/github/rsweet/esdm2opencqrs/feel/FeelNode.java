package io.github.rsweet.esdm2opencqrs.feel;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** AST of the FEEL subset (proposal 0002). */
public sealed interface FeelNode {

    /** What the check of an expression tells its compiler; two nodes are equal whatever their marks are. */
    final class Marks {

        /** One side is a date or a date-time by its type, so the values compare as instants. */
        public boolean time;

        /** The properties of the items of a filter, which its condition names without a path; null before the check. */
        public Set<String> names;

        @Override
        public boolean equals(Object other) {
            return other instanceof Marks;
        }

        @Override
        public int hashCode() {
            return 0;
        }

        @Override
        public String toString() {
            return "";
        }
    }

    record Or(FeelNode left, FeelNode right) implements FeelNode {}

    record And(FeelNode left, FeelNode right) implements FeelNode {}

    record Not(FeelNode expression) implements FeelNode {}

    record Binary(String operator, FeelNode left, FeelNode right, Marks marks) implements FeelNode {

        public Binary(String operator, FeelNode left, FeelNode right) {
            this(operator, left, right, new Marks());
        }
    }

    record In(FeelNode expression, List<FeelNode> list, Marks marks) implements FeelNode {

        public In(FeelNode expression, List<FeelNode> list) {
            this(expression, list, new Marks());
        }
    }

    record Id(String name) implements FeelNode {}

    record Str(String value) implements FeelNode {}

    record Num(double value) implements FeelNode {}

    record Bool(boolean value) implements FeelNode {}

    /** The FEEL {@code null} literal. Without it, `null` lexes as a field name. */
    record NullLiteral() implements FeelNode {}

    /** Unary minus. A negative *literal* folds into {@link Num} instead. */
    record Negate(FeelNode expression) implements FeelNode {}

    /** {@code customer.name}: a property of an object-typed field. */
    record Path(FeelNode target, String property) implements FeelNode {}

    /** {@code every x in xs satisfies p} and its {@code some} twin. */
    record Quantified(boolean everyone, String variable, FeelNode collection, FeelNode predicate)
            implements FeelNode {}

    /** {@code events[type = "x"]}: the items of a list for which the condition holds (proposal 0007). */
    record Filter(FeelNode list, FeelNode condition, Marks marks) implements FeelNode {

        public Filter(FeelNode list, FeelNode condition) {
            this(list, condition, new Marks());
        }
    }

    /** {@code if c then a else b}. Lowest precedence, so the branches are whole expressions. */
    record Conditional(FeelNode condition, FeelNode whenTrue, FeelNode whenFalse) implements FeelNode {}

    /**
     * A function call. Carrying arguments is what makes {@code date}, {@code duration},
     * {@code starts with} and {@code contains} expressible at all; {@code today()} and
     * {@code now()} are the same node with an empty list.
     */
    record Call(String function, List<FeelNode> arguments, Marks marks) implements FeelNode {

        public Call(String function, List<FeelNode> arguments) {
            this(function, arguments, new Marks());
        }

        public Call(String function) {
            this(function, List.of());
        }
    }

    default List<FeelNode> children() {
        return switch (this) {
            case Or or -> List.of(or.left(), or.right());
            case And and -> List.of(and.left(), and.right());
            case Not not -> List.of(not.expression());
            case Binary binary -> List.of(binary.left(), binary.right());
            case In in -> {
                List<FeelNode> all = new ArrayList<>(in.list());
                all.addFirst(in.expression());
                yield all;
            }
            case Path path -> List.of(path.target());
            case Quantified quantified -> List.of(quantified.collection(), quantified.predicate());
            case Filter filter -> List.of(filter.list(), filter.condition());
            case Negate negate -> List.of(negate.expression());
            case Conditional c -> List.of(c.condition(), c.whenTrue(), c.whenFalse());
            case Call call -> call.arguments();
            case Id ignored -> List.of();
            case Str ignored -> List.of();
            case Num ignored -> List.of();
            case Bool ignored -> List.of();
            case NullLiteral ignored -> List.of();
        };
    }
}
