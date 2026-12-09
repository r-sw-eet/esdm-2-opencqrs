package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The PostgreSQL event store of a generated app on a real server: appends, silence, schema changes, connections. */
class PostgresStoreTest {

    private static final String APPEND = "eventstore_append_batch_v1";

    private static GeneratedApp app() {
        return GeneratedApp.of("library", true);
    }

    private static void asks(String expected, String body, String... kits) {
        Drivers.fresh(app(), expected, body, kits);
    }

    /** The app reaches the store through a wire; {@code input.url} is the way around it. */
    private static void wired(String query, List<String> plan, String expected, String body) {
        try (Stores stores = Stores.fresh(true)) {
            int port = Integer.parseInt(stores.env().get("POSTGRES_URL").replaceAll(".*:(\\d+)/.*", "$1"));
            try (BrokenWire wire = BrokenWire.postgres(port, query, plan, null)) {
                Map<String, String> env = stores.env();
                String plain = env.get("POSTGRES_URL");
                env.put("POSTGRES_URL", plain.replace(":" + port, ":" + wire.port()));
                Map<String, Object> control = Map.of(
                        "silent", (java.util.function.Consumer<Boolean>) on -> wire.silent = on,
                        "plan", (java.util.function.Consumer<String[]>) wire::plan,
                        "sent", (java.util.function.Supplier<Integer>) wire.sent::get,
                        "requests", (java.util.function.Supplier<Integer>) wire.requests::get,
                        "url", plain);
                Drivers.answers(app(), env, control, expected, """
                        var silent = (java.util.function.Consumer<Boolean>) input.get("silent");
                        var plan = (java.util.function.Consumer<String[]>) input.get("plan");
                        var sent = (java.util.function.Supplier<Integer>) input.get("sent");
                        """ + TIMED + body);
            }
        }
    }

    static final String TIMED = """
            class Timed {
                /** The kind of the failure and whether it came in its time, or "answered". */
                static Object call(long from, long to, Callable<?> call) {
                    long start = System.nanoTime();
                    String kind;
                    try {
                        call.call();
                        kind = "answered";
                    } catch (Throwable failure) {
                        kind = Failure.misconfigured(failure) ? "misconfigured" : Failure.classify(failure).name().toLowerCase(Locale.ROOT);
                    }
                    long millis = (System.nanoTime() - start) / 1_000_000;
                    return millis >= from && millis <= to ? kind : kind + " after " + millis + " ms";
                }
            }
            """;

    // ---- appends ---------------------------------------------------------------------------------------------

    private static String mixed(int appends, int commits) {
        return """
                beans();
                int appends = %d;
                var listener = sql();
                listener.createStatement().execute("LISTEN eventstore");
                var notifications = listener.unwrap(org.postgresql.PGConnection.class);
                Map<String, AtomicInteger> seen = new ConcurrentHashMap<>();
                CountDownLatch go = new CountDownLatch(1);
                List<Thread> writers = new ArrayList<>();
                for (int n = 0; n < appends; n++) {
                    int of = n;
                    String kind = n < 8 ? "create" : n == 8 ? "broken" : "plain";
                    writers.add(Thread.startVirtualThread(() -> {
                        String subject = kind.equals("create") ? "/row/one" : "/row/" + of;
                        var event = new com.opencqrs.esdb.client.EventCandidate("https://it", subject, "test.row.a",
                                Map.of("payload", Map.of("n", kind.equals("broken") ? "a\\0b" : "" + of), Write.META, Map.of("correlationid", "c")));
                        String result;
                        try {
                            go.await();
                            client().write(List.of(event), kind.equals("create") ? List.of(new com.opencqrs.esdb.client.Precondition.SubjectIsPristine(subject)) : List.of());
                            result = "stored";
                        } catch (Throwable refused) {
                            result = Store.lostRace(refused) ? "conflict" : Failure.classify(refused).name();
                        }
                        seen.computeIfAbsent(kind + " " + result, none -> new AtomicInteger()).incrementAndGet();
                    }));
                }
                until(300, () -> false);
                go.countDown();
                for (Thread writer : writers) {
                    writer.join();
                }
                int commits = 0;
                for (var batch = notifications.getNotifications(1_000); batch != null && batch.length > 0; batch = notifications.getNotifications(1_000)) {
                    commits += batch.length;
                }
                Map<String, Object> chain = Schema.verify(sql());
                return List.of(seen, commits <= %d ? "shared" : commits, store().recent(1_000).size() == appends - 8, chain.get("intact"));""".formatted(appends, commits);
    }

    // blueprint-test: S3-store.appends-share-transactions
    @Test
    void appendsShareTransactions() {
        asks("[{'create stored': 1, 'create conflict': 7, 'broken FATAL': 1, 'plain stored': 55}, 'shared', true, true]", mixed(64, 32));
    }

    // blueprint-test: S3-store.appends-hold-under-load
    @Test
    @Tag("full")
    void appendsHoldUnderLoad() {
        asks("[{'create stored': 1, 'create conflict': 7, 'broken FATAL': 1, 'plain stored': 311}, 'shared', true, true]", mixed(320, 80));
    }

    // blueprint-test: S3-store.lost-answer-is-not-sent-again
    @Test
    void lostAnswerIsNotSentAgain() {
        wired(APPEND, List.of(), "[['answered', 'transient', 'transient'], 'answered', [1, 1, 1, 1]]", """
                beans();
                // The first append holds the lock for a moment, so the other two queue behind it and share a batch.
                plan.accept(new String[] {"", "lost"});
                var lock = java.sql.DriverManager.getConnection((String) input.get("url"), "app", "app");
                lock.setAutoCommit(false);
                lock.createStatement().execute("SELECT pg_advisory_xact_lock(" + Store.APPEND_LOCK + ")");
                List<Object> got = new CopyOnWriteArrayList<>(List.of("", "", ""));
                List<Thread> writers = new ArrayList<>();
                for (int n = 0; n < 3; n++) {
                    int of = n;
                    writers.add(Thread.startVirtualThread(() -> got.set(of, Timed.call(0, 30_000, () -> append("/row/" + of, "test.row.a", map("n", of))))));
                    until(300, () -> false);
                }
                lock.rollback();
                for (Thread writer : writers) {
                    writer.join();
                }
                Object next = Timed.call(0, 30_000, () -> append("/row/3", "test.row.a", map("n", 3)));
                List<Object> stored = new ArrayList<>();
                for (int n = 0; n < 4; n++) {
                    stored.add(store().load("/row/" + n).size());
                }
                return List.of(got, next, stored);""");
    }

    // blueprint-test: S3-store.answer-after-a-broken-one-is-whole
    @Test
    void answerAfterABrokenOneIsWhole() {
        wired("eventstore", List.of(), "[['transient', [1, 2, 3]], ['transient', [1, 2, 3]], ['transient', [1, 2, 3]], ['transient', 3], ['transient', 3], ['transient', 'stored']]", """
                beans();
                for (int n = 1; n <= 3; n++) {
                    append("/row/1", "test.row.a", map("n", n));
                }
                java.util.function.Function<List<Subscription.Event>, Object> numbers = events -> events.stream().map(event -> event.payload().get("n")).toList();
                Map<String, Callable<Object>> calls = new LinkedHashMap<>();
                calls.put("load", () -> numbers.apply(store().load("/row/1")));
                calls.put("feed", () -> {
                    var feed = store().observe(null);
                    try {
                        return numbers.apply(List.of(feed.next(), feed.next(), feed.next()));
                    } finally {
                        feed.close();
                    }
                });
                calls.put("boundary", () -> numbers.apply(store().query(List.of(new Store.Clause("test.row.a", Map.of())))));
                calls.put("recent", () -> store().recent(10).size());
                calls.put("head", () -> store().head());
                calls.put("append", () -> append("/row/2", "test.row.a", map("n", 4)) > 3 ? "stored" : "lost");
                List<Object> out = new ArrayList<>();
                for (Callable<Object> call : calls.values()) {
                    plan.accept(new String[] {"cut"});
                    Object broken = Timed.call(0, 30_000, call);
                    out.add(List.of(broken, call.call()));
                }
                return out;""");
    }

    // blueprint-test: S5.postgres-append-is-one-round-trip
    @Test
    void postgresAppendIsOneRoundTrip() {
        wired(APPEND, List.of(), "[1, true]", """
                beans();
                for (int n = 0; n < 10; n++) {
                    append("/row/1", "test.row.a", map("n", n));
                }
                int before = sent.get();
                append("/row/1", "test.row.a", map("n", 10));
                int messages = sent.get() - before;
                var source = sql().createStatement().executeQuery("SELECT prosrc FROM pg_proc WHERE proname = 'eventstore_append_batch_v1'");
                source.next();
                String text = source.getString(1);
                int lock = text.indexOf("pg_advisory_xact_lock");
                int insert = text.indexOf("eventstore_append_v1");
                int notify = text.indexOf("pg_notify");
                return List.of(messages, lock >= 0 && lock < insert && insert < notify);""");
    }

    // blueprint-test: S5.append-wakes-an-idle-feed
    @Test
    void appendWakesAnIdleFeed() {
        GeneratedApp seldom = GeneratedApp.patched("library", true,
                new GeneratedApp.Edit("support/Store.java", "POLL_INTERVAL_MS = 2_000", "POLL_INTERVAL_MS = 600_000"));
        Drivers.fresh(seldom, "[true, [true, true, true, true, true]]", """
                scene();
                follow(new Numbered());
                var sql = sql();
                boolean listens = until(10_000, () -> {
                    var found = sql.createStatement().executeQuery("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND query = 'LISTEN eventstore'");
                    found.next();
                    return found.getInt(1) == 1;
                });
                rest(500);
                List<Object> out = new ArrayList<>();
                for (int n = 1; n <= 5; n++) {
                    int of = n;
                    rest(300);
                    put(n);
                    out.add(until(30_000, () -> handled.contains(of)));
                }
                return List.of(listens, out);""", "Feeds");
    }

    // blueprint-test: P1001-2.postgres-feed-waits-for-open-transactions
    @Test
    void postgresFeedWaitsForOpenTransactions() {
        asks("[true, 96, true, true]", """
                scene();
                List<Long> order = new CopyOnWriteArrayList<>();
                Numbered rows = new Numbered();
                rows.key = raw -> {
                    order.add(raw.position());
                    return raw.subject();
                };
                follow(rows);
                var slow = sql();
                slow.setAutoCommit(false);
                List<Thread> writers = new ArrayList<>();
                for (int w = 0; w < 16; w++) {
                    int writer = w;
                    writers.add(Thread.startVirtualThread(() -> {
                        try {
                            for (int n = 0; n < 6; n++) {
                                if (writer == 0 && n == 2) {
                                    var call = slow.prepareStatement("SELECT eventstore_append_batch_v1(?::jsonb, ?)");
                                    call.setString(1, JSON.writeValueAsString(List.of(map("preconditions", List.of(), "events", List.of(map("source", "https://it",
                                            "subject", "/row/slow", "type", A, "data", map("payload", map("n", 1), "nimbusMeta", map())))))));
                                    call.setLong(2, Store.APPEND_LOCK);
                                    call.execute();
                                    Thread.sleep(1_000);
                                    slow.commit();
                                } else {
                                    append("/row/" + writer, A, map("n", n));
                                }
                            }
                        } catch (Exception e) {
                            throw Failure.rethrow(e);
                        }
                    }));
                }
                for (Thread writer : writers) {
                    writer.join();
                }
                long head = store().head();
                boolean quiet = until(20_000, () -> Long.valueOf(head).equals(((Number) Optional.ofNullable(stored().get("position")).orElse(0)).longValue()));
                return List.of(quiet, handled.size(), order.equals(order.stream().sorted().toList()), new HashSet<>(order).size() == 96);""", "Feeds");
    }

    // blueprint-test: R8-11.null-correlation-is-none
    @Test
    void nullCorrelationIsNone() {
        asks("[200, false, false, false]", """
                env.put("DEV_CONSOLE", "true");
                web();
                positions();
                append("/fine/f1", "library.fine.fine-charged", map("id", "f1", "loanId", "l1", "readerId", "r1", "amount", 200, "status", "open"), map());
                var loaded = store().load("/fine/f1").getFirst();
                Answered rows = get("/_dev/events");
                return List.of(rows.status(), loaded.meta().containsKey("correlationid"), String.valueOf(loaded.meta()).contains("null"),
                        JSON.writeValueAsString(rows.body()).contains("\\"null\\""));""");
    }

    // ---- errors and silence ----------------------------------------------------------------------------------

    // blueprint-test: S3-store.real-store-errors-are-classified
    @Test
    void realStoreErrorsAreClassified() {
        asks("['fatal', 'fatal', 'misconfigured', 'misconfigured', 'misconfigured', 'transient']", TIMED + """
                beans();
                String url = env.get("POSTGRES_URL");
                var sql = sql();
                List<Object> out = new ArrayList<>();
                out.add(Timed.call(0, 9_000, () -> sql.createStatement().execute("SELECT 'a'::text::integer")));
                out.add(Timed.call(0, 9_000, () -> sql.createStatement().execute("INSERT INTO eventstore (subject) VALUES (NULL)")));
                out.add(Timed.call(0, 9_000, () -> java.sql.DriverManager.getConnection(url, "app", "wrong")));
                out.add(Timed.call(0, 9_000, () -> java.sql.DriverManager.getConnection(url + "_gone", "app", "app")));
                out.add(Timed.call(0, 9_000, () -> sql.createStatement().execute("SELECT * FROM nowhere")));
                var pid = sql.createStatement().executeQuery("SELECT pg_backend_pid()");
                pid.next();
                int id = pid.getInt(1);
                Thread.startVirtualThread(() -> {
                    try {
                        Thread.sleep(500);
                        sql().createStatement().execute("SELECT pg_terminate_backend(" + id + ")");
                    } catch (Exception e) {
                        throw Failure.rethrow(e);
                    }
                });
                out.add(Timed.call(0, 9_000, () -> sql.createStatement().execute("SELECT pg_sleep(20)")));
                return out;""");
    }

    // blueprint-test: S4.silent-postgres-ends-the-call
    @Test
    void silentPostgresEndsTheCall() {
        String kinds = "'transient', ".repeat(8).replaceAll(", $", "");
        wired("never", List.of(), "[[" + kinds + "], [3, 3, 3, 1, 3, true, true]]", """
                beans();
                for (int n = 1; n <= 3; n++) {
                    append("/row/1", "test.row.a", map("n", n));
                }
                Callable<Object> append = () -> append("/row/2", "test.row.a", map("n", 1));
                // One feed opens before the silence: it reads its next page in it.
                Map<String, Callable<Object>> calls = new LinkedHashMap<>();
                calls.put("feed", () -> store().observe(null));
                calls.put("load", () -> store().load("/row/1").size());
                calls.put("head", () -> store().head());
                calls.put("boundary", () -> store().query(List.of(new Store.Clause("test.row.a", Map.of()))).size());
                calls.put("recent", () -> store().recent(3).size());
                calls.put("probe", () -> store().probe());
                calls.put("verify", () -> Store.verify(new Store.Login(env.get("POSTGRES_URL"), "app", "app")));
                calls.put("append", append);
                silent.accept(true);
                Map<String, Object> got = new ConcurrentHashMap<>();
                List<Thread> threads = new ArrayList<>();
                calls.forEach((name, call) -> threads.add(Thread.startVirtualThread(() ->
                        got.put(name, name.equals("append") ? Timed.call(9_900, 35_000, call) : Timed.call(name.equals("verify") ? 4_900 : 9_900, 19_000, call)))));
                for (Thread thread : threads) {
                    thread.join();
                }
                silent.accept(false);
                List<Object> after = new ArrayList<>();
                after.add(store().load("/row/1").size());
                after.add(store().query(List.of(new Store.Clause("test.row.a", Map.of()))).stream().filter(event -> event.subject().equals("/row/1")).count());
                after.add(store().recent(3).size());
                after.add(append("/row/3", "test.row.a", map("n", 1)) > 3 ? 1 : 0);
                var feed = store().observe(null);
                int read = 0;
                while (read < 3 && feed.next() != null) {
                    read++;
                }
                feed.close();
                after.add(read);
                after.add(store().probe());
                after.add(store().head() > 3);
                return List.of(calls.keySet().stream().map(got::get).toList(), after);""");
    }

    // blueprint-test: S4.append-waits-for-the-lock-up-to-20-seconds
    @Test
    @Tag("full")
    void appendWaitsForTheLockUpTo20Seconds() {
        asks("['answered', 'transient']", TIMED + """
                beans();
                List<Object> out = new ArrayList<>();
                for (int seconds : List.of(13, 60)) {
                    var lock = sql();
                    lock.setAutoCommit(false);
                    lock.createStatement().execute("SELECT pg_advisory_xact_lock(" + Store.APPEND_LOCK + ")");
                    Thread.startVirtualThread(() -> {
                        try {
                            Thread.sleep(seconds * 1_000L);
                            lock.rollback();
                        } catch (Exception e) {
                            throw Failure.rethrow(e);
                        }
                    });
                    out.add(Timed.call(seconds == 13 ? 12_500 : 19_900, seconds == 13 ? 19_900 : 35_000, () -> append("/row/" + seconds, "test.row.a", map("n", 1))));
                }
                return out;""");
    }

    // blueprint-test: S4.silent-postgres-ends-the-schema-change
    @Test
    void silentPostgresEndsTheSchemaChange() {
        wired("CREATE TABLE", List.of("silence"), "['transient', 1]", """
                Store store = storeAt(env.get("POSTGRES_URL"), "app:app");
                Object first = Timed.call(19_900, 35_000, () -> {
                    store.prepare();
                    return 1;
                });
                silent.accept(false);
                beans();
                return List.of(first, append("/row/1", "test.row.a", map("n", 1)));""");
    }

    // blueprint-test: R8-14.idle-transaction-loses-the-append-lock
    @Test
    void idleTransactionLosesTheAppendLock() {
        try (Stores stores = Stores.fresh(true)) {
            GeneratedApp app = app();
            Map<String, String> env = stores.env();
            env.put("APP_ROLE", "all");
            try (RunningApp other = app.start(env).ready()) {
                Drivers.answers(app, stores.env(), Map.of("post", (java.util.function.Supplier<Object>) () -> {
                    long start = System.nanoTime();
                    int status = other.post("/fines/charge-fine", Map.of("loanId", "l1", "readerId", "r1", "amount", 200)).status();
                    long millis = (System.nanoTime() - start) / 1_000_000;
                    return status / 100 == 2 && millis >= 4_000 && millis < 20_000 ? "stored" : status + " after " + millis + " ms";
                }), "['stored', true]", """
                        beans();
                        append("/row/1", "test.row.a", map("n", 1));
                        var idle = bean(Store.Login.class).open(Store.WRITE_DEADLINE_MS);
                        idle.setAutoCommit(false);
                        idle.createStatement().execute("SELECT pg_advisory_xact_lock(" + Store.APPEND_LOCK + ")");
                        Object stored = ((java.util.function.Supplier<?>) input.get("post")).get();
                        boolean next = append("/row/1", "test.row.a", map("n", 2)) > 0;
                        return List.of(stored, next);""");
            }
        }
    }

    // ---- the schema ------------------------------------------------------------------------------------------

    // blueprint-test: R8-6.complete-schema-is-left-alone
    @Test
    void completeSchemaIsLeftAlone() {
        asks("['answered', 'answered']", TIMED + """
                beans();
                var reader = sql();
                reader.setAutoCommit(false);
                reader.createStatement().execute("LOCK TABLE eventstore IN ACCESS SHARE MODE");
                AtomicReference<Object> schema = new AtomicReference<>();
                Thread making = Thread.startVirtualThread(() -> schema.set(Timed.call(0, 2_000, () -> {
                    store().prepare();
                    return 1;
                })));
                until(300, () -> false);
                Object append = Timed.call(0, 1_000, () -> append("/row/1", "test.row.a", map("n", 1)));
                making.join();
                return List.of(schema.get(), append);""");
    }

    // blueprint-test: R8-6.schema-change-gives-way
    @Test
    void schemaChangeGivesWay() {
        asks("['transient', 'answered', 0, 'answered', 1]", TIMED + """
                beans();
                var sql = sql().createStatement();
                // Another trigger of this release's name is what an older boot lacked; its change needs the table.
                sql.execute("CREATE FUNCTION eventstore_hash_chain() RETURNS trigger AS $$ BEGIN RETURN NEW; END $$ LANGUAGE plpgsql");
                sql.execute("CREATE TRIGGER eventstore_hash_chain BEFORE INSERT ON eventstore FOR EACH ROW EXECUTE FUNCTION eventstore_hash_chain()");
                Callable<Integer> made = () -> {
                    var count = sql.executeQuery("SELECT count(*) FROM pg_trigger WHERE tgname = 'eventstore_hash_chain'");
                    count.next();
                    return 1 - count.getInt(1);
                };
                var reader = sql();
                reader.setAutoCommit(false);
                reader.createStatement().execute("LOCK TABLE eventstore IN ACCESS SHARE MODE");
                AtomicReference<Object> schema = new AtomicReference<>();
                Thread making = Thread.startVirtualThread(() -> schema.set(Timed.call(0, 5_000, () -> {
                    store().prepare();
                    return 1;
                })));
                until(300, () -> false);
                Object append = Timed.call(0, 4_000, () -> append("/row/1", "test.row.a", map("n", 1)));
                making.join();
                int before = made.call();
                reader.rollback();
                Object second = Timed.call(0, 5_000, () -> {
                    store().prepare();
                    return 1;
                });
                return List.of(schema.get(), append, before, second, made.call());""");
    }

    // blueprint-test: R8-6.probe-changes-nothing
    @Test
    void probeChangesNothing() {
        asks("['misconfigured', 0, 'answered']", TIMED + """
                Store store = storeAt(env.get("POSTGRES_URL"), "app:app");
                var sql = sql();
                Object empty = Timed.call(0, 5_000, () -> store.probe());
                var count = sql.createStatement().executeQuery("SELECT (SELECT count(*) FROM pg_class WHERE relnamespace = 'public'::regnamespace)"
                        + " + (SELECT count(*) FROM pg_proc WHERE pronamespace = 'public'::regnamespace)");
                count.next();
                int made = count.getInt(1);
                store.prepare();
                sql.setAutoCommit(false);
                sql.createStatement().execute("LOCK TABLE eventstore IN ACCESS SHARE MODE");
                return List.of(empty, made, Timed.call(0, 1_000, () -> store.probe()));""");
    }

    // blueprint-test: R8-6.conflict-is-found-before-any-change
    @Test
    void conflictIsFoundBeforeAnyChange() {
        asks("['misconfigured', true]", TIMED + """
                beans();
                var sql = sql().createStatement();
                sql.execute("ALTER TABLE eventstore DROP COLUMN hash_version");
                sql.execute("DROP TRIGGER eventstore_hash_chain_v1 ON eventstore");
                sql.execute("DROP INDEX eventstore_payload");
                sql.execute("CREATE TABLE other (a TEXT)");
                sql.execute("CREATE INDEX eventstore_payload ON other (a)");
                Callable<String> shape = () -> {
                    var found = sql.executeQuery("SELECT string_agg(name, ',' ORDER BY name) FROM (SELECT attname::text AS name FROM pg_attribute WHERE attrelid = 'eventstore'::regclass"
                            + " UNION ALL SELECT tgname::text FROM pg_trigger WHERE tgrelid = 'eventstore'::regclass) all_names");
                    found.next();
                    return found.getString(1);
                };
                String before = shape.call();
                Object made = Timed.call(0, 5_000, () -> {
                    store().prepare();
                    return 1;
                });
                return List.of(made, before.equals(shape.call()));""");
    }

    // ---- connections -----------------------------------------------------------------------------------------

    // blueprint-test: S4.feeds-share-three-connections
    @Test
    void feedsShareThreeConnections() {
        try (Stores stores = Stores.fresh(true)) {
            GeneratedApp app = app();
            app.ask(stores.env(), Map.of(), "beans();\nreturn 1;");
            Map<String, String> env = stores.env();
            env.put("APP_ROLE", "worker");
            try (RunningApp worker = app.start(env)) {
                worker.awaitOutput("worker runs 11 subscriptions", 60);
                Wait.pause(3_000);
                String connections = "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()";
                int idle = Integer.parseInt(stores.rows(connections).getFirst().getFirst());
                assertThat(idle).isLessThanOrEqualTo(10 + 3 + 1);
                stores.sql("INSERT INTO eventstore (source, subject, type, data, playhead) VALUES ('s', '/row/1', 'test.row.a', '{\"payload\": {}}', 1)",
                        "NOTIFY eventstore");
                long head = Long.parseLong(stores.rows("SELECT max(id) FROM eventstore").getFirst().getFirst());
                var rows = stores.database.getCollection("subscriptions");
                Wait.until(30, () -> "a subscription is behind", () -> rows.countDocuments(new org.bson.Document("position", head)) == 11);
                assertThat(Integer.parseInt(stores.rows(connections).getFirst().getFirst())).isLessThanOrEqualTo(10 + 3 + 1);
            }
        }
    }
}
