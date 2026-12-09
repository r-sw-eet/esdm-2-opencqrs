package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** What a worker meets over time: halts and their repair, restored stores, large events, its own end and a second worker. */
class EnduranceTest {

    private static void feed(String expected, String body) {
        Drivers.fresh("library", expected, body, "Feeds");
    }

    // ---- a halt and its repair ------------------------------------------------------------------------------

    // blueprint-test: R11-2.skip-loses-no-older-event
    @Test
    void skipLosesNoOlderEvent() {
        feed("[2, 0, 0, 0, true, true, 3, true, false, true, [], ['running', null, 0]]", """
                feed3();
                AtomicBoolean away = new AtomicBoolean(true);
                Map<Integer, AtomicInteger> tried = new ConcurrentHashMap<>();
                follow(new Numbered(n -> {
                    tried.computeIfAbsent(n, none -> new AtomicInteger()).incrementAndGet();
                    if (n == 1 && away.get()) {
                        throw new Store.Closed("away");
                    }
                    if (n == 2) {
                        throw real();
                    }
                }));
                state("halted");
                Object halted = named();
                // Nothing is tried again behind a halt, though the pause of event 1 is over.
                rest(700);
                int before = tried.get(1).get();
                rest(3_000);
                int during = tried.get(1).get() - before;
                handled.clear();
                Object code = repair("skip", idOf(2)).get("code");
                int cursor = at();
                boolean kept = List.of(idOf(2)).equals(stored().get("skipped"));
                away.set(false);
                boolean done = quiet(3);
                return List.of(halted, during, code, cursor, kept, done, tried.get(2).get(), handled.contains(1), handled.contains(2), tried.get(3).get() > 0,
                        stored().get("skipped"), status());""");
    }

    // blueprint-test: R11-2.skipped-event-survives-a-restart
    @Test
    void skippedEventSurvivesARestart() {
        feed("[true, [1, 3], [], ['running', null, 0]]", """
                feed3();
                subscriptions().updateOne(new Document("_id", "rows_1"), new Document("$set", new Document("skipped", List.of(idOf(2)))));
                Subscription.decoder = (raw, type) -> {
                    if (raw.payload().get("n").equals(2)) {
                        throw new IllegalStateException("broken");
                    }
                    return raw.payload();
                };
                follow(new Numbered());
                boolean done = quiet(3);
                return List.of(done, handled.stream().sorted().toList(), stored().get("skipped"), status());""");
    }

    // blueprint-test: R11-2.halt-behind-the-cursor-of-another-worker
    @Test
    void haltBehindTheCursorOfAnotherWorker() {
        feed("[true, [2, 3], ['running', null, 0], 1]", """
                feed3();
                shortPauses();
                var lines = logged(null);
                long first = Long.parseLong(idOf(1));
                follow(new Numbered(n -> {
                    if (n == 1) {
                        subscriptions().updateOne(new Document("_id", "rows_1").append("position", new Document("$not", new Document("$gte", first))),
                                new Document("$set", new Document("position", first)));
                        throw real();
                    }
                }));
                boolean done = quiet(3);
                rest(300);
                return List.of(done, handled.stream().sorted().toList(), status(),
                        lines.stream().filter(line -> line.startsWith("WARN") && line.contains("another worker")).count());""");
    }

    // blueprint-test: R11-2.halt-without-a-record-is-not-lost
    @Test
    void haltWithoutARecordIsNotLost() {
        feed("[true, 'ended']", """
                feed3();
                shortPauses();
                CountDownLatch watched = new CountDownLatch(1);
                Thread worker = follow(new Numbered(n -> {
                    if (n == 2) {
                        watched.await();
                        subscriptions().deleteOne(new Document("_id", "rows_1"));
                        throw real();
                    }
                }));
                AtomicReference<String> end = new AtomicReference<>("none");
                worker.setUncaughtExceptionHandler((thread, thrown) -> end.set(thrown instanceof Failure.Stopped ? "stopped" : "ended"));
                watched.countDown();
                worker.join(20_000);
                return List.of(!worker.isAlive(), end.get());""");
    }

    // ---- lanes and the window -------------------------------------------------------------------------------

    // blueprint-test: R11-15.one-blocked-key-does-not-stop-the-feed
    @Test
    void oneBlockedKeyDoesNotStopTheFeed() {
        feed("[true, 0, true, 16]", """
                scene();
                for (int n = 1; n <= 70; n++) {
                    put(n, n <= 40 ? "blocked" : "free" + n);
                }
                CountDownLatch open = new CountDownLatch(1);
                AtomicInteger running = new AtomicInteger();
                AtomicInteger most = new AtomicInteger();
                follow(new Numbered(n -> {
                    most.accumulateAndGet(running.incrementAndGet(), Math::max);
                    if (n <= 40) {
                        open.await();
                    } else {
                        Thread.sleep(50);
                    }
                    running.decrementAndGet();
                }));
                boolean free = until(30_000, () -> handled.size() == 30);
                long blocked = handled.stream().filter(n -> n <= 40).count();
                open.countDown();
                return List.of(free, blocked, quiet(70) && handled.size() == 70, most.get());""");
    }

    // blueprint-test: R11-16.window-ends-at-its-size
    @Test
    void windowEndsAtItsSize() {
        feed("[[63, 79], [0, 3]]", """
                boolean postgres = env.containsKey("POSTGRES_URL");
                class Sized {
                    Store store(String type, int... sizes) throws Exception {
                        if (postgres) {
                            for (int n = 0; n < sizes.length; n++) {
                                append("/row/" + n, type, map("n", n, "text", "ü".repeat(sizes[n] / 2)));
                            }
                            return Kit.store();
                        }
                        // EventSourcingDB stores no event above 64 KiB, so a server in its place sends them.
                        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 10);
                        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
                        server.createContext("/", exchange -> {
                            exchange.getRequestBody().readAllBytes();
                            exchange.sendResponseHeaders(200, 0);
                            try (var out = exchange.getResponseBody()) {
                                for (int n = 0; n < sizes.length && exchange.getRequestURI().getPath().endsWith("observe-events"); n++) {
                                    out.write(JSON.writeValueAsBytes(map("type", "event", "data", map("id", "" + n, "type", type, "subject", "/row/" + n,
                                            "time", "2026-01-01T00:00:00Z", "hash", "h" + n, "data", map("payload", map("n", n, "text", "ü".repeat(sizes[n] / 2)), Write.META, map())))));
                                    out.write('\\n');
                                    out.flush();
                                }
                                if (!exchange.getRequestURI().getPath().endsWith("observe-events")) {
                                    out.write("{\\"type\\":\\"end\\",\\"data\\":{}}\\n".getBytes());
                                }
                                while (exchange.getRequestURI().getPath().endsWith("observe-events")) {
                                    out.write("{\\"type\\":\\"heartbeat\\",\\"data\\":{}}\\n".getBytes());
                                    out.flush();
                                    Thread.sleep(1_000);
                                }
                            } catch (InterruptedException | java.io.IOException gone) {
                                // the reader closed the feed
                            }
                        });
                        server.start();
                        closing(() -> server.stop(0));
                        return storeAt("http://127.0.0.1:" + server.getAddress().getPort(), "token");
                    }

                    List<Integer> run(String id, String type, int expected, int all, Store store) throws Exception {
                        CountDownLatch open = new CountDownLatch(1);
                        CountDownLatch first = new CountDownLatch(1);
                        AtomicInteger behind = new AtomicInteger();
                        Numbered rows = new Numbered(n -> {
                            if (n == 0) {
                                first.countDown();
                                open.await();
                            } else {
                                behind.incrementAndGet();
                            }
                        }) {
                            @Override
                            public Map<String, Class<?>> types() {
                                return Map.of(type, Map.class);
                            }
                        };
                        rows.id = id;
                        subscriptions().insertOne(Cursor.running().append("_id", id).append("position", null));
                        follow(rows, store);
                        first.await(60, TimeUnit.SECONDS);
                        until(60_000, () -> behind.get() >= expected);
                        rest(2_000);
                        int waiting = behind.get();
                        open.countDown();
                        until(60_000, () -> behind.get() >= all);
                        return List.of(waiting, behind.get());
                    }
                }
                scene();
                int mib = 1_048_576;
                int[] many = new int[80];
                Arrays.fill(many, mib);
                Sized sized = new Sized();
                List<Integer> first = sized.run("many_1", "test.row.a", 63, 79, sized.store("test.row.a", many));
                return List.of(first, sized.run("one_1", "test.row.b", 0, 3, sized.store("test.row.b", 65 * mib, 0, 0, 0)));""");
    }

    // ---- the event store of a cursor ------------------------------------------------------------------------

    private static final String ANOTHER = "the event store is not the one this read store has read";

    // blueprint-test: R11-4.event-store-of-another-moment-ends-the-boot
    @Test
    void eventStoreOfAnotherMomentEndsTheBoot() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                GeneratedApp app = GeneratedApp.of("library", postgres);
                app.ask(stores.env(), Map.of(), """
                        positions();
                        for (int n = 1; n <= 3; n++) {
                            append("/row/1", "test.row.a", map("n", n));
                        }
                        return 1;""");
                Map<String, String> env = stores.env();
                env.put("APP_ROLE", "worker");
                for (Document other : List.of(new Document("position", 99L),
                        new Document("position", 2L).append("last", new Document("id", "2").append("hash", "f".repeat(64))))) {
                    stores.database.getCollection("subscriptions").updateOne(new Document("_id", "readers_1"), new Document("$set", other));
                    try (RunningApp worker = app.start(env)) {
                        assertThat(worker.exit(60)).isEqualTo(78);
                        assertThat(worker.output()).contains(ANOTHER);
                    }
                }
            }
        }
    }

    // blueprint-test: R11-4.cursor-of-an-older-release-goes-on
    @Test
    void cursorOfAnOlderReleaseGoesOn() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Drivers.answers(GeneratedApp.of("library", postgres), stores.env(), Map.of("hash", (Function<String, String>) stores::hash),
                        "[true, [3, 3], true, true]", """
                        var hash = (java.util.function.Function<String, String>) input.get("hash");
                        feed3();
                        long second = Long.parseLong(idOf(2));
                        subscriptions().deleteMany(new Document());
                        subscriptions().insertMany(List.of(Cursor.running().append("_id", "rows_1").append("position", second),
                                Cursor.running().append("_id", "behind_1").append("position", second)
                                        .append("last", new Document("id", idOf(1)).append("hash", hash.apply(idOf(1))))));
                        new Cursor(store0()).check(List.of("rows_1", "behind_1"), store());
                        follow(new Numbered());
                        Numbered behind = new Numbered();
                        behind.id = "behind_1";
                        follow(behind);
                        long third = Long.parseLong(idOf(3));
                        boolean done = until(20_000, () -> subscriptions().countDocuments(new Document("position", third)) == 2);
                        List<Object> last = new ArrayList<>();
                        Document expected = new Document("id", idOf(3)).append("hash", hash.apply(idOf(3)));
                        subscriptions().find().forEach(one -> last.add(expected.equals(one.get("last")) && expected.get("hash") != null));
                        return List.of(done, handled, last.get(0), last.get(1));""", "Feeds");
            }
        }
    }

    // blueprint-test: R12-3.worker-beside-a-busy-one-boots
    @Test
    void workerBesideABusyOneBoots() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Drivers.answers(GeneratedApp.of("library", postgres), stores.env(), Map.of(), "[true, 0]", """
                        feed3();
                        subscriptions().deleteMany(new Document());
                        subscriptions().insertOne(Cursor.running().append("_id", "rows_1").append("position", Long.parseLong(idOf(3))));
                        var busy = new java.util.concurrent.atomic.AtomicBoolean(true);
                        Cursor cursor = new Cursor(store0());
                        Thread other = Thread.ofPlatform().daemon().start(() -> {
                            while (busy.get()) {
                                cursor.save("rows_1", append("/row/1", "test.row.a", map("n", 4)), null, List.of());
                            }
                        });
                        // A cursor only runs ahead of a head that was read before it when the two reads lie apart.
                        hook = (collection, method, arguments) -> {
                            if (collection.equals("subscriptions") && method.equals("find")) {
                                Thread.sleep(10);
                            }
                        };
                        int refused = 0;
                        for (int round = 0; round < 300; round++) {
                            try {
                                cursor.check(List.of("rows_1"), store());
                            } catch (RuntimeException wrong) {
                                refused++;
                            }
                        }
                        boolean wrote = other.isAlive();
                        busy.set(false);
                        other.join();
                        return List.of(wrote, refused);""", "Feeds");
            }
        }
    }

    /** Two subscriptions of one worker, each with its own event type and its own list of what it handled. */
    private static final String TWO = """
            class One extends Numbered {
                final String type;
                final List<Integer> seen = new CopyOnWriteArrayList<>();
                volatile Handler before = n -> {};

                One(String id, String type) {
                    this.id = id;
                    this.type = type;
                    this.key = raw -> "one";
                    this.first = n -> {
                        before.on(n);
                        seen.add(n);
                    };
                }

                @Override
                public Map<String, Class<?>> types() {
                    return Map.of("test.row." + type, Map.class);
                }
            }
            class At {
                static boolean position(String id, long position) throws Exception {
                    return until(30_000, () -> subscriptions().find(new Document("_id", id)).first().get("position") instanceof Number at && at.longValue() == position);
                }

                static List<Integer> numbers(int from, int to) {
                    return java.util.stream.IntStream.rangeClosed(from, to).boxed().toList();
                }
            }
            """;

    // blueprint-test: R12-4.restarted-subscription-takes-no-page-of-another
    @Test
    void restartedSubscriptionTakesNoPageOfAnother() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Map<String, String> env = stores.env();
                try (BrokenWire wire = BrokenWire.before(env)) {
                    // From its sixth use on the driver names a statement instead of sending its text, which the wire looks for.
                    env.computeIfPresent("POSTGRES_URL", (name, url) -> url + "?prepareThreshold=0");
                    var held = new java.util.concurrent.atomic.AtomicBoolean();
                    var asked = new java.util.concurrent.CountDownLatch(1);
                    var released = new java.util.concurrent.CountDownLatch(1);
                    wire.cuts = text -> {
                        if (text.contains(postgres ? "WITH ids AS" : "/observe-events") && held.compareAndSet(true, false)) {
                            asked.countDown();
                            try {
                                released.await(60, java.util.concurrent.TimeUnit.SECONDS);
                            } catch (InterruptedException stopped) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        return false;
                    };
                    Map<String, Object> control = Map.of("hold", (java.util.function.BooleanSupplier) () -> {
                        held.set(true);
                        wire.cut();
                        try {
                            return asked.await(30, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (InterruptedException stopped) {
                            throw new IllegalStateException(stopped);
                        }
                    }, "release", (Runnable) released::countDown,
                            "store", (java.util.function.BiConsumer<String, Integer>) (type, n) -> stores.append("/row/" + type + n, "test.row." + type, Map.of("n", n)));
                    Drivers.answers(GeneratedApp.of("library", postgres), env, control, "[true, true, true, true, true, 'running', true, true]", TWO + """
                            scene();
                            shortPauses();
                            var store = (java.util.function.BiConsumer<String, Integer>) input.get("store");
                            for (int n = 1; n <= 30; n++) {
                                store.accept("a", n);
                                store.accept("b", n);
                            }
                            long half = store().head();
                            AtomicBoolean broken = new AtomicBoolean(true);
                            One one = new One("rows_1", "a");
                            One other = new One("rows_2", "b");
                            one.before = n -> {
                                if (n == 10 && broken.get()) {
                                    throw real();
                                }
                            };
                            subscriptions().insertOne(new Document(stored()).append("_id", "rows_2"));
                            follow(one);
                            boolean halted = state("halted");
                            follow(other);
                            boolean ahead = At.position("rows_2", half);
                            boolean underWay = ((java.util.function.BooleanSupplier) input.get("hold")).getAsBoolean();
                            for (int n = 31; n <= 50; n++) {
                                store.accept("a", n);
                                store.accept("b", n);
                            }
                            broken.set(false);
                            repair("retry");
                            boolean alone = until(5_000, () -> one.seen.size() == 50) && other.seen.size() == 30;
                            ((Runnable) input.get("release")).run();
                            long head = store().head();
                            boolean both = At.position("rows_1", head) & At.position("rows_2", head);
                            List<Integer> all = At.numbers(1, 50);
                            return List.of(halted, ahead, underWay, alone, both, stored().get("state"), one.seen.equals(all), other.seen.equals(all));""", "Feeds");
                }
            }
        }
    }

    // blueprint-test: R12-4.subscription-far-behind-loses-nothing
    @Test
    void subscriptionFarBehindLosesNothing() {
        Drivers.fresh("library", "[true, true, [], []]", TWO + """
                scene();
                subscriptions().insertOne(new Document(stored()).append("_id", "rows_2"));
                for (int n = 1; n <= 350; n++) {
                    put(n);
                }
                subscriptions().updateOne(new Document("_id", "rows_1"), new Document("$set", new Document("position", store().head())));
                One first = new One("rows_1", "a");
                One second = new One("rows_2", "a");
                CountDownLatch half = new CountDownLatch(1);
                second.before = n -> {
                    if (n == 120 && !half.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("nothing was appended");
                    }
                };
                follow(first);
                until(500, () -> false);
                follow(second);
                for (int n = 351; n <= 400; n++) {
                    put(n);
                    if (n == 375) {
                        half.countDown();
                    }
                }
                long head = store().head();
                boolean one = At.position("rows_1", head);
                boolean two = At.position("rows_2", head);
                return List.of(one, two, first.seen.equals(At.numbers(351, 400)) ? List.of() : first.seen,
                        second.seen.equals(At.numbers(1, 400)) ? List.of() : second.seen);""", "Feeds");
    }

    // blueprint-test: R11-4.restore-under-a-running-worker-halts
    @Test
    void restoreUnderARunningWorkerHalts() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres); Stores older = postgres ? null : Stores.fresh(false)) {
                Map<String, String> env = stores.env();
                try (BrokenWire wire = BrokenWire.before(env)) {
                    Runnable restore = () -> {
                        if (postgres) {
                            stores.sql("SET session_replication_role = replica", "DELETE FROM eventstore WHERE id > 1");
                        } else {
                            wire.target = BrokenWire.port(older.env().get("ESDB_URL"));
                        }
                        wire.cut();
                    };
                    Drivers.answers(GeneratedApp.of("library", postgres), env, Map.of("restore", restore),
                            "[true, ['halted', -3, 3], 'read-after', true, 3]", """
                            feed3();
                            shortPauses();
                            follow(new Numbered());
                            boolean done = quiet(3);
                            rest(300);
                            ((Runnable) input.get("restore")).run();
                            state("halted");
                            return List.of(done, status(), stored().get("event_type"),
                                    stored().getString("error").contains("the event store is not the one this read store has read"), at());""", "Feeds");
                }
            }
        }
    }

    // ---- a read that breaks off beside a blocked key --------------------------------------------------------

    /** Catches a feed that waits for its blocked key before it reads again: one key without an answer would hold up all others. */
    @Test
    void brokenReadGoesOnBesideABlockedKey() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Map<String, String> env = stores.env();
                try (BrokenWire wire = BrokenWire.before(env)) {
                    Drivers.answers(GeneratedApp.of("library", postgres), env, Map.of("cut", (Runnable) wire::cut), "[true, true, [1, 1, 2]]", """
                            scene();
                            put(1);
                            CountDownLatch started = new CountDownLatch(1);
                            CountDownLatch open = new CountDownLatch(1);
                            List<Integer> begun = new CopyOnWriteArrayList<>();
                            follow(new Numbered(n -> {
                                begun.add(n);
                                if (n == 1 && started.getCount() > 0) {
                                    started.countDown();
                                    open.await();
                                    throw outage();
                                }
                            }));
                            started.await();
                            ((Runnable) input.get("cut")).run();
                            rest(1_500);
                            put(2);
                            boolean beside = until(30_000, () -> handled.contains(2));
                            open.countDown();
                            return List.of(beside, quiet(2), begun.stream().sorted().toList());""", "Feeds");
                }
            }
        }
    }

    // ---- a stream that opens and fails ----------------------------------------------------------------------

    // blueprint-test: R11-10.stream-that-opens-and-fails-goes-on-counting
    @Test
    void streamThatOpensAndFailsGoesOnCounting() {
        try (Stores stores = Stores.fresh(false); StandIn store = StandIn.answering(request -> {
            boolean feed = request.path().endsWith("observe-events");
            Wait.pause(feed ? 20 : 0);
            return StandIn.Reply.of(200, feed ? "" : StandIn.END);
        })) {
            Drivers.answers(GeneratedApp.of("library", false), stores.env(), Map.of("url", store.url()),
                    "[true, [500, 1000, 2000, 4000, 8000, 16000, 30000, 30000], 1, 'retrying', 0]", """
                    scene();
                    shortPauses();
                    follow(new Numbered(), storeAt((String) input.get("url"), "token"));
                    boolean enough = until(30_000, () -> pauses.size() >= 8);
                    Set<Object> seen = new HashSet<>();
                    for (int i = 0; i < 30; i++) {
                        seen.add(Arrays.asList(stored().get("state"), stored().get("attempts"), stored().get("since")));
                        rest(10);
                    }
                    return List.of(enough, pauses.stream().limit(8).toList(), seen.size(), stored().get("state"), stored().get("attempts"));""", "Feeds");
        }
    }

    // ---- memory ---------------------------------------------------------------------------------------------

    // blueprint-test: R11-6.memory-does-not-grow-with-the-events
    @Test
    @Tag("full")
    void memoryDoesNotGrowWithTheEvents() {
        feed("[true, true, 'small']", """
                scene();
                AtomicInteger done = new AtomicInteger();
                Numbered rows = new Numbered() {
                    @Override
                    public void handle(Object event, Subscription.Event raw) {
                        done.incrementAndGet();
                    }
                };
                follow(rows);
                class Heap {
                    void fill(int from, int to) {
                        for (int n = from; n < to; n += 50) {
                            List<com.opencqrs.esdb.client.EventCandidate> batch = new ArrayList<>();
                            for (int i = n; i < n + 50; i++) {
                                batch.add(new com.opencqrs.esdb.client.EventCandidate("https://it", "/row/" + i % 50, A,
                                        Map.of("payload", Map.of("n", i, "text", "x".repeat(8_000)), Write.META, Map.of("correlationid", "c"))));
                            }
                            client().write(batch, List.of());
                        }
                    }

                    long live() throws Exception {
                        rest(1_500);
                        for (int i = 0; i < 3; i++) {
                            System.gc();
                            rest(200);
                        }
                        return java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
                    }
                }
                Heap heap = new Heap();
                heap.fill(0, 1_000);
                boolean first = until(60_000, () -> done.get() == 1_000);
                long before = heap.live();
                heap.fill(1_000, 5_000);
                boolean second = until(120_000, () -> done.get() == 5_000);
                long grown = heap.live() - before;
                return List.of(first, second, grown < 8_000_000 ? "small" : grown);""");
    }

    // ---- the end of a worker, and two of them ---------------------------------------------------------------

    // blueprint-test: R11-12.stopped-worker-sends-nothing-twice
    @Test
    void stoppedWorkerSendsNothingTwice() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres); StandIn mail = StandIn.answering(request -> {
                Wait.pause(1_500);
                return StandIn.Reply.of(201, "{}");
            })) {
                GeneratedApp app = GeneratedApp.of("external-systems", postgres);
                Map<String, String> env = stores.env();
                env.putAll(Map.of("POSTBOX_BASE_URL", mail.url(), "POSTBOX_API_KEY", "k", "APP_ROLE", "worker"));
                app.ask(stores.env(), Map.of(), """
                        web();
                        positions();
                        for (String id : List.of("a", "b", "c")) {
                            post("/listing/list-company", map("id", id, "name", "Firma", "email", id + "@example.org"));
                        }
                        return 1;""");
                try (RunningApp worker = app.start(env)) {
                    Wait.until(60, worker::output, () -> mail.requests.size() == 3);
                    long start = System.nanoTime();
                    worker.signal("TERM");
                    assertThat(worker.exit(30)).as(worker.output()).isZero();
                    assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(8_000);
                }
                try (RunningApp next = app.start(env)) {
                    next.awaitOutput("worker runs", 60);
                    Wait.pause(6_000);
                }
                assertThat(mail.requests).hasSize(3);
            }
        }
    }

    /** Catches a stop that waits for a store: the supervisor would kill the worker after its grace period. */
    @Test
    void workerEndsInTimeWhileItsStoresAreSilent() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Map<String, String> env = stores.env();
                GeneratedApp app = GeneratedApp.of("library", postgres);
                for (String silent : List.of("none", "events", "rows")) {
                    Map<String, String> wired = stores.env();
                    try (BrokenWire events = BrokenWire.before(wired); BrokenWire rows = BrokenWire.relay(env.get("MONGO_URL"))) {
                        wired.put("MONGO_URL", env.get("MONGO_URL").replaceAll(":\\d+", ":" + rows.port()));
                        wired.put("APP_ROLE", "worker");
                        try (RunningApp worker = app.start(wired)) {
                            worker.awaitOutput("worker runs", 60);
                            Wait.pause(1_500);
                            events.silent = silent.equals("events");
                            rows.silent = silent.equals("rows");
                            stores.append("/row/1", "test.row.a", Map.of("n", 1));
                            Wait.pause(1_000);
                            long start = System.nanoTime();
                            worker.signal("TERM");
                            assertThat(worker.exit(30)).as(silent + ": " + worker.output()).isZero();
                            assertThat((System.nanoTime() - start) / 1_000_000).as(silent).isLessThan(silent.equals("none") ? 8_000 : 13_000);
                        }
                    }
                }
            }
        }
    }

    // blueprint-test: R11-14.two-workers-take-effect-once
    @Test
    @Tag("full")
    void twoWorkersTakeEffectOnce() {
        // A sent command stays in the outbox for two ticks, so the other worker sends it as well.
        String pull = "                instances.updateOne(byId(instance), new Document(\"$pull\", new Document(\"outbox\"";
        GeneratedApp.Edit slow = new GeneratedApp.Edit("support/ProcessEngine.java", pull,
                "                java.util.concurrent.locks.LockSupport.parkNanos(2 * TICK_MS * 1_000_000);\n" + pull);
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres); StandIn mail = StandIn.answering(request -> StandIn.Reply.of(200, "{}"))) {
                GeneratedApp app = GeneratedApp.patched("library", postgres, slow);
                app.ask(stores.env(), Map.of(), "positions();\nreturn 1;");
                Map<String, String> env = stores.env();
                env.putAll(Map.of("MAILER_BASE_URL", mail.url(), "MAILER_API_KEY", "k", "APP_ROLE", "worker"));
                try (RunningApp one = app.start(env); RunningApp two = app.start(env)) {
                    one.awaitOutput("worker runs", 60);
                    two.awaitOutput("worker runs", 60);
                    Drivers.answers(app, stores.env(), Map.of(), "[true, true, 40, 40, 40, 0]", """
                            for (int n = 0; n < 40; n++) {
                                append("/loan/l" + n, "library.loan.loan-opened", map("id", "l" + n, "copyId", "c" + n, "readerId", "r1", "email", "r1@example.org",
                                        "title", "T", "status", "on-loan", "remindAt", "2020-01-01T00:00:00.000Z", "dueAt", "2020-01-02T00:00:00.000Z"));
                            }
                            java.util.function.Function<String, Long> stored = type -> store().recent(10_000).stream().filter(row -> row.get("event").equals(type)).count();
                            boolean charged = until(120_000, () -> stored.apply("library.fine.fine-charged") >= 40);
                            boolean sent = until(20_000, () -> collection("pm_loan_watch").countDocuments(new Document("outbox.0", new Document("$exists", true))) == 0);
                            until(2_000, () -> false);
                            return List.of(charged, sent, stored.apply("library.loan.borrower-reminded"), stored.apply("library.loan.loan-overdue"), stored.apply("library.fine.fine-charged"),
                                    collection("pm_loan_watch").countDocuments(new Document("halted", new Document("$ne", null)))
                                            + collection("subscriptions").countDocuments(new Document("state", "halted")));""");
                    java.util.Set<String> both = sent(one);
                    both.retainAll(sent(two));
                    assertThat(both).as("commands that both workers sent").hasSizeGreaterThanOrEqualTo(10);
                }
                assertThat(mail.requests.stream().map(request -> request.header("Idempotency-Key")).distinct()).hasSize(40);
                assertThat(mail.requests.size()).isLessThanOrEqualTo(80);
            }
        }
    }

    private static java.util.Set<String> sent(RunningApp worker) {
        return java.util.regex.Pattern.compile("process manager loan-watch: (\\S+) (?:accepted|rejected)").matcher(worker.output()).results()
                .map(line -> line.group(1)).collect(java.util.stream.Collectors.toSet());
    }

    // ---- the step count of an instance ----------------------------------------------------------------------

    /** A running loan whose record says that a step failed twice before, and a read store that refuses its next position. */
    private static void counted(boolean sameStep, java.util.function.BiConsumer<RunningApp, Document> then) {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Map<String, String> env = stores.env();
                env.put("APP_ROLE", "all");
                GeneratedApp app = GeneratedApp.of("library", postgres);
                try (RunningApp running = app.start(env).ready()) {
                    Map<String, Object> dates = Map.of("dueAt", "2099-01-01T00:00:00.000Z", "remindAt", "2098-01-01T00:00:00.000Z");
                    Map<String, Object> loan = new java.util.HashMap<>(dates);
                    loan.putAll(Map.of("copyId", "c1", "readerId", "r1", "email", "a@b.example", "title", "T"));
                    Object id = running.post("/circulation/open-loan", loan).object().get("id");
                    var instances = stores.database.getCollection("pm_loan_watch");
                    Document one = new Document("_id", id);
                    Wait.until(30, () -> "no instance\n" + running.output(), () -> instances.countDocuments(one) == 1);
                    long position = ((Number) instances.find(one).first().get("position")).longValue();
                    instances.updateOne(one, new Document("$set", new Document("timers", new Document()).append("nextDue", null).append("outbox", List.of())
                            .append("stepFailures", 2).append("failingStep", sameStep ? "event:" + (position + 1) : "timer:remind:a1")));
                    java.util.function.Consumer<Document> rule = validator -> stores.database.runCommand(
                            new Document("collMod", "pm_loan_watch").append("validator", validator).append("validationLevel", "strict"));
                    rule.accept(new Document("position", new Document("$lte", position)));
                    Map<String, Object> renewal = new java.util.HashMap<>(dates);
                    renewal.put("id", id);
                    assertThat(running.post("/circulation/renew-loan", renewal).status()).isEqualTo(200);
                    if (!sameStep) {
                        Wait.until(30, () -> "not refused twice\n" + running.output(), () -> instances.countDocuments(
                                new Document("stepFailures", 2).append("failingStep", "event:" + (position + 1))) == 1);
                        rule.accept(new Document());
                        Wait.until(30, () -> "not handled\n" + running.output(), () -> instances.countDocuments(new Document("position", position + 1)) == 1);
                        assertThat(app.ops(env, "status").code()).isZero();
                    }
                    then.accept(running, instances.find(one).first());
                }
            }
        }
    }

    // blueprint-test: R3-12.step-count-belongs-to-one-step
    @Test
    void stepCountBelongsToOneStep() {
        counted(false, (running, instance) -> {
            assertThat((List<?>) running.get("/health").object().get("haltedProcesses")).isEmpty();
            assertThat(running.output()).doesNotContain("CRITICAL");
            assertThat(instance).doesNotContainKeys("stepFailures", "failingStep");
        });
    }

    // blueprint-test: R3-12.third-failure-of-one-step-halts
    @Test
    void thirdFailureOfOneStepHalts() {
        counted(true, (running, instance) -> {
            Wait.until(30, () -> "nothing halted\n" + running.output(), () -> !((List<?>) running.get("/health").object().get("haltedProcesses")).isEmpty());
            assertThat(((Map<?, ?>) ((List<?>) running.get("/health").object().get("haltedProcesses")).getFirst()).get("attempts")).isEqualTo(3);
        });
    }
}
