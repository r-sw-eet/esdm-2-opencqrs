package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/** The emitted PostgreSQL store and client against a real PostgreSQL 17: SQL states classified, the boundary guard. */
class PostgresStoreTest {

    private static final String NAME = "w3-opencqrs-t-pg";
    private static final int PORT = Containers.freePort();

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import t.store.PostgresEventStoreClient;
            import com.opencqrs.esdb.client.*;
            import java.time.Duration;
            import java.util.*;
            import java.util.concurrent.*;
            import javax.sql.DataSource;
            import tools.jackson.databind.json.JsonMapper;
            public final class Drive {
                private static final JsonMapper JSON = JsonMapper.builder().build();
                public static PostgresEventStoreClient client(DataSource dataSource) {
                    return new PostgresEventStoreClient(dataSource, JSON, Duration.ofMillis(50));
                }
                public static Store store(DataSource dataSource) {
                    return new Store(dataSource, JSON);
                }
                public static EventCandidate event(String subject, String type, Map<String, Object> payload) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("payload", payload);
                    data.put("nimbusMeta", Map.of());
                    return new EventCandidate("https://t.io", subject, type, data);
                }
                public static List<Store.Clause> clauses(String type, String field, Object value) {
                    return List.of(new Store.Clause(type, Map.of(field, value)));
                }
                public static List<Precondition> populated(String subject) {
                    return List.of(new Precondition.SubjectIsPopulated(subject));
                }
                public static Throwable append(PostgresEventStoreClient client, List<EventCandidate> events,
                        List<Precondition> preconditions) {
                    try {
                        client.write(events, preconditions);
                        return null;
                    } catch (RuntimeException e) {
                        return e;
                    }
                }
                public static Throwable guarded(PostgresEventStoreClient client, EventCandidate event, Long after,
                        List<Store.Clause> clauses) {
                    return append(client, List.of(event), List.of(BoundaryGuard.guard(after, clauses)));
                }
                public static Map<String, Object> judged(Throwable failure) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("type", failure.getClass().getSimpleName());
                    out.put("store", String.valueOf(Store.classify(failure)));
                    out.put("rule", String.valueOf(Failure.classify(failure)));
                    out.put("lostRace", Store.lostRace(failure));
                    out.put("misconfigured", Failure.misconfigured(failure));
                    out.put("message", String.valueOf(failure.getMessage()));
                    return out;
                }
                // The framework maps every 409 of its client onto its concurrency error; the store's category decides.
                public static Throwable asFramework(Throwable failure) {
                    return new com.opencqrs.framework.client.ConcurrencyException("concurrency error", failure);
                }
                public static List<Throwable> race(PostgresEventStoreClient one, PostgresEventStoreClient two, Store reader,
                        String type, String field, Object value, String subject) throws Exception {
                    List<Store.Clause> clauses = clauses(type, field, value);
                    Long after = reader.head();
                    if (!reader.query(clauses).isEmpty()) {
                        throw new IllegalStateException("the instance is taken before the race");
                    }
                    CountDownLatch go = new CountDownLatch(1);
                    List<Throwable> results = new CopyOnWriteArrayList<>();
                    List<Thread> writers = new ArrayList<>();
                    int n = 0;
                    for (PostgresEventStoreClient client : List.of(one, two)) {
                        String own = subject + "-" + (n++);
                        writers.add(Thread.ofPlatform().start(() -> {
                            try {
                                go.await();
                            } catch (InterruptedException e) {
                                return;
                            }
                            Throwable failure = guarded(client, event(own, type, Map.of(field, value)), after, clauses);
                            results.add(failure == null ? new Done() : failure);
                        }));
                    }
                    go.countDown();
                    for (Thread writer : writers) {
                        writer.join(30_000);
                    }
                    return results;
                }
                public static Long head(Store store) {
                    return store.head();
                }
                public static int stored(Store store, List<Store.Clause> clauses) {
                    return store.query(clauses).size();
                }
                public static Map<String, Object> judgedSql(String state) {
                    return judged(new ClientException.TransportException("failed to append events",
                            new java.sql.SQLException("x", state)));
                }
                public static Throwable prepare(Store store) {
                    try {
                        store.prepare();
                        return null;
                    } catch (RuntimeException e) {
                        return e;
                    }
                }
                // Opens that many feeds at the head, appends one event, and gives each feed's millis to see it (or its failure).
                public static List<Object> feedsSee(Store store, PostgresEventStoreClient writer, int feeds) throws Exception {
                    long head = store.head() == null ? 0 : store.head();
                    List<Store.Feed> opened = new ArrayList<>();
                    List<CompletableFuture<Long>> seen = new ArrayList<>();
                    long[] appendedAt = new long[1];
                    for (int n = 0; n < feeds; n++) {
                        Store.Feed feed = store.observe(head);
                        opened.add(feed);
                        seen.add(CompletableFuture.supplyAsync(() -> {
                            try {
                                feed.next();
                                return (System.nanoTime() - appendedAt[0]) / 1_000_000;
                            } catch (Exception e) {
                                throw new CompletionException(e);
                            }
                        }, Executors.newVirtualThreadPerTaskExecutor()));
                    }
                    Thread.sleep(500);
                    appendedAt[0] = System.nanoTime();
                    writer.write(List.of(event("/pool/1", "io.t.pooled", Map.of("n", 1))), List.of());
                    List<Object> out = new ArrayList<>();
                    for (CompletableFuture<Long> one : seen) {
                        try {
                            out.add(one.get(5, TimeUnit.SECONDS));
                        } catch (TimeoutException starved) {
                            out.add("no event within 5 s");
                        } catch (ExecutionException e) {
                            out.add(String.valueOf(e.getCause()));
                        }
                    }
                    opened.forEach(Store.Feed::close);
                    return out;
                }
                public static Throwable observe(Store store) {
                    try {
                        store.observe(null).close();
                        return null;
                    } catch (RuntimeException e) {
                        return e;
                    }
                }
                public static Store hanging() {
                    javax.sql.DataSource never = (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(
                            Drive.class.getClassLoader(), new Class<?>[] {javax.sql.DataSource.class}, (proxy, method, args) -> {
                                Thread.sleep(Long.MAX_VALUE);
                                return null;
                            });
                    return new Store(never, JSON);
                }
                public static boolean outage(Throwable failure) {
                    return Failure.outage(failure);
                }
                // Writes that many single-event appends at once; each answer is null or its failure.
                public static List<Throwable> burst(PostgresEventStoreClient client, String prefix, int count) throws Exception {
                    CountDownLatch go = new CountDownLatch(1);
                    List<CompletableFuture<Throwable>> all = new ArrayList<>();
                    ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
                    for (int n = 0; n < count; n++) {
                        String subject = prefix + "/" + n;
                        List<Precondition> preconditions = n == 1
                                ? List.of(new Precondition.SubjectIsPopulated(prefix + "/never"))
                                : List.of(new Precondition.SubjectIsPristine(subject));
                        all.add(CompletableFuture.supplyAsync(() -> {
                            try {
                                go.await();
                            } catch (InterruptedException e) {
                                return e;
                            }
                            return append(client, List.of(event(subject, "io.t.burst", Map.of("n", subject))), preconditions);
                        }, threads));
                    }
                    go.countDown();
                    List<Throwable> out = new ArrayList<>();
                    for (CompletableFuture<Throwable> one : all) {
                        out.add(one.get(60, TimeUnit.SECONDS));
                    }
                    return out;
                }
                // Holds the store's append lock on its own connection for {@code millis}, then lets go.
                public static void holdAppendLock(DataSource dataSource, long millis) throws Exception {
                    try (java.sql.Connection connection = dataSource.getConnection();
                            java.sql.Statement statement = connection.createStatement()) {
                        statement.execute("SELECT pg_advisory_lock(4711)");
                        Thread.sleep(millis);
                        statement.execute("SELECT pg_advisory_unlock(4711)");
                    }
                }
                public static final class Done extends RuntimeException {}
            }
            """;

    private static String url;
    private static PGSimpleDataSource dataSource;
    private static InMemoryJava runtime;

    @BeforeAll
    static void start() throws SQLException {
        url = Containers.postgres(NAME, PORT);
        dataSource = dataSource(url, "app", "app");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(PostgresBootstrap.schema());
        }
        String schema = RuntimeHarness.generate(new OpenCqrsPostgresAdapter(), "todo").get("src/main/resources/schema.sql");
        runtime = RuntimeHarness.compile(true, Map.of("t.drive.Drive", DRIVE), Map.of("schema.sql", schema));
    }

    @AfterAll
    static void stop() {
        Containers.remove(NAME);
    }

    @BeforeEach
    void emptyStore() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE eventstore RESTART IDENTITY");
        }
    }

    private static PGSimpleDataSource dataSource(String url, String user, String password) {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(user);
        source.setPassword(password);
        source.setConnectTimeout(3);
        return source;
    }

    private static Object call(String method, Object... arguments) {
        return runtime.call("t.drive.Drive", method, arguments);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> judged(Throwable failure) {
        return (Map<String, Object>) call("judged", failure);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> judgedSql(String state) {
        return (Map<String, Object>) call("judgedSql", state);
    }

    private static SQLException sqlFailure(javax.sql.DataSource source, String sql) {
        try (Connection connection = source.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            return e;
        }
        throw new AssertionError(sql + " did not fail");
    }

    /** Catches a feed that calls itself open before any read went through, so a reconnect to a gone store read as a success. */
    @Test
    void aFeedIsOpenOnlyOnceTheStoreAnsweredARead() {
        assertThat(call("observe", call("store", dataSource))).as("the live store opens").isNull();
        PGSimpleDataSource gone = dataSource("jdbc:postgresql://127.0.0.1:" + Containers.freePort() + "/app", "app", "app");
        Throwable failure = (Throwable) call("observe", call("store", gone));
        assertThat(failure).as("opening a feed on a gone store fails at once").isNotNull();
        assertThat(call("outage", failure)).as("and only as an outage").isEqualTo(true);
    }

    /** Catches a feed read that waits without bound for a pooled connection while the store is gone, so it stays `running`. */
    @Test
    void aFeedReadThatGetsNoConnectionFailsAsAnOutageWithinItsDeadline() {
        long start = System.nanoTime();
        Throwable failure = (Throwable) call("observe", call("hanging"));
        long seconds = java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
        assertThat(failure).as("no connection, no open feed").isNotNull();
        assertThat(call("outage", failure)).isEqualTo(true);
        assertThat(seconds).as("within the 10 s feed read deadline").isLessThan(12);
    }

    /** Catches a wrapper read before the database's own answer: a connection-class state is the only transient one. */
    @Test
    void theSqlStateDecidesTransientOrFatal() {
        for (String state : List.of("08000", "08001", "08006", "40001", "40P01", "57P01", "57P02", "57P03")) {
            assertThat(judgedSql(state)).as(state).containsEntry("rule", "TRANSIENT");
        }
        for (String state : List.of("23502", "22P02", "23514", "42601", "28P01", "3D000", "42P01")) {
            assertThat(judgedSql(state)).as(state).containsEntry("rule", "FATAL");
        }
        for (String state : List.of("28P01", "28000", "3D000", "42P01", "42501", "42P07", "42710")) {
            assertThat(judgedSql(state)).as(state).containsEntry("misconfigured", true);
        }
        for (String state : List.of("08006", "40001", "23502", "22P02")) {
            assertThat(judgedSql(state)).as(state).containsEntry("misconfigured", false);
        }
    }

    /** The same states as a real PostgreSQL raises them, so the table above is the database's and not a guess. */
    @Test
    void realDatabaseAnswersAreClassifiedByTheirState() throws Exception {
        SQLException badValue = sqlFailure(dataSource, "SELECT 'x'::int");
        assertThat(badValue.getSQLState()).isEqualTo("22P02");
        SQLException missingValue = sqlFailure(dataSource,
                "INSERT INTO eventstore (source, subject, type, data, playhead) VALUES ('s', NULL, 't', '{}', 1)");
        assertThat(missingValue.getSQLState()).isEqualTo("23502");
        SQLException badPassword = sqlFailure(dataSource(url, "app", "wrong"), "SELECT 1");
        assertThat(badPassword.getSQLState()).isEqualTo("28P01");
        SQLException missingDatabase = sqlFailure(dataSource(url.replace("/app", "/nothing"), "app", "app"), "SELECT 1");
        assertThat(missingDatabase.getSQLState()).isEqualTo("3D000");
        SQLException missingTable = sqlFailure(dataSource, "SELECT 1 FROM no_such_table");
        assertThat(missingTable.getSQLState()).isEqualTo("42P01");

        SQLException[] terminated = {null};
        Thread victim = Thread.ofPlatform().start(() -> terminated[0] = sqlFailure(dataSource, "SELECT pg_sleep(30)"));
        Containers.await(() -> {
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                return statement.executeQuery("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE query = 'SELECT pg_sleep(30)' AND pid <> pg_backend_pid()").next();
            }
        });
        victim.join(10_000);
        assertThat(terminated[0].getSQLState()).isEqualTo("57P01");

        for (SQLException fatal : List.of(badValue, missingValue)) {
            assertThat(judged(fatal)).as(fatal.getSQLState()).containsEntry("rule", "FATAL").containsEntry("misconfigured", false);
        }
        for (SQLException misconfigured : List.of(badPassword, missingDatabase, missingTable)) {
            assertThat(judged(misconfigured)).as(misconfigured.getSQLState()).containsEntry("rule", "FATAL")
                    .containsEntry("misconfigured", true);
        }
        assertThat(judged(terminated[0])).containsEntry("rule", "TRANSIENT").containsEntry("misconfigured", false);
    }

    /**
     * Catches the client reporting every database error as a lost connection: a statement the database refuses
     * came back as a TransportException and was retried for ever.
     */
    @Test
    void theClientReportsARefusedStatementAsRefusedAndAnOutageAsTransport() {
        Object client = call("client", dataSource);
        Throwable refused = (Throwable) call("append", client, List.of(call("event", null, "io.t.created", Map.of())), List.of());
        assertThat(judged(refused)).containsEntry("type", "Refused").containsEntry("rule", "FATAL")
                .containsEntry("lostRace", false);
        assertThat(refused.getCause()).isInstanceOf(SQLException.class);
        assertThat(((SQLException) refused.getCause()).getSQLState()).isEqualTo("23502");

        Object gone = call("client", dataSource("jdbc:postgresql://127.0.0.1:" + Containers.freePort() + "/app", "app", "app"));
        Throwable outage = (Throwable) call("append", gone, List.of(call("event", "/x/1", "io.t.created", Map.of())), List.of());
        assertThat(judged(outage)).containsEntry("type", "TransportException").containsEntry("rule", "TRANSIENT");

        Object stranger = call("client", dataSource(url, "app", "wrong"));
        Throwable credentials = (Throwable) call("append", stranger, List.of(call("event", "/x/2", "io.t.created", Map.of())),
                List.of());
        assertThat(judged(credentials)).containsEntry("type", "Refused").containsEntry("rule", "FATAL")
                .containsEntry("misconfigured", true);
    }

    /** Blueprint group commit: appends that wait share one transaction of at most APPEND_BATCH; a refused one leaves the others in. */
    @Test
    @SuppressWarnings("unchecked")
    void appendsThatWaitShareOneTransactionAndARefusedOneLeavesTheOthersIn() throws Exception {
        Object client = call("client", dataSource);
        Thread holder = Thread.ofPlatform().start(() -> call("holdAppendLock", dataSource, 1_500L));
        Thread.sleep(300);
        List<Throwable> answers = (List<Throwable>) call("burst", client, "/burst", 80);
        holder.join();

        assertThat(answers.get(1)).as("its precondition does not hold").isNotNull();
        assertThat((String) judged(answers.get(1)).get("message")).startsWith("state conflict: subject is not populated");
        assertThat(answers.stream().filter(java.util.Objects::nonNull)).as("only that one is refused").hasSize(1);
        // recorded_on is now(), the start of the transaction: one value per transaction, subtransactions included.
        Map<String, Long> perTransaction = new java.util.TreeMap<>();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                java.sql.ResultSet rows = statement.executeQuery(
                        "SELECT recorded_on::text, count(*) FROM eventstore WHERE subject LIKE '/burst/%' GROUP BY 1")) {
            while (rows.next()) {
                perTransaction.put(rows.getString(1), rows.getLong(2));
            }
        }
        assertThat(perTransaction.values().stream().mapToLong(Long::longValue).sum()).isEqualTo(79);
        assertThat(perTransaction.size()).as("79 appends in a few transactions, not one each: " + perTransaction).isLessThan(10);
        assertThat(perTransaction.values()).as("at most APPEND_BATCH per transaction").allMatch(count -> count <= 32);
    }

    /** Blueprint WRITE_DEADLINE_MS: an append waits 20 s for the store, not the 10 s read deadline, then fails as an outage. */
    @Test
    void anAppendWaitsTheWriteDeadlineThenFailsAsAnOutage() throws Exception {
        Object client = call("client", dataSource("jdbc:postgresql://127.0.0.1:" + PORT + "/app?socketTimeout=10", "app", "app"));
        Thread holder = Thread.ofPlatform().start(() -> call("holdAppendLock", dataSource, 13_000L));
        Thread.sleep(300);
        Throwable slow = (Throwable) call("append", client, List.of(call("event", "/deadline/1", "io.t.slow", Map.of())), List.of());
        holder.join();
        assertThat(slow).as("13 s of lock wait is inside the write deadline").isNull();

        holder = Thread.ofPlatform().start(() -> call("holdAppendLock", dataSource, 26_000L));
        Thread.sleep(300);
        long started = System.nanoTime();
        Throwable stuck = (Throwable) call("append", client, List.of(call("event", "/deadline/2", "io.t.slow", Map.of())), List.of());
        long tookMs = (System.nanoTime() - started) / 1_000_000;
        holder.join();
        assertThat(stuck).isNotNull();
        assertThat(judged(stuck)).containsEntry("rule", "TRANSIENT");
        assertThat(tookMs).isBetween(19_000L, 23_000L);
    }

    /** Catches two api replicas both passing a boundary check: the database judges the guard under the append lock. */
    @Test
    @SuppressWarnings("unchecked")
    void twoClientsRacingForOneBoundaryInstanceLetExactlyOneWin() {
        Object one = call("client", dataSource);
        Object two = call("client", dataSource);
        Object reader = call("store", dataSource);
        for (int round = 0; round < 5; round++) {
            List<Throwable> results = (List<Throwable>) call("race", one, two, reader, "io.t.room-booked", "room",
                    "room-" + round, "/booking/" + round);

            List<Throwable> lost = results.stream().filter(r -> !r.getClass().getSimpleName().equals("Done")).toList();
            assertThat(results).hasSize(2);
            assertThat(lost).as("round " + round + ": one winner, one loser").hasSize(1);
            Throwable framework = (Throwable) call("asFramework", lost.get(0));
            assertThat(judged(lost.get(0))).containsEntry("rule", "TRANSIENT");
            assertThat((String) judged(lost.get(0)).get("message")).startsWith("state conflict:");
            assertThat(judged(framework)).as("as the framework hands it on").containsEntry("lostRace", true)
                    .containsEntry("rule", "TRANSIENT");
        }
    }

    /** Catches a guard that breaks on events of other types without its field, or counts events it never read. */
    @Test
    void theGuardIgnoresOtherTypesAndEventsBeforeTheRead() {
        Object client = call("client", dataSource);
        Object reader = call("store", dataSource);
        assertThat(call("append", client, List.of(
                call("event", "/other/1", "io.t.unrelated", Map.of("something", 1)),
                call("event", "/seat/0", "io.t.seat-taken", Map.of("seat", "a1"))), List.of())).isNull();
        Object free = call("clauses", "io.t.seat-taken", "seat", "b2");
        Object taken = call("clauses", "io.t.seat-taken", "seat", "a1");
        Long head = (Long) call("head", reader);

        assertThat(call("stored", reader, free)).isEqualTo(0);
        assertThat(call("stored", reader, taken)).isEqualTo(1);
        assertThat(call("guarded", client, call("event", "/seat/1", "io.t.seat-taken", Map.of("seat", "b2")), null, free))
                .isNull();
        assertThat(call("guarded", client, call("event", "/seat/2", "io.t.seat-released", Map.of("seat", "a1")), head, taken))
                .as("the taking event is before the read").isNull();
        Throwable refused = (Throwable) call("guarded", client,
                call("event", "/seat/3", "io.t.seat-taken", Map.of("seat", "a1")), null, taken);
        assertThat(judged(refused)).containsEntry("rule", "TRANSIENT");
        Map<String, Object> numbers = new LinkedHashMap<>();
        numbers.put("n", 7L);
        assertThat(call("append", client, List.of(call("event", "/n/1", "io.t.counted", numbers)), List.of())).isNull();
        assertThat(call("stored", reader, call("clauses", "io.t.counted", "n", 7L))).as("numbers compare as JSON").isEqualTo(1);
    }

    private static PGSimpleDataSource freshDatabase(String name, String... setup) throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + name);
            statement.execute("CREATE DATABASE " + name);
        }
        PGSimpleDataSource fresh = dataSource(url.substring(0, url.lastIndexOf('/') + 1) + name, "app", "app");
        try (Connection connection = fresh.getConnection(); Statement statement = connection.createStatement()) {
            for (String sql : setup) {
                statement.execute(sql);
            }
        }
        return fresh;
    }

    private static Throwable prepare(PGSimpleDataSource database) {
        return (Throwable) runtime.call("t.drive.Drive", "prepare", runtime.call("t.drive.Drive", "store", database));
    }

    /** Catches a schema clash read as an outage: a name taken by a stale object makes the boot exit 78, not restart forever. */
    @Test
    void aNameTakenByAStaleObjectIsAMisconfiguredBoot() throws SQLException {
        assertThat(prepare(freshDatabase("w3_clean"))).as("an empty database takes the schema").isNull();
        assertThat(prepare(freshDatabase("w3_clean"))).as("and again, on a restart").isNull();

        Throwable clash = prepare(freshDatabase("w3_stale", "CREATE TABLE leftover (subject text, playhead bigint)",
                "CREATE INDEX eventstore_subject_playhead ON leftover (subject)"));
        assertThat(clash).isNotNull();
        assertThat(judged(clash)).containsEntry("misconfigured", true).containsEntry("rule", "FATAL");
        Throwable cause = clash;
        while (cause != null && !(cause instanceof SQLException)) {
            cause = cause.getCause();
        }
        assertThat(((SQLException) cause).getSQLState()).isEqualTo("42P07");
    }

    /** Catches a stale index of the store's own name on another table: IF NOT EXISTS passed over it and the log went unindexed. */
    @Test
    void aStaleIndexNameNeverLeavesTheEventLogUnindexed() throws SQLException {
        PGSimpleDataSource stale = freshDatabase("w3_stale_index", "CREATE TABLE leftover (subject text, id bigint)",
                "CREATE INDEX eventstore_subject_idx ON leftover (subject, id)");
        Throwable failure = prepare(stale);
        if (failure != null) {
            assertThat(judged(failure)).as("refused at boot").containsEntry("misconfigured", true);
            return;
        }
        try (Connection connection = stale.getConnection(); Statement statement = connection.createStatement();
                java.sql.ResultSet rows = statement.executeQuery(
                        "SELECT count(*) FROM pg_indexes WHERE tablename = 'eventstore' AND indexdef LIKE '%(subject, id)%'")) {
            rows.next();
            assertThat(rows.getInt(1)).as("the event log has its (subject, id) index").isEqualTo(1);
        }
    }

    /** Catches a same-named index over other columns on the event table itself: the name matched, the log stayed unindexed. */
    @Test
    void aStaleIndexOverOtherColumnsIsAMisconfiguredBoot() throws SQLException {
        PGSimpleDataSource stale = freshDatabase("w3_stale_definition");
        assertThat(prepare(stale)).as("a fresh database takes the schema").isNull();
        try (Connection connection = stale.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP INDEX eventstore_subject_idx");
            statement.execute("CREATE INDEX eventstore_subject_idx ON eventstore (subject)");
        }
        Throwable clash = prepare(stale);
        assertThat(clash).as("refused at boot").isNotNull();
        assertThat(judged(clash)).containsEntry("misconfigured", true);
    }

    /** A pool of at most {@code size} connections whose borrow waits a while, then fails, as a production pool does. */
    private static javax.sql.DataSource smallPool(int size) {
        java.util.concurrent.Semaphore free = new java.util.concurrent.Semaphore(size);
        return (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(PostgresStoreTest.class.getClassLoader(),
                new Class<?>[] {javax.sql.DataSource.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("getConnection")) {
                        return method.invoke(dataSource, args);
                    }
                    if (!free.tryAcquire(3, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new SQLException("connection is not available, request timed out", "08001");
                    }
                    Connection real = dataSource.getConnection();
                    java.util.concurrent.atomic.AtomicBoolean returned = new java.util.concurrent.atomic.AtomicBoolean();
                    return java.lang.reflect.Proxy.newProxyInstance(PostgresStoreTest.class.getClassLoader(), new Class<?>[] {Connection.class},
                            (connection, call, callArgs) -> {
                                if (call.getName().equals("close") && returned.compareAndSet(false, true)) {
                                    real.close();
                                    free.release();
                                    return null;
                                }
                                try {
                                    return call.invoke(real, callArgs);
                                } catch (java.lang.reflect.InvocationTargetException e) {
                                    throw e.getCause();
                                }
                            });
                });
    }

    /** Catches a feed that holds a pooled connection while it waits: more subscriptions than the pool starved every read. */
    @Test
    @SuppressWarnings("unchecked")
    void moreFeedsThanPooledConnectionsAllSeeANewEvent() {
        Object pooledStore = runtime.call("t.drive.Drive", "store", smallPool(3));
        List<Object> seen = (List<Object>) runtime.call("t.drive.Drive", "feedsSee", pooledStore,
                runtime.call("t.drive.Drive", "client", dataSource), 6);
        assertThat(seen).hasSize(6).allSatisfy(millis -> assertThat(millis).as("a feed of six on a pool of three")
                .isInstanceOf(Long.class).satisfies(m -> assertThat((Long) m).isLessThan(2_000L)));
    }

    /** Blueprint R3-5: every append on PostgreSQL is one store write span with its metrics, as on EventSourcingDB. */
    @Test
    void everyAppendIsOnePostgresqlWriteEventsSpanWithItsMetrics() {
        Object client = call("client", dataSource);
        try (TelemetryCapture capture = new TelemetryCapture(runtime, "t.support.Telemetry")) {
            assertThat((Throwable) call("append", client, List.of(call("event", "/tel/1", "io.t.a", Map.of("n", 1)),
                    call("event", "/tel/1", "io.t.b", Map.of("n", 2))), List.of())).isNull();
            assertThat((Throwable) call("append", client, List.of(call("event", "/tel/2", "io.t.a", Map.of("n", 3))),
                    call("populated", "/tel/never"))).as("a refused precondition").isNotNull();

            assertThat(capture.finished()).extracting(span -> span.getName()).containsOnly("postgresql.writeEvents");
            assertThat(capture.spans("postgresql.writeEvents")).extracting(span -> span.get("kind") + " " + span.get("status") + " "
                    + span.get("attributes")).containsExactly(
                            "CLIENT UNSET {db.operation=writeEvents, db.system=postgresql}",
                            "CLIENT ERROR {db.operation=writeEvents, db.system=postgresql}");
            Map<String, Map<String, Object>> metrics = capture.metrics();
            assertThat(metrics.keySet()).containsExactly("postgresql_event_size_bytes", "postgresql_operation_duration_seconds",
                    "postgresql_operation_total");
            assertThat(metrics.get("postgresql_event_size_bytes")).hasToString("{unit=By, points=[{labels={}, value=n=3}]}");
            assertThat(metrics.get("postgresql_operation_duration_seconds"))
                    .hasToString("{unit=s, points=[{labels={operation=writeEvents}, value=n=2}]}");
            assertThat(metrics.get("postgresql_operation_total")).hasToString("{unit=, points=["
                    + "{labels={operation=writeEvents, status=error}, value=1}, {labels={operation=writeEvents, status=success}, value=1}]}");
        }
    }

    /** R6-7: catches TLS refusing to start taken for an outage (08), and a TLS close under 08 counted. */
    @Test
    @SuppressWarnings("unchecked")
    void r6_7_aTlsHandshakeFailureCountsAndATlsCloseIsAnOutage() {
        Throwable handshake = new org.postgresql.util.PSQLException("SSL error: PKIX path building failed",
                org.postgresql.util.PSQLState.CONNECTION_UNABLE_TO_CONNECT,
                new javax.net.ssl.SSLHandshakeException("PKIX path building failed"));
        Throwable closed = new org.postgresql.util.PSQLException("SSL SYSCALL error: EOF detected",
                org.postgresql.util.PSQLState.CONNECTION_FAILURE, new javax.net.ssl.SSLException("Connection reset"));

        Map<String, Object> refused = (Map<String, Object>) runtime.call("t.drive.Drive", "judged", handshake);
        Map<String, Object> close = (Map<String, Object>) runtime.call("t.drive.Drive", "judged", closed);

        assertThat(refused.get("rule")).as("a handshake failure counts").isEqualTo("FATAL");
        assertThat(close.get("rule")).as("a TLS close is an outage").isEqualTo("TRANSIENT");
    }
}
