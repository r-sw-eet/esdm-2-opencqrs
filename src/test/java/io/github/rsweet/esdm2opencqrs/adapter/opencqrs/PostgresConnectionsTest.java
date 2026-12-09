package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The connections of a generated app on a PostgreSQL server that is blocked, silent, read only or changed under it. */
class PostgresConnectionsTest {

    private static GeneratedApp app() {
        return GeneratedApp.of("library", true);
    }

    /** The sessions of the app on the server; the connections of the test name themselves. */
    private static int sessions(Stores stores, String more) {
        return Integer.parseInt(stores.rows("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()"
                + " AND application_name <> 'test'" + more).getFirst().getFirst());
    }

    private static final String WAITS = " AND wait_event_type = 'Lock'";

    private static Connection locked(Stores stores, String statement) throws SQLException {
        Connection lock = stores.sql();
        lock.createStatement().execute("SET application_name = 'test'");
        lock.setAutoCommit(false);
        lock.createStatement().execute(statement);
        return lock;
    }

    private static final String TABLE_LOCK = "LOCK TABLE eventstore IN ACCESS EXCLUSIVE MODE";

    // blueprint-test: R11-5.blocked-table-stays-within-the-bound
    @Test
    void blockedTableStaysWithinTheBound() throws Exception {
        try (Stores stores = Stores.fresh(true)) {
            GeneratedApp app = GeneratedApp.of("todo", true);
            app.ask(stores.env(), Map.of(), "positions();\nreturn 1;");
            Map<String, String> env = stores.env();
            env.put("APP_ROLE", "api");
            try (RunningApp api = app.start(env).ready()) {
                List<Integer> counted = new ArrayList<>();
                Map<String, AtomicInteger> answers = new ConcurrentHashMap<>();
                AtomicInteger ids = new AtomicInteger();
                boolean[] over = {false};
                long[] stored = {0};
                List<Thread> callers = new ArrayList<>();
                Connection lock = locked(stores, TABLE_LOCK);
                for (int n = 0; n < 60; n++) {
                    boolean adds = n < 40;
                    callers.add(Thread.ofPlatform().start(() -> {
                        while (!over[0]) {
                            String id = "t" + ids.incrementAndGet();
                            RunningApp.Answer answer = api.post(adds ? "/tasks/add-task" : "/tasks/rename-task", Map.of("id", id, "title", "T"));
                            String text = answer.status() + (answer.status() == 200 ? "" : " " + answer.errorCode());
                            answers.computeIfAbsent(text, none -> new AtomicInteger()).incrementAndGet();
                            if (adds && answer.status() == 200) {
                                stored[0] = stored[0] == 0 ? System.nanoTime() : stored[0];
                            }
                        }
                    }));
                }
                for (int i = 0; i < 100; i++) {
                    if (i == 90) {
                        lock.rollback();
                        lock.close();
                    }
                    counted.add(sessions(stores, ""));
                    Wait.pause(500);
                }
                long released = System.nanoTime() - 5_000_000_000L;
                over[0] = true;
                for (Thread caller : callers) {
                    caller.join();
                }
                assertThat(counted.stream().mapToInt(each -> each).max().orElseThrow()).as("" + counted).isLessThanOrEqualTo(11);
                assertThat(answers.keySet()).isSubsetOf("200", "409 ILLEGAL_TRANSITION", "503 STORE_UNAVAILABLE");
                Wait.until(60, () -> "no command is stored after the lock", () -> api.post("/tasks/add-task", Map.of("id", "later", "title", "T")).status() == 200);
                assertThat((System.nanoTime() - released) / 1_000_000_000).isLessThan(60);
                Wait.pause(30_000);
                assertThat(sessions(stores, "")).isLessThanOrEqualTo(10);
                assertThat(sessions(stores, WAITS)).isZero();
            }
        }
    }

    // blueprint-test: R11-5.server-ends-what-was-given-up
    @Test
    void serverEndsWhatWasGivenUp() throws Exception {
        try (Stores stores = Stores.fresh(true)) {
            app().ask(stores.env(), Map.of(), "beans();\nreturn 1;");
            Connection[] lock = new Connection[1];
            Drivers.answers(app(), stores.env(), Map.of(
                    "lock", (Runnable) () -> {
                        try {
                            lock[0] = locked(stores, TABLE_LOCK);
                        } catch (SQLException e) {
                            throw new IllegalStateException(e);
                        }
                    },
                    "free", (Runnable) () -> {
                        try {
                            lock[0].rollback();
                            lock[0].close();
                        } catch (SQLException e) {
                            throw new IllegalStateException(e);
                        }
                    },
                    "waiting", (Supplier<Integer>) () -> sessions(stores, WAITS)),
                    "['transient', 'transient', true, 0, 1]", PostgresStoreTest.TIMED + """
                    beans();
                    Object[] got = new Object[2];
                    ((Runnable) input.get("lock")).run();
                    Thread load = Thread.startVirtualThread(() -> got[0] = Timed.call(9_900, 19_000, () -> store().load("/row/1")));
                    Thread append = Thread.startVirtualThread(() -> got[1] = Timed.call(19_900, 35_000, () -> append("/row/1", "test.row.a", map("n", 1))));
                    load.join();
                    append.join();
                    boolean none = until(10_000, () -> ((java.util.function.Supplier<Integer>) input.get("waiting")).get() == 0);
                    ((Runnable) input.get("free")).run();
                    until(5_000, () -> false);
                    int stored = store().recent(10).size();
                    append("/row/1", "test.row.a", map("n", 2));
                    return List.of(got[0], got[1], none, stored, store().recent(10).size());""");
        }
    }

    private static void wired(String expected, String body, String... kits) {
        try (Stores stores = Stores.fresh(true)) {
            Map<String, String> env = stores.env();
            try (BrokenWire wire = BrokenWire.before(env)) {
                Map<String, Object> control = new HashMap<>(Map.of("mute", (Runnable) wire::mute, "cut", (Runnable) wire::cutMuted,
                        "sessions", (Supplier<Integer>) () -> sessions(stores, ""),
                        "other", (Function<Integer, Integer>) n -> {
                            stores.append("/row/" + n, "test.row.a", Map.of("n", n));
                            return Integer.valueOf(stores.rows("SELECT max(id) FROM eventstore").getFirst().getFirst());
                        },
                        "busy", (Function<Runnable, Object>) calls -> {
                            // Nothing is answered for a moment, so every place of the pools gets a connection.
                            try (Connection lock = locked(stores, TABLE_LOCK)) {
                                calls.run();
                                Wait.pause(1_500);
                                lock.rollback();
                                return null;
                            } catch (SQLException e) {
                                throw new IllegalStateException(e);
                            }
                        }));
                Drivers.answers(app(), env, control, expected, body, kits);
            }
        }
    }

    // blueprint-test: R11-5.silent-connections-are-replaced
    @Test
    void silentConnectionsAreReplaced() {
        wired("[true, true, 'in time', false]", """
                scene();
                put(1);
                follow(new Numbered());
                boolean first = quiet(1);
                ((java.util.function.Function<Runnable, Object>) input.get("busy")).apply(() -> {
                    for (int i = 0; i < 12; i++) {
                        Thread.startVirtualThread(() -> store().load("/row/1"));
                        Thread.startVirtualThread(() -> store().observe(null).close());
                    }
                });
                rest(1_000);
                ((Runnable) input.get("mute")).run();
                long start = System.nanoTime();
                int position = ((java.util.function.Function<Integer, Integer>) input.get("other")).apply(2);
                numbers.put((long) position, 2);
                boolean second = until(60_000, () -> handled.contains(2));
                long millis = (System.nanoTime() - start) / 1_000_000;
                return List.of(first, second, millis < 20_000 ? "in time" : millis, "halted".equals(stored().get("state")));""", "Feeds");
    }

    // blueprint-test: R11-5.replaced-connections-do-not-pile-up
    @Test
    void replacedConnectionsDoNotPileUp() {
        wired("[[true, true, true, true, true], true]", """
                beans();
                append("/row/1", "test.row.a", map("n", 1));
                AtomicBoolean over = new AtomicBoolean();
                AtomicLong loaded = new AtomicLong();
                List<Thread> callers = new ArrayList<>();
                for (int n = 0; n < 60; n++) {
                    callers.add(Thread.startVirtualThread(() -> {
                        while (!over.get()) {
                            try {
                                store().load("/row/1");
                                loaded.set(System.nanoTime());
                            } catch (RuntimeException silent) {
                                // the next call gets a new connection
                            }
                        }
                    }));
                }
                List<Object> again = new ArrayList<>();
                for (int round = 0; round < 5; round++) {
                    until(500, () -> false);
                    ((Runnable) input.get("mute")).run();
                    until(200, () -> false);
                    long muted = System.nanoTime();
                    again.add(until(30_000, () -> loaded.get() > muted));
                    ((Runnable) input.get("cut")).run();
                }
                over.set(true);
                for (Thread caller : callers) {
                    caller.join();
                }
                until(30_000, () -> false);
                return List.of(again, ((java.util.function.Supplier<Integer>) input.get("sessions")).get() <= 10);""");
    }

    // blueprint-test: R11-5.read-only-server-is-left
    @Test
    void readOnlyServerIsLeft() {
        try (Stores stores = Stores.fresh(true)) {
            Runnable readOnly = () -> stores.sql("ALTER DATABASE " + stores.name + " SET default_transaction_read_only = on",
                    "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()");
            Runnable writable = () -> stores.sql("SET default_transaction_read_only = off", "ALTER DATABASE " + stores.name + " RESET default_transaction_read_only");
            Drivers.answers(app(), stores.env(), Map.of("readOnly", readOnly, "writable", writable), "[['transient', 'transient', 'transient', 'transient'], true, 'answered']",
                    PostgresStoreTest.TIMED + """
                    beans();
                    append("/row/0", "test.row.a", map("n", 0));
                    ((Runnable) input.get("readOnly")).run();
                    List<Object> during = new ArrayList<>();
                    for (int n = 0; n < 4; n++) {
                        int of = n;
                        until(100, () -> false);
                        during.add(Timed.call(0, 19_000, () -> append("/a/" + of, "test.row.a", map("n", of))));
                    }
                    ((Runnable) input.get("writable")).run();
                    AtomicInteger n = new AtomicInteger();
                    Callable<Object> next = () -> append("/b/" + n.incrementAndGet(), "test.row.a", map("n", 1));
                    boolean stored = until(60_000, () -> "answered".equals(Timed.call(0, 60_000, next)));
                    return List.of(during, stored, Timed.call(0, 60_000, next));""");
        }
    }

    // blueprint-test: R11-5.long-schema-change-is-completed
    @Test
    @Tag("full")
    void longSchemaChangeIsCompleted() {
        try (Stores stores = Stores.fresh(true)) {
            GeneratedApp app = app();
            app.ask(stores.env(), Map.of(), "positions();\nfor (int n = 1; n <= 3; n++) append(\"/row/1\", \"test.row.a\", map(\"n\", n));\nreturn 1;");
            String index = "SELECT count(*) FROM pg_indexes WHERE indexdef LIKE '%gin%' AND tablename = 'eventstore'";
            String name = stores.rows("SELECT indexname FROM pg_indexes WHERE indexdef LIKE '%gin%' AND tablename = 'eventstore'").getFirst().getFirst();
            stores.sql("DROP INDEX " + name, "CREATE FUNCTION slow() RETURNS event_trigger LANGUAGE plpgsql AS $$BEGIN PERFORM pg_sleep(25); END$$",
                    "CREATE EVENT TRIGGER slow ON ddl_command_end EXECUTE FUNCTION slow()");
            Map<String, String> env = stores.env();
            env.put("APP_ROLE", "all");
            long start = System.nanoTime();
            try (RunningApp booted = app.start(env)) {
                Wait.until(120, () -> "the app is not up:\n" + booted.output(), () -> booted.output().contains("worker runs"));
                assertThat((System.nanoTime() - start) / 1_000_000_000).isLessThan(120);
                assertThat(stores.rows(index).getFirst().getFirst()).isEqualTo("1");
                assertThat(booted.alive()).isTrue();
            }
        }
    }

    // ---- defaults of the database and a newer release -------------------------------------------------------

    // blueprint-test: R11-8.other-isolation-default-of-the-database
    @Test
    void otherIsolationDefaultOfTheDatabase() throws InterruptedException {
        try (Stores stores = Stores.fresh(true)) {
            stores.sql("ALTER DATABASE " + stores.name + " SET default_transaction_isolation = 'repeatable read'");
            GeneratedApp app = app();
            app.ask(stores.env(), Map.of(), "beans();\nreturn 1;");
            CountDownLatch both = new CountDownLatch(2);
            AtomicInteger won = new AtomicInteger();
            Set<Throwable> broken = ConcurrentHashMap.newKeySet();
            List<Thread> writers = new ArrayList<>();
            for (String name : List.of("a", "b")) {
                writers.add(Thread.ofPlatform().start(() -> {
                    try {
                        Object passed = app.ask(stores.env(), Map.of("name", name, "both", both), """
                                beans();
                                var both = (CountDownLatch) input.get("both");
                                both.countDown();
                                both.await();
                                int won = 0;
                                for (int n = 0; n < 150; n++) {
                                    append("/own/" + input.get("name") + n, "test.row.b", map("n", n));
                                    String seat = "/seat/" + n;
                                    try {
                                        client().write(List.of(new com.opencqrs.esdb.client.EventCandidate("https://it", seat, "test.row.a",
                                                Map.of("payload", Map.of("n", n), Write.META, Map.of()))), List.of(new com.opencqrs.esdb.client.Precondition.SubjectIsPristine(seat)));
                                        won++;
                                    } catch (RuntimeException refused) {
                                        if (!Store.lostRace(refused)) {
                                            throw refused;
                                        }
                                    }
                                }
                                return won;""");
                        won.addAndGet(((Number) passed).intValue());
                    } catch (Throwable thrown) {
                        broken.add(thrown);
                    }
                }));
            }
            for (Thread writer : writers) {
                writer.join();
            }
            assertThat(broken).isEmpty();
            assertThat(won).hasValue(150);
            assertThat(stores.rows("SELECT count(*) FROM eventstore WHERE type = 'test.row.a'").getFirst().getFirst()).isEqualTo("150");
            assertThat(app.ops(stores.env(), "verify").code()).isZero();
        }
    }

    // blueprint-test: R10-22.added-column-disturbs-no-running-app
    @Test
    void addedColumnDisturbsNoRunningApp() {
        try (Stores stores = Stores.fresh(true)) {
            Map<String, String> env = stores.env();
            BrokenWire wire = BrokenWire.before(env);
            List<String> refused = new java.util.concurrent.CopyOnWriteArrayList<>();
            // The driver itself repeats a read that the server refused so, and no log tells of it.
            wire.answered = text -> {
                if (text.contains("C0A000")) {
                    refused.add("cached plan must not change result type");
                }
            };
            try (wire) {
                Drivers.answers(app(), env, Map.of("add", (Runnable) () -> stores.sql("ALTER TABLE eventstore ADD COLUMN later TEXT")),
                        "[true, [[1]], true, 0]", """
                        scene();
                        var lines = logged(null);
                        put(1, "one");
                        follow(new Numbered());
                        boolean first = quiet(1);
                        class Reads {
                            Set<Object> many() throws Exception {
                                Set<Object> seen = ConcurrentHashMap.newKeySet();
                                List<Thread> readers = new ArrayList<>();
                                for (int i = 0; i < 60; i++) {
                                    readers.add(Thread.startVirtualThread(() -> {
                                        try {
                                            seen.add(store().load("/row/one").stream().map(event -> event.payload().get("n")).toList());
                                        } catch (Throwable failure) {
                                            seen.add(Failure.describe(failure));
                                        }
                                    }));
                                }
                                for (Thread reader : readers) {
                                    reader.join();
                                }
                                return seen;
                            }
                        }
                        Reads reads = new Reads();
                        for (int i = 0; i < 5; i++) {
                            reads.many();
                        }
                        ((Runnable) input.get("add")).run();
                        Set<Object> after = reads.many();
                        put(2);
                        boolean second = quiet(2);
                        return List.of(first, after, second, lines.stream().filter(line -> line.contains("retries") || line.contains("reads again")).count());""", "Feeds");
            }
            assertThat(refused).isEmpty();
        }
    }

    // ---- the queue and the pages ----------------------------------------------------------------------------

    // blueprint-test: R11-11.wait-in-the-queue-counts
    @Test
    @Tag("full")
    void waitInTheQueueCounts() throws Exception {
        try (Stores stores = Stores.fresh(true)) {
            GeneratedApp app = GeneratedApp.of("todo", true);
            app.ask(stores.env(), Map.of(), "positions();\nreturn 1;");
            Map<String, String> env = stores.env();
            env.put("APP_ROLE", "api");
            try (RunningApp api = app.start(env).ready()) {
                Connection lock = locked(stores, "SELECT pg_advisory_xact_lock(4711)");
                List<String> answers = new java.util.concurrent.CopyOnWriteArrayList<>();
                List<Thread> callers = new ArrayList<>();
                long start = System.nanoTime();
                for (int n = 0; n < 9; n++) {
                    int of = n;
                    callers.add(Thread.ofPlatform().start(() -> {
                        RunningApp.Answer answer = api.post("/tasks/add-task", Map.of("title", "T" + of));
                        answers.add(answer.status() + " " + (answer.status() == 200 ? "" : answer.errorCode()));
                    }));
                    Wait.pause(n == 0 ? 1_000 : 0);
                }
                for (Thread caller : callers) {
                    caller.join();
                }
                long seconds = (System.nanoTime() - start) / 1_000_000_000;
                lock.rollback();
                lock.close();
                assertThat(answers).hasSize(9).containsOnly("503 STORE_UNAVAILABLE");
                assertThat(seconds).isBetween(19L, 34L);
                assertThat(api.post("/tasks/add-task", Map.of("title", "later")).status()).isEqualTo(200);
                assertThat(stores.rows("SELECT count(*) FROM eventstore WHERE type LIKE '%task-added'").getFirst().getFirst()).isEqualTo("1");
            }
        }
    }

    // blueprint-test: R11-21.feed-page-ends-at-its-size
    @Test
    void feedPageEndsAtItsSize() {
        try (Stores stores = Stores.fresh(true)) {
            Drivers.answers(app(), stores.env(), Map.of(), "[[1, 9, 0], [2, 5, 1], [3, 5, 1], [4, 5, 3], [5, 0, 3]]", """
                    beans();
                    int[] sizes = {9, 5, 5, 5, 0};
                    for (int n = 1; n <= 5; n++) {
                        append("/row/" + n, "test.row.a", map("n", n, "text", "x".repeat(sizes[n - 1] * 1_048_576)));
                    }
                    var sql = sql().createStatement();
                    List<Object> seen = new ArrayList<>();
                    var feed = store().observe(null);
                    while (seen.size() < 5) {
                        // What is marked was read after the event before it was handed over.
                        var event = feed.next();
                        Map<String, Object> payload = event.payload();
                        seen.add(List.of(payload.get("n"), ((String) payload.get("text")).length() / 1_048_576, payload.getOrDefault("marked", 0)));
                        sql.execute("UPDATE eventstore SET data = jsonb_set(data, '{payload,marked}', '" + payload.get("n") + "') WHERE id > " + event.id());
                    }
                    feed.close();
                    return seen;""");
        }
    }
}
