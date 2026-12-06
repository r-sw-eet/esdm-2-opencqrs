package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Blueprint section 4: every family constant under its family name and value, in the emitted runtime of both targets. */
class BlueprintConstantsTest {

    private static final Map<String, Map<String, Long>> SHARED = Map.of(
            "Failure", Map.of("DETERMINISTIC_ATTEMPTS", 3L, "INITIAL_DELAY_MS", 500L, "MAX_DELAY_MS", 30_000L),
            "Registry", Map.of("DEGRADED_AFTER_MS", 300_000L, "HALTED_LIST_CAP", 100L),
            "Write", Map.of("MUTATE_ATTEMPTS", 3L),
            "Subscription", Map.of("IN_FLIGHT", 16L, "WINDOW", 1_024L, "SAVE_EVERY_MS", 100L, "RELEASE_POLL_MS", 1_000L),
            "Worker", Map.of("HEARTBEAT_EVERY_MS", 5_000L, "EXIT_CONFIG", 78L),
            "Ops", Map.of("HEARTBEAT_STALE_MS", 30_000L),
            "Roles", Map.of("EXIT_USAGE", 64L),
            "External", Map.of("HANDLER_ROUNDS", 2L, "HANDLER_ROUND_PAUSE_MS", 1_000L, "OUTBOUND_TIMEOUT_MS", 10_000L));

    private static final Map<String, Long> ESDB = Map.of("STALL_MS", 10_000L);

    private static final Map<String, Long> POSTGRES = Map.of("READ_DEADLINE_MS", 10_000L, "PG_CONNECT_TIMEOUT_MS", 5_000L,
            "FEED_PAGE", 100L, "POLL_INTERVAL_MS", 2_000L, "FEED_POOL", 3L, "APPEND_LOCK", 4_711L, "SCHEMA_LOCK", 4_712L,
            "WRITE_DEADLINE_MS", 20_000L, "APPEND_BATCH", 32L);

    private static Map<String, Object> read(InMemoryJava runtime, String type, Iterable<String> names) {
        Map<String, Object> found = new LinkedHashMap<>();
        for (String name : names) {
            try {
                found.put(name, ((Number) runtime.type("t.support." + type).getField(name).get(null)).longValue());
            } catch (ReflectiveOperationException missing) {
                found.put(name, "missing");
            }
        }
        return found;
    }

    /** Catches a family constant under a local name or with another value: the targets would drift apart unseen. */
    @Test
    void theRuntimeOfBothTargetsCarriesEveryFamilyConstant() {
        for (boolean postgres : List.of(false, true)) {
            InMemoryJava runtime = RuntimeHarness.compile(postgres, Map.of());
            Map<String, Map<String, Long>> expected = new LinkedHashMap<>(SHARED);
            expected.put("Store", postgres ? POSTGRES : ESDB);
            expected.forEach((type, constants) -> assertThat(read(runtime, type, constants.keySet()))
                    .as((postgres ? "postgres " : "esdb ") + type).isEqualTo(new LinkedHashMap<String, Object>(constants)));
        }
    }

    /** Catches the query memos under local names or other limits. */
    @Test
    void theQueryRuntimeCarriesItsMemoLimits() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        for (String name : List.of("QueryEngine", "Text", "Dyn", "MongoStore")) {
            sources.put("t.support." + name, Runtime.source(name, "t"));
        }
        InMemoryJava runtime = RuntimeHarness.compile(false, sources);
        assertThat(runtime.type("t.support.Text").getField("FOLDED_LIMIT").get(null)).isEqualTo(50_000);
        assertThat(runtime.type("t.support.QueryEngine").getField("FACTOR_LIMIT").get(null)).isEqualTo(200_000);
    }

    /** Catches a memo that is never cleared: it would grow with every distinct name and word for the life of the process. */
    @Test
    @SuppressWarnings("unchecked")
    void theQueryMemosAreClearedWholeWhenFull() throws Exception {
        Map<String, String> sources = new LinkedHashMap<>();
        for (String name : List.of("QueryEngine", "Text", "Dyn", "MongoStore")) {
            sources.put("t.support." + name, Runtime.source(name, "t"));
        }
        InMemoryJava runtime = RuntimeHarness.compile(false, sources);
        Class<?> text = runtime.type("t.support.Text");
        java.lang.reflect.Field foldedField = text.getDeclaredField("FOLDED");
        foldedField.setAccessible(true);
        Map<String, String> folded = (Map<String, String>) foldedField.get(null);
        java.lang.reflect.Method sortCopy = text.getMethod("sortCopy", String.class);
        for (int n = 0; n < 50_000; n++) {
            sortCopy.invoke(null, "name " + n);
        }
        assertThat(folded).hasSize(50_000);
        sortCopy.invoke(null, "one more");
        assertThat(folded).as("cleared whole, then the new copy kept").hasSize(1).containsKey("one more");

        Class<?> engine = runtime.type("t.support.QueryEngine");
        java.lang.reflect.Field countsField = engine.getDeclaredField("FACTOR_COUNTS");
        countsField.setAccessible(true);
        java.lang.reflect.Method factors = java.util.Arrays.stream(engine.getDeclaredMethods())
                .filter(m -> m.getName().equals("factors")).findFirst().orElseThrow();
        factors.setAccessible(true);
        Object search = null;
        Map<String, Map<String, Double>> memo = (Map<String, Map<String, Double>>) factors.invoke(null, search);
        memo.put("word", Map.of("kind", 1.0));
        ((Map<Object, java.util.concurrent.atomic.AtomicInteger>) countsField.get(null)).get(search).set(199_999);
        assertThat((Map<String, Object>) factors.invoke(null, search)).as("one below the limit").containsKey("word");
        ((Map<Object, java.util.concurrent.atomic.AtomicInteger>) countsField.get(null)).get(search).set(200_000);
        assertThat((Map<String, Object>) factors.invoke(null, search)).as("at the limit the memo is cleared whole").isEmpty();
    }

    /** Catches the process manager and health constants left under local names in the emitted app. */
    @Test
    void theEmittedAppCarriesTheProcessAndHealthConstants() {
        Map<String, String> trials = RuntimeHarness.generate(new OpenCqrsAdapter(), "trials");
        String manager = trials.entrySet().stream().filter(file -> file.getKey().endsWith("ProcessManager.java"))
                .map(Map.Entry::getValue).findFirst().orElseThrow();
        assertThat(manager).contains("public static final long TICK_MS = 250;").contains("public static final int MAX_DISPATCHES = 8;");
        String health = trials.entrySet().stream().filter(file -> file.getKey().endsWith("/config/HealthController.java"))
                .map(Map.Entry::getValue).findFirst().orElseThrow();
        assertThat(health).contains("public static final long HEALTH_READ_DEADLINE_MS = 2_000;");
    }
}
