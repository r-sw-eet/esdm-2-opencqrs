package app.todo.support;

import java.util.concurrent.ThreadLocalRandom;

/** The correlation id of a request that brings none: 48 bits of time and 80 random bits in Crockford base 32. */
public final class Ulid {

    private static final String DIGITS = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

    private Ulid() {}

    public static String next() {
        char[] text = new char[26];
        long millis = System.currentTimeMillis();
        for (int i = 9; i >= 0; i--) {
            text[i] = DIGITS.charAt((int) (millis & 31));
            millis >>>= 5;
        }
        for (int i = 10; i < text.length; i++) {
            text[i] = DIGITS.charAt(ThreadLocalRandom.current().nextInt(32));
        }
        return new String(text);
    }
}
