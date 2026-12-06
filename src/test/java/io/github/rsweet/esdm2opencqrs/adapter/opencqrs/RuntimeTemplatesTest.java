package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Runs the emitted runtime (Text, Dyn, External) against the tables of proposals 0008, 0009 and 0010. */
class RuntimeTemplatesTest {

    private static InMemoryJava runtime;

    @BeforeAll
    static void compileRuntime() {
        // External classifies its failures through the full runtime, so it compiles with it.
        runtime = RuntimeHarness.compile(false, Map.of(
                "t.support.Text", Runtime.source("Text", "t"),
                "t.support.Dyn", Runtime.source("Dyn", "t")));
    }

    private static String sortCopy(String text) {
        return (String) runtime.call("t.support.Text", "sortCopy", text);
    }

    /** 0008 section 4 table. Catches a fold that writes o for Ö or keeps the ampersand as a word. */
    @Test
    void sortCopyMatchesTheSpecTable() {
        assertThat(sortCopy("Öhler Stahl")).isEqualTo("oehler stahl");
        assertThat(sortCopy("baco Metall")).isEqualTo("baco metall");
        assertThat(sortCopy("b & p Metall")).isEqualTo("b p metall");
        assertThat(sortCopy("10 Achsen")).isEqualTo("0210 achsen");
    }

    /** 0008 section 4 order. Catches Java's String.compareTo (case first, 10 before 2, Mueller after Müller lost). */
    @Test
    void aListByNameReadsInTheSpecOrder() {
        List<String> names = new ArrayList<>(List.of(
                "Zimmer", "Müller", "10 Achsen", "Bergmann", "Mueller", "2 Achsen", "baco", "Öhler", "Altrup"));
        names.sort((a, b) -> (int) runtime.call("t.support.Text", "compareText", a, b));
        assertThat(names).containsExactly(
                "2 Achsen", "10 Achsen", "Altrup", "baco", "Bergmann", "Mueller", "Müller", "Öhler", "Zimmer");
    }

    /** 0009 section 3: two swapped letters are one typo. Catches plain Levenshtein, which counts 2. */
    @Test
    void distanceIsOptimalStringAlignment() {
        assertThat(runtime.call("t.support.Text", "osaDistance", "werkzueg", "werkzeug")).isEqualTo(1);
        assertThat(runtime.call("t.support.Text", "osaDistance", "fraesen", "fraeser")).isEqualTo(1);
    }

    /** 0009 section 2. Catches a fold that keeps ß or splits on the hyphen only. */
    @Test
    void wordsFoldAndSplitLikeTheSpec() {
        assertThat(runtime.call("t.support.Text", "words", "5-Achs-Fräsen")).isEqualTo(List.of("5", "achs", "fraesen"));
        assertThat(runtime.call("t.support.Text", "words", "GIESSEREI Gießerei")).isEqualTo(List.of("giesserei", "giesserei"));
    }

    /** Catches a stemmer that cuts below 5 letters or splits a folded ue. */
    @Test
    void theLightStemmerKeepsShortWordsAndFoldedUmlauts() {
        assertThat(runtime.call("t.support.Text", "stem", "werkzeuge")).isEqualTo("werkzeug");
        assertThat(runtime.call("t.support.Text", "stem", "haus")).isEqualTo("haus");
        assertThat(runtime.call("t.support.Text", "stem", "kaskaue")).isEqualTo("kaskaue");
        // The longest suffix decides: one that leaves under 5 letters keeps the word, no shorter suffix is tried.
        assertThat(runtime.call("t.support.Text", "stem", "hallen")).isEqualTo("hallen");
        assertThat(runtime.call("t.support.Text", "stem", "drehen")).isEqualTo("drehen");
    }

    /** One degree of longitude on the equator. Catches a WGS84 radius (111319 m) instead of 6,371,000 m. */
    @Test
    void metersUseTheSpecSphere() {
        assertThat(runtime.call("t.support.Text", "distanceM", 0.0, 0.0, 0.0, 1.0)).isEqualTo(111195L);
    }

    /** Catches Objects.equals on numbers (1 != 1.0) and double arithmetic leaking into integer fields. */
    @Test
    void dynamicValuesCompareNumbersByValue() {
        assertThat(runtime.call("t.support.Dyn", "equal", 1L, 1.0)).isEqualTo(true);
        assertThat(runtime.call("t.support.Dyn", "add", 2L, 3L)).isEqualTo(5L);
        assertThat(runtime.call("t.support.Dyn", "ordered", "<", null, 1L)).isNull();
    }

    /** Well-known HMAC-SHA256 vector. Catches an uppercase compare, a lost sha256= prefix or a bearer passing as hmac. */
    @Test
    void webhookSignaturesAreHexHmacOfTheRawBody() {
        byte[] body = "The quick brown fox jumps over the lazy dog".getBytes(StandardCharsets.UTF_8);
        String hex = "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8";
        assertThat(runtime.call("t.support.External", "signatureMatches", "hmac", "key", hex, body)).isEqualTo(true);
        assertThat(runtime.call("t.support.External", "signatureMatches", "hmac", "key", "sha256=" + hex.toUpperCase(), body))
                .isEqualTo(true);
        assertThat(runtime.call("t.support.External", "signatureMatches", "hmac", "other", hex, body)).isEqualTo(false);
        assertThat(runtime.call("t.support.External", "signatureMatches", "hmac", "key", "", body)).isEqualTo(false);
        assertThat(runtime.call("t.support.External", "signatureMatches", "bearer", "key", "key", body)).isEqualTo(false);
        assertThat(runtime.call("t.support.External", "signatureMatches", "bearer", "key", "Bearer key", body)).isEqualTo(true);
    }
}
