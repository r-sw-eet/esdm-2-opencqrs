package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How a subscription reads its event store: broken wires, refused reads, lost rights, and where it starts. */
class FeedTest {

    @TempDir
    private Path folder;

    // ---- broken wires ---------------------------------------------------------------------------------------

    private static final String FEED_QUERY = "WHERE id > $1 ORDER BY id LIMIT";

    /** Follows three events through a wire that breaks as planned; the default TLS context of the client is {@code trust}. */
    private static void broken(boolean postgres, List<String> plan, SSLContext tls, SSLContext trust, String expected, String body) {
        SSLContext before;
        try {
            before = SSLContext.getDefault();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (Stores stores = postgres ? Stores.fresh(true) : Stores.readStore(false);
                BrokenWire wire = postgres ? BrokenWire.postgres(port(stores.env().get("POSTGRES_URL")), FEED_QUERY, plan, tls)
                        : BrokenWire.eventSourcingDb(3, plan, tls)) {
            if (trust != null) {
                SSLContext.setDefault(trust);
            }
            String url = postgres
                    ? "jdbc:postgresql://127.0.0.1:" + wire.port() + "/" + stores.name
                            + (tls == null ? "" : "?sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory")
                    : (tls == null ? "http" : "https") + "://127.0.0.1:" + wire.port();
            Drivers.answers(GeneratedApp.of("library", postgres), stores.env(), Map.of("url", url, "secret", postgres ? "app:app" : "token"), expected, (postgres ? """
                    feed3();
                    """ : """
                    subscriptions().insertOne(Cursor.running().append("_id", "rows_1").append("position", null));
                    Subscription.decoder = (raw, type) -> raw.payload();
                    for (int n = 1; n <= 3; n++) {
                        numbers.put((long) n, n);
                    }
                    """) + """
                    shortPauses();
                    Set<Object> attempts = ConcurrentHashMap.newKeySet();
                    Set<Object> states = ConcurrentHashMap.newKeySet();
                    hook = (name, method, arguments) -> {
                        if (method.equals("updateOne") && arguments[1] instanceof Document update && update.get("$set") instanceof Document set && set.get("state") != null) {
                            attempts.add(set.get("attempts"));
                            states.add(set.get("state"));
                        }
                    };
                    follow(new Numbered(), storeAt((String) input.get("url"), (String) input.get("secret")));
                    """ + body, "Feeds");
        } finally {
            SSLContext.setDefault(before);
        }
    }

    private static int port(String url) {
        return Integer.parseInt(url.replaceAll(".*:(\\d+)/.*", "$1"));
    }

    private static final List<String> OUTAGES = List.of("drop", "cut", "cut");
    private static final String RUNS_ON = "[true, [1, 2, 3], ['running', null, 0], [0], true]";
    private static final String UNTIL_QUIET = """
            boolean done = quiet(3);
            return List.of(done, handled.stream().sorted().toList(), status(), attempts, states.contains("retrying"));""";

    // blueprint-test: R6-7.feed-transport-failure-is-transient
    @Test
    void feedTransportFailureIsTransient() {
        for (boolean postgres : VectorsTest.TARGETS) {
            broken(postgres, OUTAGES, null, null, RUNS_ON, UNTIL_QUIET);
        }
    }

    // blueprint-test: R6-7.tls-peer-close-is-transient
    @Test
    void tlsPeerCloseIsTransient() {
        SSLContext certificate = BrokenWire.certificate(folder);
        for (boolean postgres : VectorsTest.TARGETS) {
            broken(postgres, OUTAGES, certificate, certificate, RUNS_ON, UNTIL_QUIET);
        }
    }

    // blueprint-test: R6-7.feed-protocol-violation-counts
    @Test
    void feedProtocolViolationCounts() {
        String halted = """
                state("halted");
                return List.of(stored().get("state"), stored().get("attempts"), handled);""";
        broken(false, List.of("garbage", "garbage", "garbage"), null, null, "['halted', 3, []]", halted);
        broken(false, List.of(), BrokenWire.certificate(folder), null, "['halted', 3, []]", halted);
    }

    // blueprint-test: P1002-10.broken-stream-hands-over-what-came-before
    @Test
    void brokenStreamHandsOverWhatCameBefore() {
        broken(false, List.of("cut", "cut", "reset", "drop"), null, null, "[true, [1, 2, 3]]", """
                return List.of(quiet(3), handled);""");
        // Event 1 and event 2 come whole on one request each; what follows is refused.
        broken(false, List.of("cut", "cut", "401", "401", "401"), null, null, "[[1, 2], 2, ['halted', -2, 3]]", """
                state("halted");
                return List.of(handled, at(), status());""");
        List<String> resets = new java.util.ArrayList<>(java.util.Collections.nCopies(100_000, "reset before"));
        resets.addAll(0, List.of("cut", "cut"));
        broken(false, resets, null, null, "[true, [1, 2], 0]", """
                boolean shown = until(10_000, () -> at() == 2 && "retrying".equals(stored().get("state")));
                return List.of(shown, List.copyOf(handled), stored().get("attempts"));""");
    }

    // blueprint-test: P1002-10.three-real-read-failures-halt
    @Test
    void threeRealReadFailuresHalt() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Drivers.answers(GeneratedApp.of("library", postgres), stores.env(),
                        Map.of("secret", postgres ? "app:wrong" : "wrong", "url", stores.env().get(postgres ? "POSTGRES_URL" : "ESDB_URL")),
                        "[['halted', -3, 3, 'read-after'], ['halted', 'start', 3, 'read-after'], []]", """
                        feed3();
                        shortPauses();
                        Store refused = storeAt((String) input.get("url"), (String) input.get("secret"));
                        List<Object> out = new ArrayList<>();
                        for (Object position : Arrays.asList(Long.valueOf(idOf(3)), null)) {
                            subscriptions().replaceOne(new Document(), Cursor.running().append("position", position));
                            Thread worker = follow(new Numbered(), refused);
                            until(60_000, () -> "halted".equals(stored().get("state")));
                            List<Object> seen = new ArrayList<>(status());
                            seen.add(stored().get("event_type"));
                            out.add(seen);
                            end(worker);
                        }
                        out.add(handled);
                        return out;""", "Feeds");
            }
        }
    }

    // ---- rights ---------------------------------------------------------------------------------------------

    // blueprint-test: R4-1.insufficient-privilege-is-misconfigured
    @Test
    void insufficientPrivilegeIsMisconfigured() {
        try (Stores stores = Stores.fresh(true)) {
            stores.sql("CREATE ROLE nobody_" + stores.name + " LOGIN PASSWORD 'pw'");
            Drivers.answers(GeneratedApp.of("library", true), stores.env(), Map.of("role", "nobody_" + stores.name), "[['42501', true], ['42501', true]]", """
                    beans();
                    List<Object> out = new ArrayList<>();
                    try (var connection = java.sql.DriverManager.getConnection(env.get("POSTGRES_URL"), (String) input.get("role"), "pw");
                            var statement = connection.createStatement()) {
                        for (String sql : List.of("SELECT * FROM eventstore", "INSERT INTO eventstore (subject) VALUES ('/a')")) {
                            try {
                                statement.execute(sql);
                            } catch (java.sql.SQLException e) {
                                out.add(List.of(e.getSQLState(), Failure.misconfigured(e)));
                            }
                        }
                    }
                    return out;""");
        }
    }

    // blueprint-test: R4-1.insufficient-privilege-at-boot-exits-78
    @Test
    void insufficientPrivilegeAtBootExits78() {
        try (Stores stores = Stores.fresh(true)) {
            GeneratedApp app = GeneratedApp.of("library", true);
            app.ask(stores.env(), Map.of(), "beans();\nreturn 1;");
            stores.sql("CREATE ROLE nobody_" + stores.name + " LOGIN PASSWORD 'pw'");
            Map<String, String> env = stores.env();
            env.putAll(Map.of("APP_ROLE", "api", "POSTGRES_USER", "nobody_" + stores.name, "POSTGRES_PASSWORD", "pw"));
            try (RunningApp running = app.start(env)) {
                assertThat(running.exit(60)).isEqualTo(78);
                assertThat(running.output()).contains("eventStore");
            }
        }
    }

    // blueprint-test: R4-1.lost-privilege-halts-the-feed-at-three
    @Test
    void lostPrivilegeHaltsTheFeedAtThree() {
        try (Stores stores = Stores.fresh(true)) {
            String role = "reader_" + stores.name;
            stores.sql("CREATE ROLE " + role + " LOGIN PASSWORD 'pw'");
            Drivers.answers(GeneratedApp.of("library", true), stores.env(), Map.of("role", role),
                    "[true, ['halted', -3, 3], true, 'read-after', 3, 0, true, [1, 2, 3, 4], ['running', null, 0]]", """
                    beans();
                    var sql = sql().createStatement();
                    String role = (String) input.get("role");
                    sql.execute("GRANT SELECT ON eventstore TO " + role);
                    feed3();
                    shortPauses();
                    follow(new Numbered(), storeAt(env.get("POSTGRES_URL"), role + ":pw"));
                    boolean first = quiet(3);
                    sql.execute("REVOKE SELECT ON eventstore FROM " + role);
                    state("halted");
                    List<Object> halted = status();
                    boolean text = stored().getString("error").contains("permission denied");
                    Object type = stored().get("event_type");
                    int cursor = at();
                    sql.execute("GRANT SELECT ON eventstore TO " + role);
                    put(4);
                    Object code = repair("retry").get("code");
                    boolean done = quiet(4);
                    return List.of(first, halted, text, type, cursor, code, done, handled.stream().sorted().toList(), status());""", "Feeds");
        }
    }

    // blueprint-test: R7-8.halted-read-is-retried-never-skipped
    @Test
    void haltedReadIsRetriedNeverSkipped() {
        Drivers.fresh("library", "[1, 'WRONG_EVENT', true, [], 0, true, [6, 7, 8]]", """
                scene();
                for (int n = 1; n <= 8; n++) {
                    put(n);
                }
                shortPauses();
                subscriptions().updateOne(new Document(), new Document("$set", new Document("position", Long.valueOf(idOf(5))).append("state", "halted")
                        .append("event_id", idOf(5)).append("event_type", "read-after").append("error", "refused").append("attempts", 3)
                        .append("failures", new Document("read:" + idOf(5), 3))));
                Document before = stored();
                Map<String, Object> skip = repair("skip", idOf(5));
                boolean same = before.equals(stored());
                follow(new Numbered());
                rest(300);
                List<Integer> early = List.copyOf(handled);
                Object code = repair("retry").get("code");
                boolean done = quiet(8);
                return List.of(skip.get("code"), ((Map<?, ?>) skip.get("body")).get("error"), same, early, code, done, handled.stream().sorted().toList());""", "Feeds");
    }

    // ---- where it starts ------------------------------------------------------------------------------------

    // blueprint-test: R3-3.fresh-cursor-has-no-position
    @Test
    void freshCursorHasNoPosition() {
        for (boolean postgres : VectorsTest.TARGETS) {
            int first = postgres ? 1 : 0;
            Drivers.fresh(GeneratedApp.of("library", postgres), "[null, null, null, [1], " + first + "]", """
                    store();
                    Subscription.decoder = (raw, type) -> raw.payload();
                    Cursor cursor = new Cursor(store0());
                    subscriptions().drop();
                    cursor.ensure(Map.of("rows_1", Subscription.Start.BEGINNING), () -> store().head());
                    List<Object> out = new ArrayList<>();
                    out.add(stored().get("position"));
                    out.add(cursor.load("rows_1"));
                    follow(new Numbered());
                    rest(300);
                    out.add(stored().get("position"));
                    put(1);
                    quiet(1);
                    rest(200);
                    out.add(handled);
                    out.add(stored().get("position"));
                    return out;""", "Feeds");
        }
    }

    // blueprint-test: S3-cursor.renamed-subscription-keeps-its-cursor
    @Test
    void renamedSubscriptionKeepsItsCursor() {
        String nine = """
                while (store().head() == null || store().head() < 9) {
                    long position = append("/row/1", A, map("n", 0));
                    numbers.put(position, (int) position);
                }
                subscriptions().deleteMany(new Document());
                """;
        Drivers.fresh("library", "[7, [8, 9], 9]", nine + """
                subscriptions().insertOne(Cursor.running().append("_id", "block-on-fee").append("position", 7L));
                positions();
                Cursor cursor = new Cursor(store0());
                List<Object> out = new ArrayList<>();
                out.add(cursor.load("policy_block_on_fee_1"));
                Subscription.decoder = (raw, type) -> raw.payload();
                List<Long> seen = new CopyOnWriteArrayList<>();
                Numbered policy = new Numbered();
                policy.id = "policy_block_on_fee_1";
                policy.key = raw -> {
                    seen.add(raw.position());
                    return raw.subject();
                };
                follow(policy);
                until(10_000, () -> Long.valueOf(9).equals(cursor.load("policy_block_on_fee_1")));
                out.add(seen);
                positions();
                out.add(cursor.load("policy_block_on_fee_1"));
                return out;""", "Feeds");
        Drivers.fresh("library", "[null, 9]", nine + """
                positions();
                Cursor cursor = new Cursor(store0());
                return Arrays.asList(cursor.load("titles_1"), cursor.load("policy_block_on_fee_1"));""", "Feeds");
    }

    // blueprint-test: P1002-7.policy-without-read-models-has-a-cursor
    @Test
    void policyWithoutReadModelsHasACursor() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = Models.app(postgres,
                    Models.aggregate("task", Map.of()), Models.event("task", "task-added", Map.of()),
                    Models.command("task", "add-task", "task-added", Map.of()),
                    Models.aggregate("note", Map.of()), Models.event("note", "note-written", Map.of()),
                    Models.command("note", "create-note", "note-written", Map.of()),
                    Models.policy("note-on-task", Models.at("task", "event", "task-added"), Models.at("note", "command", "create-note"),
                            Map.of("mapping", "{ id: id }")));
            Drivers.fresh(app, "[['policy_note_on_task_1'], true, true, true, 1]", """
                    beans();
                    append("/task/t0", "lab.task.task-added", map("id", "t0"));
                    database().getCollection("subscriptions").deleteMany(new Document());
                    positions();
                    boolean end = store().head().equals(cursor().load("policy_note_on_task_1"));
                    run((Subscription.Definition) beans().getBean(Class.forName("app.lab.policies.NoteOnTaskPolicy")));
                    long second = append("/task/t1", "lab.task.task-added", map("id", "t1"));
                    boolean handled = until(10_000, () -> store().load("/note/t1").size() == 1);
                    boolean saved = until(10_000, () -> cursor().load("policy_note_on_task_1") >= second);
                    return List.of(SubscriptionIds.ALL, end, handled, saved, store().recent(50).stream().filter(row -> row.toString().contains("note-written")).count());""");
        }
    }

    // ---- lanes of policies ----------------------------------------------------------------------------------

    private static void lanes(String policy, String commands, String command, Function<String, String> stored, String expected) {
        Drivers.fresh("library", expected, """
                positions();
                CountDownLatch open = new CountDownLatch(1);
                List<Object> begun = new CopyOnWriteArrayList<>();
                List<Object> done = new CopyOnWriteArrayList<>();
                var commands = new %s(null, null) {
                    @Override
                    public String %s(Object data, Map<String, ?> meta) {
                        Map<?, ?> given = (Map<?, ?>) data;
                        Object target = given.containsKey("titleId") ? given.get("titleId") : given.get("id");
                        begun.add(target);
                        if (!target.toString().endsWith("2") && done.stream().allMatch(one -> one.toString().endsWith("2"))) {
                            try {
                                open.await();
                            } catch (InterruptedException e) {
                                throw Failure.rethrow(e);
                            }
                        }
                        done.add(target);
                        return "x";
                    }
                };
                """.formatted(commands, command) + stored.apply("append") + """
                run(new app.library.policies.%s(commands));
                if (!until(10_000, () -> done.size() == 1)) {
                    throw new AssertionError("nothing was sent: " + registry().statuses());
                }
                until(300, () -> false);
                List<Object> before = List.of(begun.stream().sorted().toList(), List.copyOf(done));
                open.countDown();
                until(10_000, () -> done.size() == 3);
                return List.of(before, done);""".formatted(policy));
    }

    // blueprint-test: P1002-9.policy-lane-is-the-target
    @Test
    void policyLaneIsTheTarget() {
        lanes("BlockOnFeePolicy", "app.library.write.members.reader.ReaderCommands", "runBlockReader", append -> """
                for (String[] fine : new String[][] {{"f1", "r1"}, {"f2", "r1"}, {"f3", "r2"}}) {
                    append("/fine/" + fine[0], "library.fine.fine-charged", map("id", fine[0], "loanId", "l1", "readerId", fine[1], "amount", 200, "status", "open"));
                }
                """, "[[['r1', 'r2'], ['r2']], ['r2', 'r1', 'r1']]");
    }

    // blueprint-test: P1002-9.minting-policy-lane-is-the-source
    @Test
    void mintingPolicyLaneIsTheSource() {
        lanes("StockFirstCopyPolicy", "app.library.write.circulation.copy.CopyCommands", "runAddCopy", append -> """
                for (String title : List.of("t1", "t1", "t2")) {
                    append("/title/" + title, "library.title.title-cataloged", map("id", title, "title", "T", "authors", "A", "isbn", "978-3-499-24100-0", "genre", "Roman", "year", 2005, "subjects", List.of("S"), "branch", "Hiltrup", "lat", 51.9, "lng", 7.6, "inventoryNumber", "ZB-1", "shelfMark", "K"));
                }
                """, "[[['t1', 't2'], ['t2']], ['t2', 't1', 't1']]");
    }

    // ---- classification -------------------------------------------------------------------------------------

    // blueprint-test: R3-4.live-index-conflict-is-misconfigured
    @Test
    void liveIndexConflictIsMisconfigured() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.readStore(postgres)) {
                Drivers.answers(GeneratedApp.of("library", postgres), stores.env(), Map.of(), "[[86, true], [85, true]]", """
                        var rows = store0().getCollection("conflicts");
                        rows.createIndex(new Document("a", 1), new com.mongodb.client.model.IndexOptions().name("by_a"));
                        List<Object> out = new ArrayList<>();
                        for (var index : List.of(Map.entry("b", "by_a"), Map.entry("a", "a_again"))) {
                            try {
                                rows.createIndex(new Document(index.getKey(), 1), new com.mongodb.client.model.IndexOptions().name(index.getValue()));
                            } catch (com.mongodb.MongoException e) {
                                out.add(List.of(e.getCode(), Failure.misconfigured(e)));
                            }
                        }
                        return out;""");
            }
        }
    }

    private static void unit(String expected, String body) {
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.answers(GeneratedApp.of("library", postgres), Map.of(), Map.of(), expected, body);
        }
    }

    // blueprint-test: R3-4.index-conflict-code-68-is-misconfigured
    @Test
    void indexConflictCode68IsMisconfigured() {
        unit("[68, true, 'FATAL']", """
                var failure = new com.mongodb.MongoCommandException(org.bson.BsonDocument.parse("{ok: 0, code: 68, codeName: 'IndexAlreadyExists', errmsg: 'x'}"),
                        new com.mongodb.ServerAddress());
                return List.of(failure.getCode(), Failure.misconfigured(failure), Failure.classify(failure).name());""");
    }

    private static final String REFUSED = """
            Throwable refused = Store.VERIFIES ? new java.sql.SQLTransientConnectionException("refused", "08001") : new java.net.ConnectException("refused");
            """;

    // blueprint-test: R6-6.cause-chain-is-read-32-links-deep
    @Test
    void causeChainIsRead32LinksDeep() {
        unit("['TRANSIENT', 'FATAL']", REFUSED + """
                List<Object> out = new ArrayList<>();
                for (int at : List.of(32, 33)) {
                    Throwable chain = null;
                    for (int link = 40; link >= 1; link--) {
                        Throwable next = link == at ? Store.VERIFIES ? new java.sql.SQLTransientConnectionException("refused", "08001", chain)
                                : new java.io.IOException("refused", chain) : new IllegalStateException("link " + link, chain);
                        chain = next;
                    }
                    out.add(Failure.classify(chain).name());
                }
                return out;""");
    }

    // blueprint-test: R6-7.unreadable-cause-is-fatal
    @Test
    void unreadableCauseIsFatal() {
        unit("['TRANSIENT', 'FATAL', 'unreadable error']", REFUSED + """
                Throwable unreadable = new IllegalStateException("outer", refused);
                String readable = Failure.classify(unreadable).name();
                Throwable hidden = Store.VERIFIES ? new java.sql.SQLTransientConnectionException("refused", "08001") {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public synchronized Throwable getCause() {
                        throw new IllegalStateException("no reading");
                    }
                } : new java.net.ConnectException("refused") {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public synchronized Throwable getCause() {
                        throw new IllegalStateException("no reading");
                    }
                };
                Throwable failure = new IllegalStateException("outer", hidden);
                return List.of(readable, Failure.classify(failure).name(), Failure.describe(failure));""");
    }

    // blueprint-test: S1-failure.kinds-and-states-are-the-family-names
    @Test
    void kindsAndStatesAreTheFamilyNames() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.readStore(postgres)) {
                Drivers.answers(GeneratedApp.of("library", postgres), stores.env(), Map.of(), "[['transient', 'refusal', 'fatal'], ['running', 'retrying', 'halted']]", """
                        var rows = store0().getCollection("subscriptions");
                        List<Object> states = new ArrayList<>();
                        Registry registry = new Registry(store0(), List.of("rows_1"));
                        rows.insertOne(Cursor.running().append("_id", "rows_1").append("position", 1L));
                        registry.register("rows_1");
                        states.add(rows.find().first().get("state"));
                        registry.retrying("rows_1", new Registry.EventRef("2", "t"), "lost", 0);
                        states.add(rows.find().first().get("state"));
                        registry.halt("rows_1", new Registry.EventRef("2", "t"), "lost", 3);
                        states.add(rows.find().first().get("state"));
                        return List.of(Arrays.stream(Failure.Kind.values()).map(kind -> kind.name().toLowerCase(Locale.ROOT)).toList(), states);""");
            }
        }
    }

    // blueprint-test: R6-6.unreadable-error-has-the-fixed-text
    @Test
    void unreadableErrorHasTheFixedText() {
        Drivers.fresh("library", "[[3, 'unreadable error'], [3, 'unreadable error'], [3, 'unreadable error']]", """
                scene();
                put(1);
                shortPauses();
                follow(new Numbered(n -> { throw unreadable(); }));
                state("halted");
                List<Object> out = new ArrayList<>();
                out.add(List.of(stored().get("attempts"), stored().get("error")));
                Loans.put(base());
                engine(before("loan-renewed", () -> { throw Failure.rethrow(unreadable()); }), new Sent()).handle(renewed(2));
                Document step = Loans.get().get("halted", Document.class);
                out.add(List.of(step.get("attempts"), step.get("error")));
                Loans.empty();
                Loans.put(base("outbox", List.of(charge())));
                var engine = engine(LOANS, (type, data, meta) -> { throw Failure.rethrow(unreadable()); });
                ticksUntil(engine, () -> Loans.get().get("halted") != null);
                Document send = Loans.get().get("halted", Document.class);
                out.add(List.of(send.get("attempts"), send.get("error")));
                return out;""", "Feeds", "Loans");
    }
}
