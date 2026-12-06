package app.todo.support;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The family's text rules: the sort copy of proposal 0008 section 4 and the words of proposal 0009
 * section 2. Generated code computes both itself, so every store orders and matches alike.
 */
public final class Text {

    private Text() {}

    public static String nfc(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC);
    }

    /** Steps 1 to 3 of the sort copy; {@code second} writes a, o, u for the umlauts instead. */
    static String fold(String text, boolean second) {
        String lower = nfc(text).toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(lower.length());
        lower.codePoints().forEach(c -> {
            switch (c) {
                case 'ä' -> out.append(second ? "a" : "ae");
                case 'ö' -> out.append(second ? "o" : "oe");
                case 'ü' -> out.append(second ? "u" : "ue");
                case 'ß' -> out.append("ss");
                default -> out.appendCodePoint(c);
            }
        });
        return Normalizer.normalize(out, Normalizer.Form.NFD).replaceAll("\\p{Mn}+", "");
    }

    /** Step 4: the pieces between characters that are neither a letter nor a decimal digit. */
    static List<String> split(String folded) {
        List<String> words = new ArrayList<>();
        for (String piece : folded.split("[^\\p{L}\\p{Nd}]+")) {
            if (!piece.isEmpty()) {
                words.add(piece);
            }
        }
        return words;
    }

    /** The words of a text (0009 section 2), in order, with repeats. */
    public static List<String> words(String text) {
        return text == null ? List.of() : split(fold(text, false));
    }

    /** Each word's second spelling, or null where the word had no ä, ö or ü. */
    public static List<String> secondSpellings(String text) {
        if (text == null) {
            return List.of();
        }
        List<String> first = split(fold(text, false));
        List<String> second = split(fold(text, true));
        List<String> out = new ArrayList<>();
        for (int i = 0; i < first.size(); i++) {
            String alternative = i < second.size() ? second.get(i) : null;
            out.add(alternative == null || alternative.equals(first.get(i)) ? null : alternative);
        }
        return out;
    }

    /** The sort copy (0008 section 4, steps 1 to 5). */
    /** Sort copies kept between reads (the same names come back on every page); cleared whole when full. */
    public static final int FOLDED_LIMIT = 50_000;
    private static final java.util.Map<String, String> FOLDED = new java.util.concurrent.ConcurrentHashMap<>();

    public static String sortCopy(String text) {
        String known = FOLDED.get(text);
        if (known != null) {
            return known;
        }
        if (FOLDED.size() >= FOLDED_LIMIT) {
            FOLDED.clear();
        }
        String copy = foldForSort(text);
        FOLDED.put(text, copy);
        return copy;
    }

    private static String foldForSort(String text) {
        List<String> words = words(text);
        List<String> out = new ArrayList<>(words.size());
        for (String word : words) {
            out.add(numbers(word));
        }
        return String.join(" ", out);
    }

    private static String numbers(String word) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < word.length()) {
            int c = word.codePointAt(i);
            if (!Character.isDigit(c)) {
                out.appendCodePoint(c);
                i += Character.charCount(c);
                continue;
            }
            StringBuilder run = new StringBuilder();
            while (i < word.length() && Character.isDigit(word.codePointAt(i))) {
                int digit = word.codePointAt(i);
                run.append(Character.digit(digit, 10));
                i += Character.charCount(digit);
            }
            String digits = run.toString().replaceFirst("^0+(?=.)", "");
            for (int start = 0; start < digits.length(); start += 99) {
                String chunk = digits.substring(start, Math.min(digits.length(), start + 99));
                out.append(String.format("%02d", chunk.length())).append(chunk);
            }
        }
        return out.toString();
    }

    /** UTF-8 byte order, which is code point order (Java's own compareTo is UTF-16 order). */
    public static int compareBytes(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(j);
            if (a != b) {
                return Integer.compare(a, b);
            }
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }

    /** Text order: the sort copy, then the text's own bytes. */
    public static int compareText(String left, String right) {
        int bySortCopy = compareBytes(sortCopy(left), sortCopy(right));
        return bySortCopy != 0 ? bySortCopy : compareBytes(nfc(left), nfc(right));
    }

    public static int length(String word) {
        return word.codePointCount(0, word.length());
    }

    /** Optimal string alignment distance, counted in code points. */
    public static int osaDistance(String left, String right) {
        int[] a = left.codePoints().toArray();
        int[] b = right.codePoints().toArray();
        int[][] d = new int[a.length + 1][b.length + 1];
        for (int i = 0; i <= a.length; i++) {
            d[i][0] = i;
        }
        for (int j = 0; j <= b.length; j++) {
            d[0][j] = j;
        }
        for (int i = 1; i <= a.length; i++) {
            for (int j = 1; j <= b.length; j++) {
                int cost = a[i - 1] == b[j - 1] ? 0 : 1;
                d[i][j] = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + cost);
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    d[i][j] = Math.min(d[i][j], d[i - 2][j - 2] + 1);
                }
            }
        }
        return d[a.length][b.length];
    }

    private static final String[] SUFFIXES = {"ern", "em", "en", "er", "es", "e", "s", "n"};

    /**
     * The light German stemmer of 0009 section 1: the longest suffix that keeps a folded ue, ae or
     * oe whole is cut, only when 5 characters remain; a shorter suffix is never tried for length.
     */
    public static String stem(String word) {
        for (String suffix : SUFFIXES) {
            if (!word.endsWith(suffix)) {
                continue;
            }
            String rest = word.substring(0, word.length() - suffix.length());
            if (suffix.startsWith("e") && (rest.endsWith("u") || rest.endsWith("a") || rest.endsWith("o"))) {
                continue;
            }
            return length(rest) >= 5 ? rest : word;
        }
        return word;
    }

    /** Haversine distance in whole meters on a sphere of 6,371,000 m; a half rounds up. */
    public static long distanceM(double lat1, double lng1, double lat2, double lng2) {
        double phi1 = Math.toRadians(lat1);
        double phi2 = Math.toRadians(lat2);
        double dPhi = Math.toRadians(lat2 - lat1);
        double dLambda = Math.toRadians(lng2 - lng1);
        double a = Math.pow(Math.sin(dPhi / 2), 2)
                + Math.cos(phi1) * Math.cos(phi2) * Math.pow(Math.sin(dLambda / 2), 2);
        double d = 2 * 6371000.0 * Math.asin(Math.sqrt(Math.min(1, a)));
        return (long) Math.floor(d + 0.5);
    }
}
