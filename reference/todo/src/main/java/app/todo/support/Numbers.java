package app.todo.support;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One form for a number in every store: a whole one has no fraction, so 250.0 is 250. */
public final class Numbers {

    private static final double WHOLE_LIMIT = 9.0e15;

    private Numbers() {}

    /** The value with every whole number in it, however deep, as an integer. */
    public static Object plain(Object value) {
        return switch (value) {
            case null -> null;
            case Double number -> number == Math.rint(number) && Math.abs(number) < WHOLE_LIMIT ? (Object) number.longValue() : number;
            case Float number -> plain(number.doubleValue());
            case BigDecimal number -> number.signum() == 0 || number.stripTrailingZeros().scale() <= 0 ? plain(number.toBigInteger()) : (Object) number.doubleValue();
            case BigInteger number -> number.bitLength() < Long.SIZE ? (Object) number.longValue() : number;
            case Map<?, ?> map -> {
                Map<Object, Object> copy = new LinkedHashMap<>();
                map.forEach((key, held) -> copy.put(key, plain(held)));
                yield copy;
            }
            case List<?> list -> {
                List<Object> copy = new ArrayList<>();
                list.forEach(held -> copy.add(plain(held)));
                yield copy;
            }
            default -> value;
        };
    }
}
