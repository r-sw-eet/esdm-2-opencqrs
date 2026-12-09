package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The process engine of the generated library app while it runs: its tick, its sends side by side, and the fault schedules. */
class ProcessRunTest {

    private static Stores stores;

    @BeforeAll
    static void open() {
        stores = Stores.readStore(false);
    }

    @AfterAll
    static void close() {
        stores.close();
    }

    private static void loans(String expected, String body) {
        ProcessEngineTest.loans(stores, expected, body);
    }

    // ---- the tick -------------------------------------------------------------------------------------------

    // blueprint-test: S7.tick-loads-only-due-instances
    @Test
    void tickLoadsOnlyDueInstances() {
        loans("[1, ['loan-watch:due:a1:0']]", """
                List<Document> far = new ArrayList<>();
                for (int i = 0; i < 500; i++) {
                    far.add(base("_id", "far" + i, "timers", new Document("remind", new Document("armingId", "f").append("due", FUTURE)), "nextDue", FUTURE));
                }
                instances().insertMany(far);
                put(base("_id", "due", "state", new Document("id", "due"), "timers", new Document("remind", due("a1")), "nextDue", PAST));
                Sent sent = new Sent();
                LOADED.clear();
                engine(LOANS, sent).tick();
                until(3_000, () -> !sent.ids.isEmpty());
                return List.of(LOADED.size(), sent.ids);""");
    }

    // blueprint-test: S3-process.ticks-do-not-overlap
    @Test
    void ticksDoNotOverlap() {
        loans("[1, true, ['loan-watch:l1:a1:0']]", """
                put(base("timers", new Document("remind", due("a1")), "nextDue", PAST));
                AtomicInteger now = new AtomicInteger();
                AtomicInteger most = new AtomicInteger();
                AtomicInteger ticks = new AtomicInteger();
                hook = (name, method, arguments) -> {
                    if (method.equals("find") && String.valueOf(arguments[0]).contains("$lte")) {
                        most.accumulateAndGet(now.incrementAndGet(), Math::max);
                        ticks.incrementAndGet();
                        Thread.sleep(3 * ProcessEngine.TICK_MS);
                        now.decrementAndGet();
                    }
                };
                Sent sent = new Sent();
                var engine = engine(LOANS, sent);
                engine.start();
                until(60_000, () -> ticks.get() >= 4 && !sent.ids.isEmpty());
                engine.stop();
                hook = null;
                return List.of(most.get(), ticks.get() >= 4, sent.ids);""");
    }

    // blueprint-test: R7-9.waiting-instances-starve-nobody
    @Test
    void waitingInstancesStarveNobody() {
        loans("[true, true]", """
                List<Document> waiting = new ArrayList<>();
                for (int i = 0; i < ProcessEngine.TICK_PAGE; i++) {
                    waiting.add(base("_id", "a%04d".formatted(i), "outbox", List.of(charge("id", "loan-watch:a%04d:1:0".formatted(i)))));
                }
                instances().insertMany(waiting);
                Sent sent = new Sent();
                sent.first = id -> {
                    if (id.startsWith("loan-watch:a")) {
                        throw Failure.rethrow(outage());
                    }
                };
                var engine = engine(LOANS, sent);
                // Five failed sends each give a pause of 8 s, longer than the rest of this test.
                var pauses = ProcessEngine.class.getDeclaredField("pauses");
                pauses.setAccessible(true);
                var pause = Class.forName(ProcessEngine.class.getName() + "$Pause").getDeclaredConstructors()[0];
                pause.setAccessible(true);
                for (Document one : waiting) {
                    ((Map<String, Object>) pauses.get(engine)).put("loan-watch:" + one.get("_id") + ":1:0", pause.newInstance(5, System.currentTimeMillis() + 60_000));
                }
                put(base("_id", "z1", "outbox", List.of(charge("id", "loan-watch:z1:1:0"))),
                        base("_id", "z2", "state", new Document("id", "z2"), "timers", new Document("remind", due("a1")), "nextDue", PAST));
                engine.tick();
                boolean both = until(3_000, () -> sent.ids.size() == 2);
                return List.of(both, Set.copyOf(sent.ids).equals(Set.of("loan-watch:z1:1:0", "loan-watch:z2:a1:0")));""");
    }

    // blueprint-test: R7-16.null-date-cancels-the-arming
    @Test
    void nullDateCancelsTheArming() {
        loans("[2, {}, true, 1, [], []]", """
                put(base("timers", new Document("remind", due("a1")), "nextDue", PAST));
                var lines = logged(ProcessEngine.class);
                Sent sent = new Sent();
                var engine = engine(LOANS, sent);
                engine.handle(renewed(2, "remindAt", null));
                Document stepped = get();
                ticks(engine, 200);
                return List.of(stepped.get("position"), stepped.get("timers"), stepped.containsKey("nextDue") && stepped.get("nextDue") == null,
                        lines.stream().filter(line -> line.startsWith("WARN") && line.contains("remind")).count(), owed(get()), sent.ids);""");
    }

    // blueprint-test: R8-4.far-timer-does-not-spin
    @Test
    void farTimerDoesNotSpin() {
        loans("[true, true]", """
                List<Integer> reads = new ArrayList<>();
                for (boolean far : List.of(false, true)) {
                    empty();
                    String due = Times.text(java.time.Instant.now().plus(30, java.time.temporal.ChronoUnit.DAYS));
                    put(far ? base("timers", new Document("remind", new Document("armingId", "a1").append("due", due)), "nextDue", due) : base());
                    var engine = engine(LOANS, new Sent());
                    engine.prepare();
                    READS.set(0);
                    engine.start();
                    until(3_000, () -> false);
                    reads.add(READS.get());
                    engine.stop();
                }
                return List.of(reads.get(0) > 0, reads.get(1) < 2 * reads.get(0));""");
    }

    // blueprint-test: R8-5.failed-background-read-is-survived
    @Test
    void failedBackgroundReadIsSurvived() {
        loans("[true, 2, true, true]", """
                put(base());
                var lines = logged(ProcessEngine.class);
                AtomicInteger failed = new AtomicInteger();
                Sent sent = new Sent();
                var engine = engine(LOANS, sent);
                engine.prepare();
                engine.start();
                closing(engine::stop);
                until(600, () -> false);
                hook = (name, method, arguments) -> {
                    String filter = method.equals("find") ? String.valueOf(arguments[0]) : "";
                    if (filter.contains("nextDue") && !filter.contains("$lte") && !filter.contains("$exists") && failed.get() < 2) {
                        throw failed.getAndIncrement() == 0 ? outage() : new IllegalStateException("boom");
                    }
                };
                long start = System.currentTimeMillis();
                engine.handle(renewed(2, "remindAt", Times.text(java.time.Instant.now().plusMillis(1_200))));
                boolean fired = until(8_000, () -> !sent.ids.isEmpty());
                return List.of(fired, failed.get(), System.currentTimeMillis() - start >= 1_190, lines.stream().filter(line -> line.startsWith("ERROR")).count() >= 2);""");
    }

    // ---- sends side by side ---------------------------------------------------------------------------------

    // blueprint-test: S3-process.instances-step-side-by-side
    @Test
    void instancesStepSideBySide() {
        loans("[true, 2, true, 3, true]", """
                put(base("outbox", List.of(charge())), base("_id", "l2", "state", new Document("id", "l2"), "timers", new Document("remind", due("a1")), "nextDue", PAST));
                CountDownLatch open = new CountDownLatch(1);
                AtomicBoolean hangs = new AtomicBoolean();
                Sent sent = new Sent();
                sent.first = id -> {
                    if (id.equals("loan-watch:l1:1:0")) {
                        hangs.set(true);
                        try {
                            open.await();
                        } catch (InterruptedException e) {
                            throw Failure.rethrow(e);
                        }
                    }
                };
                var engine = engine(LOANS, sent);
                engine.start();
                closing(engine::stop);
                until(5_000, hangs::get);
                engine.handle(held(2, "id", "l2"));
                Object position = get("l2").get("position");
                boolean fired = until(5_000, () -> sent.ids.contains("loan-watch:l2:a1:0"));
                engine.handle(held(3, "id", "l2"));
                boolean still = owed(get()).size() == 1;
                open.countDown();
                return List.of(hangs.get(), position, fired, get("l2").get("position"), still);""");
    }

    // blueprint-test: S3-process.resend-waits-its-delay
    @Test
    void resendWaitsItsDelay() {
        loans("[true, true, true, true, false, true]", """
                put(base("outbox", List.of(charge())));
                List<Long> times = new CopyOnWriteArrayList<>();
                var engine = engine(LOANS, (type, data, meta) -> {
                    times.add(System.nanoTime() / 1_000_000);
                    throw Errors.concurrentWrite("f1", "lost", null);
                });
                engine.start();
                until(20_000, () -> times.size() == 5);
                engine.stop();
                List<Object> out = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    out.add(times.get(i + 1) - times.get(i) >= 500L << i);
                }
                out.add(get().containsKey("failures"));
                out.add(get().get("halted") == null);
                return out;""");
    }

    // blueprint-test: S3-process.send-and-step-counts-are-apart
    @Test
    void sendAndStepCountsAreApart() {
        loans("[true, 2, 2, {'id': 'loan-watch:l1:1:0', 'type': 'charge-fine'}, 3]", """
                put(base("outbox", List.of(charge()), "failures", 2));
                AtomicBoolean reachable = new AtomicBoolean();
                AtomicInteger runs = new AtomicInteger();
                var engine = engine(before("loan-renewed", fails(runs, Kit::real, Kit::real, null)), (type, data, meta) -> {
                    throw Failure.rethrow(reachable.get() ? real() : outage());
                });
                engine.handle(renewed(2));
                Document after = get();
                reachable.set(true);
                ticksUntil(engine, () -> get().get("halted") != null);
                Document halted = get().get("halted", Document.class);
                return List.of(after.get("halted") == null, after.get("failures"), after.get("position"), halted.get("command"), halted.get("attempts"));""");
    }

    // blueprint-test: S4.eight-instances-send-at-once
    @Test
    void eightInstancesSendAtOnce() {
        loans("[8, true, 24, 24]", """
                var other = new ProcessManager.Definition("loan-echo", LOANS.correlationField(), LOANS.stateDefaults(), LOANS.feed(), LOANS.startsWhen(),
                        LOANS.endsWhen(), LOANS.timers(), LOANS.reactions());
                List<String> sent = new CopyOnWriteArrayList<>();
                AtomicInteger now = new AtomicInteger();
                AtomicInteger most = new AtomicInteger();
                CountDownLatch open = new CountDownLatch(1);
                ProcessEngine.Sender sender = (type, data, meta) -> {
                    most.accumulateAndGet(now.incrementAndGet(), Math::max);
                    try {
                        open.await();
                    } catch (InterruptedException e) {
                        throw Failure.rethrow(e);
                    }
                    sent.add(String.valueOf(meta.get(Write.CAUSATION)));
                    now.decrementAndGet();
                };
                store0().getCollection(other.collection()).drop();
                List<ProcessEngine> engines = new ArrayList<>();
                for (var definition : List.of(LOANS, other)) {
                    List<Document> owing = new ArrayList<>();
                    for (int i = 0; i < 12; i++) {
                        owing.add(base("_id", "l" + i, "outbox", List.of(charge("id", definition.name() + ":l" + i + ":1:0"))));
                    }
                    store0().getCollection(definition.collection()).insertMany(owing);
                    var engine = engine(definition, sender);
                    closing(engine::stop);
                    engine.start();
                }
                until(5_000, () -> now.get() == 8);
                until(1_000, () -> false);
                int at = now.get();
                open.countDown();
                boolean all = until(10_000, () -> sent.size() == 24);
                until(1_000, () -> false);
                store0().getCollection(other.collection()).drop();
                return List.of(Math.max(at, most.get()), all, sent.size(), Set.copyOf(sent).size());""");
    }

    // ---- crashes --------------------------------------------------------------------------------------------

    // blueprint-test: P0006-6.sent-command-is-not-repeated-after-a-crash
    @Test
    void sentCommandIsNotRepeatedAfterACrash() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores both = Stores.fresh(postgres)) {
                Object answer = GeneratedApp.of("library", postgres).ask(both.env(), Map.of(), """
                        var field = app.library.processes.LoanWatchProcessManager.class.getDeclaredField("engine");
                        field.setAccessible(true);
                        var charging = (ProcessEngine) field.get(bean(app.library.processes.LoanWatchProcessManager.class));
                        var loans = bean(app.library.write.circulation.loan.LoanCommands.class);
                        var renewing = engine(LOANS, (type, data, meta) -> loans.runRenewLoan(data, meta));
                        storeOpened("l1");
                        // A renewed loan may be renewed again, so only the causation tells the second one.
                        var renew = new Document("id", "loan-watch:l1:1:0").append("command", "renew-loan").append("type", "library.loan.renew-loan")
                                .append("data", new Document("id", "l1").append("remindAt", FUTURE).append("dueAt", LATER));
                        List<Object> out = new ArrayList<>();
                        for (boolean charges : List.of(true, false)) {
                            var engine = charges ? charging : renewing;
                            put(base("outbox", List.of(charges ? charge() : renew)));
                            engine.dispatch("l1");
                            int once = owed(get()).size();
                            put(base("outbox", List.of(charges ? charge() : renew)));
                            var lines = logged(ProcessEngine.class);
                            engine.dispatch("l1");
                            String type = charges ? "library.fine.fine-charged" : "library.loan.loan-renewed";
                            out.add(Arrays.asList(once, owed(get()), store().recent(100).stream().filter(event -> event.get("event").equals(type)).count(),
                                    get().containsKey("failures"), lines.stream().filter(line -> line.startsWith("WARN")).count()));
                        }
                        return out;""",
                        "Loans");
                assertThat(Vectors.canonical(answer)).as(both.name).isEqualTo("[[0,[],1,false,0],[0,[],1,false,0]]");
            }
        }
    }

    private static final String FAULTS = ProcessVectorsTest.SCHEDULE + """
            class World {
                final Map<?, ?> events;
                final Schedule schedule = new Schedule();
                final List<Object> effects = Collections.synchronizedList(new ArrayList<>());
                final Map<String, String> seen = new ConcurrentHashMap<>();
                final List<String> wrong = new CopyOnWriteArrayList<>();
                java.util.function.Consumer<String> before = id -> {};
                java.util.function.Consumer<String> after = id -> {};

                World(Map<?, ?> events) {
                    this.events = events;
                }

                class Life implements AutoCloseable {
                    final AtomicBoolean dead = new AtomicBoolean();
                    final AtomicInteger writes = new AtomicInteger();
                    int limit = Integer.MAX_VALUE;
                    final ProcessEngine engine = new ProcessEngine(LOANS, hooked(store0(), (name, method, arguments) -> {
                        boolean write = method.startsWith("update") || method.startsWith("insert") || method.startsWith("delete") || method.startsWith("findOneAnd");
                        if (dead.get() || write && writes.incrementAndGet() > limit) {
                            dead.set(true);
                            throw new Failure.Stopped("killed");
                        }
                    }), (type, data, meta) -> {
                        if (dead.get()) {
                            throw new Failure.Stopped("killed");
                        }
                        receive(String.valueOf(meta.get(Write.CAUSATION)), type, data);
                    }, STEADY);

                    void give(Map<String, Object> event) {
                        try {
                            engine.handle(new ProcessManager.FeedEvent((String) event.get("id"), ((Number) event.get("position")).longValue(),
                                    (String) event.get("type"), (String) event.get("time"), (Map<String, Object>) event.get("data")));
                        } catch (Failure.Stopped killed) {
                            if (!dead.get()) {
                                throw killed;
                            }
                        }
                    }

                    void tick() throws Exception {
                        var pauses = ProcessEngine.class.getDeclaredField("pauses");
                        pauses.setAccessible(true);
                        ((Map<?, ?>) pauses.get(engine)).clear();
                        try {
                            engine.tick();
                        } catch (Failure.Stopped killed) {
                            if (!dead.get()) {
                                throw killed;
                            }
                        }
                    }

                    void settle(String instance, boolean halts) throws Exception {
                        long end = System.currentTimeMillis() + 20_000;
                        while (!dead.get() && !idle(instance) && !(halts && Loans.get(instance).get("halted") != null)) {
                            if (System.currentTimeMillis() > end) {
                                throw new AssertionError("never idle: " + Loans.get(instance));
                            }
                            tick();
                            Thread.sleep(1);
                        }
                    }

                    @Override
                    public void close() {
                        engine.stop();
                    }
                }

                void receive(String id, String type, Map<String, Object> data) {
                    before.accept(id);
                    String text = JSON.writeValueAsString(data);
                    String first = seen.putIfAbsent(id, text);
                    if (first == null) {
                        effects.add(map("id", id, "type", type, "data", data));
                    } else if (!first.equals(text)) {
                        wrong.add(id + " came with other data");
                    }
                    after.accept(id);
                }

                boolean idle(String instance) {
                    Document now = Loans.get(instance);
                    return now == null || owed(now).isEmpty() && now.get("parked") == null
                            && (now.getString("nextDue") == null || now.getString("nextDue").compareTo(Times.now()) > 0);
                }

                long position(String instance) {
                    Document now = Loans.get(instance);
                    return now == null ? -1 : ((Number) now.get("position")).longValue();
                }

                void run(List<Map<String, Object>> steps, Map<String, Object> step) throws Exception {
                    String instance = (String) step.get("instance");
                    Map<String, Object> event = schedule.event(events, step);
                    String fault = (String) step.get("fault");
                    long position = position(instance);
                    AtomicBoolean failed = new AtomicBoolean();
                    before = id -> {
                        if (fault.equals("halt") || fault.equals("lost-send") && failed.compareAndSet(false, true)) {
                            throw fault.equals("halt") ? new IllegalStateException("boom") : Failure.rethrow(outage());
                        }
                    };
                    after = id -> {
                        if (fault.equals("lost-answer") && failed.compareAndSet(false, true)) {
                            throw Failure.rethrow(outage());
                        }
                    };
                    try (Life life = new Life(); Life second = new Life()) {
                        int at = ((Number) step.get("at")).intValue();
                        if (fault.equals("older") && at > 1) {
                            Map<String, Object> older = steps.get(at / 2 - 1);
                            life.give(schedule.event(events, older));
                        }
                        if (fault.equals("rival")) {
                            List<Throwable> broken = new CopyOnWriteArrayList<>();
                            List<Thread> both = List.of(life, second).stream().map(one -> Thread.startVirtualThread(() -> {
                                try {
                                    one.give(event);
                                    one.settle(instance, false);
                                } catch (Throwable thrown) {
                                    broken.add(thrown);
                                }
                            })).toList();
                            for (Thread one : both) {
                                one.join();
                            }
                            if (!broken.isEmpty()) {
                                throw new AssertionError("a rival broke", broken.getFirst());
                            }
                        } else {
                            if (fault.equals("kill")) {
                                life.limit = ((Number) step.get("after")).intValue();
                            }
                            life.give(event);
                            if (fault.equals("again")) {
                                life.give(event);
                            }
                            life.settle(instance, fault.equals("halt"));
                            if (life.dead.get()) {
                                second.give(event);
                                second.settle(instance, false);
                            }
                        }
                        Document halted = Loans.get(instance);
                        if (fault.equals("halt") && halted != null && halted.get("halted") != null) {
                            life.give(event);
                            life.tick();
                            life.tick();
                            if (!halted.get("halted").equals(Loans.get(instance).get("halted"))) {
                                wrong.add("step " + at + " changed the halt");
                            }
                            String id = halted.getEmbedded(List.of("halted", "command", "id"), String.class);
                            before = any -> {};
                            Object code = (step.get("repair").equals("retry") ? ops("retry-instance", "pm_loan_watch_1", instance)
                                    : ops("skip-instance", "pm_loan_watch_1", instance, id)).get("code");
                            if (!code.equals(0)) {
                                wrong.add("step " + at + " was not repaired");
                            }
                            life.settle(instance, false);
                        }
                        Document now = Loans.get(instance);
                        if (position(instance) < position || now != null && now.get("halted") != null) {
                            wrong.add("step " + at + " left " + now);
                        }
                    }
                }

                /** Arming ids by the order in which they appear, first in the commands and then in the records. */
                Object named(List<?> sent, List<?> records) {
                    String text = JSON.writeValueAsString(List.of(sent, records));
                    var arming = java.util.regex.Pattern.compile("(?<=\\"loan-watch:i[12]:)[^:\\"]*[^0-9:\\"][^:\\"]*(?=:)|(?<=\\"armingId\\":\\")[^\\"]+").matcher(text);
                    Map<String, String> names = new LinkedHashMap<>();
                    return arming.replaceAll(found -> names.computeIfAbsent(found.group(), key -> "arming" + names.size()));
                }
            }
            """;

    private static long seedOf(Vectors.Case one) {
        return ((Number) one.input().get("seed")).longValue();
    }

    private static void faults(LongStream seeds, boolean fromVectors) {
        Vectors.Suite suite = Vectors.load("pm-schedule");
        Map<String, Object> expected = new java.util.LinkedHashMap<>();
        if (fromVectors) {
            suite.cases().stream().filter(one -> seedOf(one) <= 20).forEach(one -> expected.put(String.valueOf(one.input().get("seed")), one.expect().get("value")));
        }
        List<Long> all = seeds.boxed().toList();
        assertThat(expected.size()).isEqualTo(fromVectors ? all.size() : 0);
        for (boolean postgres : VectorsTest.TARGETS) {
            Object wrong = GeneratedApp.of("library", postgres).ask(stores.env(), Map.of("seeds", all, "expected", expected, "data", suite.data()), FAULTS + """
                    List<Object> wrong = new ArrayList<>();
                    Failure.pause = millis -> Thread.sleep(1);
                    Map<?, ?> events = (Map<?, ?>) ((Map<?, ?>) input.get("data")).get("events");
                    for (Object seed : (List<?>) input.get("seeds")) {
                        empty();
                        World world = new World(events);
                        List<Map<String, Object>> steps = world.schedule.steps(((Number) seed).longValue());
                        Object stated = ((Map<?, ?>) input.get("expected")).get(String.valueOf(seed));
                        Map<?, ?> expect = stated != null ? (Map<?, ?>) stated : world.schedule.expected(events, steps);
                        for (Map<String, Object> step : steps) {
                            world.run(steps, step);
                        }
                        List<Object> sent = new ArrayList<>();
                        for (Object one : (List<?>) expect.get("sent")) {
                            Map<?, ?> command = (Map<?, ?>) one;
                            sent.add(map("id", command.get("id"), "type", command.get("type"), "data", command.get("data")));
                        }
                        List<Document> records = instances().find().sort(new Document("_id", 1)).into(new ArrayList<>());
                        Object want = world.named(sorted(sent), sorted((List<?>) expect.get("records")));
                        Object got = world.named(sorted(world.effects), sorted(records));
                        if (!want.equals(got)) {
                            wrong.add("seed " + seed + ": got " + got + ", want " + want);
                        }
                        world.wrong.forEach(text -> wrong.add("seed " + seed + ": " + text));
                    }
                    empty();
                    return wrong;""", "Loans");
            assertThat((List<?>) wrong).as(postgres ? "postgres" : "eventsourcingdb").isEmpty();
        }
    }

    // blueprint-test: P0006-5.faults-of-a-seed-change-nothing
    @Test
    void faultsOfASeedChangeNothing() {
        faults(LongStream.rangeClosed(1, 20), true);
    }

    // blueprint-test: P0006-5.faults-of-many-seeds-change-nothing
    @Test
    @Tag("full")
    void faultsOfManySeedsChangeNothing() {
        faults(LongStream.rangeClosed(1, 200), false);
    }
}
