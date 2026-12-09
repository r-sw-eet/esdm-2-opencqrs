package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** A process manager's timers against its feed: what is stored comes first, and an older read store repeats nothing. */
class TimerOrderTest {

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

    // ---- due timers and the feed ----------------------------------------------------------------------------

    // blueprint-test: R11-1.stored-event-comes-before-a-due-timer
    @Test
    void storedEventComesBeforeADueTimer() {
        Drivers.fresh("library", "[['l2'], ['c-l1']]", """
                positions();
                storeOpened("l1");
                storeReturned("l1");
                storeOpened("l2");
                Sent sent = new Sent();
                Watch watch = new Watch(LOANS, sent);
                watch.first = raw -> {
                    if (raw.type().endsWith("loan-returned")) {
                        java.util.concurrent.locks.LockSupport.parkNanos(2_500_000_000L);
                    }
                };
                watch.go();
                until(20_000, () -> !sent.of("remind-borrower").isEmpty() && !sent.of("shelve-copy").isEmpty());
                until(1_000, () -> false);
                return List.of(sent.of("remind-borrower"), sent.of("shelve-copy"));""", "Loans");
    }

    // blueprint-test: R11-1.repaired-instance-applies-its-inbox-first
    @Test
    void repairedInstanceAppliesItsInboxFirst() {
        loans("[['shelve-copy'], true, {}]", """
                put(base("state", new Document("id", "l1").append("copyId", "c1"), "timers", new Document("remind", due("a1")), "nextDue", PAST, "parked", true));
                holdBack(returned(2));
                Sent sent = new Sent();
                var engine = engine(LOANS, sent);
                for (int i = 0; i < 4; i++) {
                    engine.tick();
                    until(300, () -> false);
                }
                return List.of(sent.types, get().get("retired"), get().get("timers"));""");
    }

    // blueprint-test: R11-1.replay-fires-nothing-early
    @Test
    void replayFiresNothingEarly() {
        Drivers.fresh("library", "[true, 0, 300]", """
                positions();
                for (int n = 0; n < 300; n++) {
                    storeOpened("m" + n);
                }
                for (int n = 0; n < 300; n++) {
                    storeReturned("m" + n);
                }
                Sent sent = new Sent();
                new Watch(LOANS, sent).go();
                boolean all = until(120_000, () -> sent.of("shelve-copy").size() == 300);
                until(600, () -> false);
                return List.of(all, sent.of("remind-borrower").size(), Set.copyOf(sent.of("shelve-copy")).size());""", "Loans");
    }

    // blueprint-test: R11-1.timer-fires-under-steady-traffic
    @Test
    void timerFiresUnderSteadyTraffic() {
        loans("[[0, 0, 1, 1, 1, 1], 1]", """
                put(base("timers", new Document("remind", due("a1")), "nextDue", PAST));
                Reads feed = new Reads();
                Sent sent = new Sent();
                var engine = engine(LOANS, sent, feed);
                List<Integer> fired = new ArrayList<>();
                for (long newest = 100; newest < 160; newest += 10) {
                    feed.newest = newest;
                    feed.reached = newest - 15;
                    engine.tick();
                    boolean stays = get().get("timers", Document.class).containsKey("remind");
                    until(stays ? 100 : 3_000, () -> !sent.ids.isEmpty());
                    fired.add(sent.ids.size());
                }
                return List.of(fired, feed.asked.get());""");
    }

    // blueprint-test: R11-1.halted-feed-fires-no-timer
    @Test
    void haltedFeedFiresNoTimer() {
        loans("[['charge-fine'], ['charge-fine', 'remind-borrower'], 2]", """
                put(base("timers", new Document("remind", due("a1")), "nextDue", PAST),
                        base("_id", "l2", "state", new Document("id", "l2"), "outbox", List.of(charge("id", "loan-watch:l2:1:0"))));
                Reads feed = new Reads();
                feed.newest = 9L;
                feed.reached = 8L;
                Sent sent = new Sent();
                var engine = engine(LOANS, sent, feed);
                for (int i = 0; i < 4; i++) {
                    engine.tick();
                    until(200, () -> false);
                }
                List<String> behind = List.copyOf(sent.types);
                feed.reached = 9L;
                engine.tick();
                until(3_000, () -> sent.types.size() == 2);
                List<String> there = List.copyOf(sent.types);
                until(3_000, () -> owed(get()).isEmpty());
                put(base("timers", new Document("remind", due("a1")), "nextDue", PAST));
                feed.asks = () -> {
                    throw Failure.rethrow(outage());
                };
                engine.tick();
                until(300, () -> false);
                return List.of(behind, there, sent.types.size());""");
    }

    // blueprint-test: R11-1.restored-event-store-fires-no-timer
    @Test
    void restoredEventStoreFiresNoTimer() {
        loans("[[0, 0, 0, 0], 1]", """
                put(base("timers", new Document("remind", due("a1")), "nextDue", PAST));
                Reads feed = new Reads();
                Sent sent = new Sent();
                var engine = engine(LOANS, sent, feed);
                class Four {
                    int ticks(Long newest, boolean running) throws Exception {
                        feed.newest = newest;
                        feed.running = running;
                        for (int i = 0; i < 4; i++) {
                            engine.tick();
                            until(100, () -> false);
                        }
                        return sent.ids.size();
                    }
                }
                feed.reached = 7L;
                Four four = new Four();
                List<Integer> none = List.of(four.ticks(1L, true), four.ticks(null, true), four.ticks(7L, false), four.ticks(7L, false));
                return List.of(none, four.ticks(7L, true));""");
    }

    /** The state a timer asks for is the one of its feed, in every state a feed has. */
    @Test
    void onlyARunningFeedLetsTimersFire() {
        Drivers.fresh("library", "[false, true, false, false]", """
                positions();
                String id = "pm_loan_watch_1";
                var feed = Subscription.feed(id, store(), registry());
                List<Object> out = new ArrayList<>(List.of(feed.running()));
                Kit.run(definition(app.library.processes.LoanWatchProcessManager.class));
                until(10_000, feed::running);
                out.add(feed.running());
                var event = new Registry.EventRef("1", "t");
                registry().retrying(id, event, "away", 0);
                out.add(feed.running());
                registry().passed(id, event);
                registry().halt(id, event, "boom", 3);
                out.add(feed.running());
                return out;""", "Loans");
    }

    // blueprint-test: R11-1.event-between-the-two-reads-is-no-restore
    @Test
    void eventBetweenTheTwoReadsIsNoRestore() {
        loans("[1, 1]", """
                put(base("timers", new Document("remind", due("a1")), "nextDue", PAST));
                Reads feed = new Reads();
                feed.reached = 7L;
                feed.asks = () -> {
                    feed.reached = 8L;
                    return 7L;
                };
                Sent sent = new Sent();
                var engine = engine(LOANS, sent, feed);
                engine.tick();
                until(3_000, () -> !sent.ids.isEmpty());
                int first = sent.ids.size();
                engine.tick();
                until(300, () -> false);
                return List.of(first, sent.ids.size());""");
    }

    // ---- the id of an arming --------------------------------------------------------------------------------

    // blueprint-test: R11-3.older-read-store-repeats-no-firing
    @Test
    void olderReadStoreRepeatsNoFiring() {
        Drivers.fresh("library", "[true, true, 1]", """
                positions();
                var engineField = app.library.processes.LoanWatchProcessManager.class.getDeclaredField("engine");
                engineField.setAccessible(true);
                var manager = bean(app.library.processes.LoanWatchProcessManager.class);
                var engine = (ProcessEngine) engineField.get(manager);
                storeOpened("l1");
                Callable<Long> reminded = () -> store().load("/loan/l1").stream().filter(event -> event.type().endsWith("borrower-reminded")).count();
                manager.begin();
                closing(manager::stop);
                Kit.run(manager);
                boolean first = until(20_000, () -> reminded.call() == 1 && settled() && get().getList("outbox", Object.class).isEmpty());
                var opened = store().load("/loan/l1").getFirst();
                // As it was before the loan was opened; the loan is renewed meanwhile, so nothing but the id refuses a second reminder.
                instances().deleteMany(new Document());
                storeRenewed("l1", "remindAt", FUTURE);
                settled();
                engine.handle(new ProcessManager.FeedEvent(opened.id(), opened.position(), opened.type(), Times.text(opened.time()), opened.payload()));
                boolean again = until(20_000, () -> owed(get()).isEmpty() && !get().get("timers", Document.class).containsKey("remind"));
                until(1_000, () -> false);
                return List.of(first, again, reminded.call());""", "Loans");
    }

    // blueprint-test: R11-3.random-arming-id-stays-valid
    @Test
    void randomArmingIdStaysValid() {
        loans("[['remind-borrower'], {}]", """
                put(base("timers", new Document("remind", due("6f9619ff-8b86-4d01-b42d-00cf4fc964ff")), "nextDue", PAST));
                Sent sent = new Sent();
                var engine = engine(LOANS, sent);
                for (int i = 0; i < 3; i++) {
                    engine.tick();
                    until(300, () -> false);
                }
                return List.of(sent.types, get().get("timers"));""");
    }

    // ---- who an event belongs to ----------------------------------------------------------------------------

    // blueprint-test: R11-9.event-without-the-correlation-field-is-passed-over
    @Test
    void eventWithoutTheCorrelationFieldIsPassedOver() {
        Drivers.fresh("library", "[true, 'running', 0, ['', 'l1'], 1, 3]", """
                positions();
                var lines = logged(null);
                Watch watch = new Watch(LOANS, new Sent());
                put(base("_id", "", "state", new Document("id", "")));
                append("/loan/bad", "library.loan.loan-renewed", map("remindAt", PAST, "dueAt", FUTURE, "status", "on-loan"));
                storeRenewed("bad", "id", null);
                storeRenewed("bad", "id", "");
                storeOpened("l1", "remindAt", FUTURE);
                watch.go();
                boolean done = until(20_000, () -> get("l1") != null) && settled();
                List<String> ids = new ArrayList<>();
                instances().find().forEach(one -> ids.add(one.getString("_id")));
                return List.of(done, watching().get("state"), watching().get("attempts"), ids.stream().sorted().toList(), get("").get("position"),
                        lines.stream().filter(line -> line.startsWith("WARN") && line.contains("belongs to no instance")).count());""", "Loans");
    }

    // ---- starts ---------------------------------------------------------------------------------------------

    // blueprint-test: R11-13.skipped-start-is-no-start
    @Test
    void skippedStartIsNoStart() {
        Drivers.fresh("library", "[true, 0, [{}, null, 0], ['remind']]", """
                positions();
                Failure.pause = millis -> Thread.sleep(1);
                AtomicBoolean broken = new AtomicBoolean(true);
                Sent sent = new Sent();
                Watch watch = new Watch(before("loan-opened", () -> {
                    if (broken.get()) {
                        throw new IllegalStateException("boom");
                    }
                }), sent);
                storeOpened("l1");
                watch.go();
                boolean halted = until(20_000, () -> get() != null && get().get("halted") != null);
                broken.set(false);
                Object code = ops("skip-instance", "pm_loan_watch_1", "l1", get().getEmbedded(List.of("halted", "event", "id"), String.class)).get("code");
                until(10_000, () -> get().get("parked") == null);
                storeRenewed("l1");
                settled();
                until(1_000, () -> false);
                List<Object> between = Arrays.asList(get().get("timers"), get().get("halted"), sent.ids.size());
                storeOpened("l1", "remindAt", FUTURE);
                settled();
                until(10_000, () -> !get().get("timers", Document.class).isEmpty());
                return List.of(halted, code, between, get().get("timers", Document.class).keySet());""", "Loans");
    }

    // blueprint-test: R11-13.null-position-is-an-older-record
    @Test
    void nullPositionIsAnOlderRecord() {
        Drivers.fresh("library", "[true, [[true, true], [true, true]], true]", """
                positions();
                Document none = new Document("_id", "none").append("state", new Document("id", "none"));
                Document empty = new Document("_id", "null").append("state", new Document("id", "null")).append("position", null);
                Document fresh = new Document("_id", "fresh").append("state", new Document("id", "fresh")).append("position", -1);
                Watch watch = new Watch(LOANS, new Sent());
                put(none, empty, fresh);
                for (String id : List.of("none", "null", "fresh")) {
                    storeRenewed(id, "remindAt", FUTURE);
                }
                watch.first = raw -> {};
                Kit.run(watch);
                boolean done = settled();
                List<Object> older = new ArrayList<>();
                for (String id : List.of("none", "null")) {
                    older.add(List.of(get(id).get("timers") instanceof Document timers && timers.containsKey("remind"),
                            get(id).get("position") instanceof Number at && at.longValue() == store().load("/loan/" + id).getFirst().position()));
                }
                return List.of(done, older, fresh.equals(get("fresh")));""", "Loans");
    }

    // blueprint-test: R11-13.timer-keeps-a-missing-position
    @Test
    void firingKeepsAnOlderRecordLive() {
        loans("[['l1', 'l2'], [false, null], [true, 9], [true, 10]]", """
                Document missing = base("timers", new Document("remind", due("a1")), "nextDue", PAST);
                missing.remove("position");
                put(missing);
                put(base("_id", "l2", "state", new Document("id", "l2"), "timers", new Document("remind", due("a2")), "nextDue", PAST, "position", null));
                Sent sent = new Sent();
                var engine = engine(LOANS, sent);
                engine.tick();
                until(5_000, () -> sent.ids.size() > 1 && get().getList("outbox", Object.class).isEmpty() && get("l2").getList("outbox", Object.class).isEmpty());
                List<Object> out = new ArrayList<>();
                out.add(sent.ids.stream().map(id -> id.split(":")[1]).sorted().toList());
                out.add(Arrays.asList(get().containsKey("position"), get("l2").get("position")));
                engine.handle(renewed(9));
                engine.handle(renewed(10, "id", "l2"));
                for (String id : List.of("l1", "l2")) {
                    Document remind = get(id).get("timers", Document.class).get("remind", Document.class);
                    out.add(List.of(remind != null && FUTURE.equals(String.valueOf(remind.get("due"))), get(id).get("position")));
                }
                return out;""");
    }
}
