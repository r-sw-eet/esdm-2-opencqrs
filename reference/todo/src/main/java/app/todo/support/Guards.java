package app.todo.support;

/** Runtime support for compiled FEEL guards (proposal 0002). */
public final class Guards {

    private Guards() {}

    /**
     * Orders two guard operands the way FEEL does: numerically when both are numbers, otherwise by
     * natural order for like types (dates and timestamps are ISO-8601, so lexical order is chronological).
     */
    @SuppressWarnings("unchecked")
    public static int compare(Object left, Object right) {
        if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
            return Double.compare(leftNumber.doubleValue(), rightNumber.doubleValue());
        }
        if (left instanceof Comparable<?> && left.getClass().isInstance(right)) {
            return ((Comparable<Object>) left).compareTo(right);
        }
        return String.valueOf(left).compareTo(String.valueOf(right));
    }

    /**
     * FEEL equality. Numbers compare by value, so a {@code Long} field and an {@code int} literal are
     * equal when they should be - {@link java.util.Objects#equals} would compare box types and say no.
     */
    /**
     * FEEL arithmetic, always in the real number domain: Java is the only target
     * language that would divide two integers as integers.
     */
    public static double add(Object left, Object right) {
        return number(left) + number(right);
    }

    public static double subtract(Object left, Object right) {
        return number(left) - number(right);
    }

    public static double multiply(Object left, Object right) {
        return number(left) * number(right);
    }

    /**
     * FEEL yields null on a zero divisor, and null in a predicate is false. NaN carries
     * that here, because {@link #ordered} makes every comparison against it false - the
     * same outcome the sibling languages reach with their own NaN.
     */
    public static double divide(Object left, Object right) {
        double divisor = number(right);

        return divisor == 0 ? Double.NaN : number(left) / divisor;
    }

    /** An ISO-8601 date is already this family's wire form, so date() only validates it. */
    public static String date(Object value) {
        return java.time.LocalDate.parse(String.valueOf(value)).toString();
    }

    /** A date plus whole days, back in the ISO form everything else compares. */
    public static String datePlusDays(Object date, Object days) {
        return java.time.LocalDate.parse(String.valueOf(date))
                .plusDays((long) number(days))
                .toString();
    }

    /** {@code a.b} on an object-typed field, which arrives here as a map. */
    public static Object property(Object value, String name) {
        return value instanceof java.util.Map<?, ?> map ? map.get(name) : null;
    }

    public static long count(Object value) {
        return value instanceof java.util.Collection<?> items ? items.size() : 0;
    }

    public static double sum(Object value) {
        if (!(value instanceof java.util.Collection<?> items)) {
            return 0;
        }

        return items.stream().mapToDouble(Guards::number).sum();
    }

    public static boolean startsWith(Object value, Object prefix) {
        return String.valueOf(value).startsWith(String.valueOf(prefix));
    }

    public static boolean endsWith(Object value, Object suffix) {
        return String.valueOf(value).endsWith(String.valueOf(suffix));
    }

    public static boolean contains(Object value, Object part) {
        return String.valueOf(value).contains(String.valueOf(part));
    }

    /** Ordering as a predicate: an unusable operand answers false in both directions. */
    public static boolean ordered(String operator, Object left, Object right) {
        if (left instanceof Double leftNaN && leftNaN.isNaN()) {
            return false;
        }
        if (right instanceof Double rightNaN && rightNaN.isNaN()) {
            return false;
        }
        int order = compare(left, right);

        return switch (operator) {
            case "<" -> order < 0;
            case "<=" -> order <= 0;
            case ">" -> order > 0;
            default -> order >= 0;
        };
    }

    static double number(Object value) {
        return value instanceof Number n ? n.doubleValue() : Double.NaN;
    }

    public static boolean equal(Object left, Object right) {
        if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
            return Double.compare(leftNumber.doubleValue(), rightNumber.doubleValue()) == 0;
        }
        return java.util.Objects.equals(left, right);
    }
}
