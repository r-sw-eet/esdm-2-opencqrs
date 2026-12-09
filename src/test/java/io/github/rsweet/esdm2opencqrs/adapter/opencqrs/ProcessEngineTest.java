package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The process engine of the generated library app on a real MongoDB: its steps, guards, counts, halts and inbox. */
class ProcessEngineTest {

    private static Stores stores;

    @BeforeAll
    static void open() {
        stores = Stores.readStore(false);
    }

    @AfterAll
    static void close() {
        stores.close();
    }

    /** Asks a driver on both targets and compares its answer with JSON; single quotes stand for double ones. */
    private static void loans(String expected, String body) {
        loans(stores, expected, body);
    }

    static void loans(Stores stores, String expected, String body) {
        for (boolean postgres : VectorsTest.TARGETS) {
            Object answer = GeneratedApp.of("library", postgres).ask(stores.env(), Map.of(), "empty();\n" + body, "Loans");
            assertThat(Vectors.canonical(answer)).as(postgres ? "postgres" : "eventsourcingdb")
                    .isEqualTo(Vectors.canonical(Family.JSON.readValue(quoted(expected), Object.class)));
        }
    }

    private static String quoted(String text) {
        return Pattern.compile("'").matcher(text).replaceAll(Matcher.quoteReplacement("\""));
    }

    // ---- what a commit may write ----------------------------------------------------------------------------

    // blueprint-test: R6-1.stale-step-keeps-queued-command
    @Test
    void staleStepKeepsQueuedCommand() {
        loans("[true, true, 12, ['loan-watch:l1:11:0']]", """
                put(base("position", 10));
                var engine = engine(LOANS, new Sent());
                Document read = get();
                var late = step(read, renewed(12));
                boolean first = engine.commit(step(read, overdue(11)), ProcessEngine.Guard.event(11));
                boolean second = engine.commit(late, ProcessEngine.Guard.event(12));
                return List.of(first, second, get().get("position"), owed(get()));""");
    }

    // blueprint-test: R6-1.stale-step-resends-nothing
    @Test
    void staleStepResendsNothing() {
        loans("[true, 13, []]", """
                put(base("outbox", List.of(charge())));
                var engine = engine(LOANS, new Sent());
                var stale = step(get(), renewed(13));
                engine.dispatch("l1");
                return List.of(engine.commit(stale, ProcessEngine.Guard.event(13)), get().get("position"), owed(get()));""");
    }

    // blueprint-test: R6-1.applied-step-is-refused
    @Test
    void appliedStepIsRefused() {
        loans("[false, true]", """
                var engine = engine(LOANS, new Sent());
                var earlier = step(base("position", 10), overdue(12));
                put(base("position", 13));
                Document before = get();
                return List.of(engine.commit(earlier, ProcessEngine.Guard.event(12)), before.equals(get()));""");
    }

    // blueprint-test: R6-1.stale-timer-step-fires-nothing
    @Test
    void staleTimerStepFiresNothing() {
        loans("[true, false, 11, 'r2', 'a1', []]", """
                put(base("position", 10, "timers", new Document("remind", due("a1")), "nextDue", PAST));
                var engine = engine(LOANS, new Sent());
                var firing = fire(get(), "remind", "a1");
                boolean held = engine.commit(step(get(), held(11)), ProcessEngine.Guard.event(11));
                boolean fired = engine.commit(firing, new ProcessEngine.Guard(10, "remind", "a1"));
                Document now = get();
                return List.of(held, fired, now.get("position"), now.getEmbedded(List.of("state", "heldFor"), String.class),
                        now.getEmbedded(List.of("timers", "remind", "armingId"), String.class), owed(now));""");
    }

    // blueprint-test: R6-1.steps-are-guarded-on-the-real-store
    @Test
    void stepsAreGuardedOnTheRealStore() {
        loans("[[true, true], [false, true], [false, true], [false, true]]", """
                var engine = engine(LOANS, new Sent());
                List<Object> out = new ArrayList<>();
                var step = step(base(), renewed(2));
                put(base());
                instances().updateOne(new Document("_id", "l1"), new Document("$push", new Document("outbox", charge())));
                out.add(List.of(engine.commit(step, ProcessEngine.Guard.event(2)), owed(get()).equals(List.of("loan-watch:l1:1:0"))));
                for (Document stored : List.of(base("position", 5), base("halted", halt()))) {
                    put(stored);
                    Document before = get();
                    out.add(List.of(engine.commit(step, ProcessEngine.Guard.event(2)), before.equals(get())));
                }
                var firing = fire(base("timers", new Document("remind", due("a1"))), "remind", "a1");
                put(base("timers", new Document("remind", due("a9"))));
                Document before = get();
                out.add(List.of(engine.commit(firing, new ProcessEngine.Guard(1, "remind", "a1")), before.equals(get())));
                return out;""");
    }

    // blueprint-test: R6-1.rival-first-step-is-kept
    @Test
    void rivalFirstStepIsKept() {
        loans("[true, false, 1, 1, true]", """
                var engine = engine(LOANS, new Sent());
                var first = step(null, opened(1));
                var second = step(null, opened(1));
                boolean one = engine.commit(first, ProcessEngine.Guard.event(1));
                boolean two = engine.commit(second, ProcessEngine.Guard.event(1));
                List<String> arming = List.of("timers", "remind", "armingId");
                return List.of(one, two, instances().countDocuments(), get().get("position"),
                        get().getEmbedded(arming, String.class).equals(first.instance().getEmbedded(arming, String.class)));""");
    }

    // blueprint-test: R6-2b.two-workers-fire-one-arming-once
    @Test
    void twoWorkersFireOneArmingOnce() {
        loans("[true, false, ['loan-watch:l1:a1:0']]", """
                put(base("timers", new Document("remind", due("a1")), "nextDue", PAST));
                var one = fire(get(), "remind", "a1");
                var two = fire(get(), "remind", "a1");
                var guard = new ProcessEngine.Guard(1, "remind", "a1");
                return List.of(engine(LOANS, new Sent()).commit(one, guard), engine(LOANS, new Sent()).commit(two, guard), owed(get()));""");
    }

    // blueprint-test: R6-2e.revived-instance-keeps-unsent-commands
    @Test
    void revivedInstanceKeepsUnsentCommands() {
        loans("[true, 2, false, ['loan-watch:l1:1:0'], 2]", """
                put(base("retired", true, "retiredAt", 1, "outbox", List.of(charge()), "failures", 2));
                boolean applied = engine(LOANS, new Sent()).commit(step(get(), opened(2)), ProcessEngine.Guard.event(2));
                return List.of(applied, get().get("position"), get().get("retired"), owed(get()), get().get("failures"));""");
    }

    // ---- events of the feed ---------------------------------------------------------------------------------

    // blueprint-test: R6-2a.event-on-a-halted-instance-is-parked
    @Test
    void eventOnAHaltedInstanceIsParked() {
        loans("[1, true, true, [{'_id': 'l1:2', 'instance': 'l1', 'position': 2, 'event': {'id': '2', 'position': 2, 'type': 'library.loan.loan-renewed',"
                + " 'time': '2026-01-01T00:00:00.000Z', 'data': {'id': 'l1', 'remindAt': '2099-01-01T00:00:00.000Z', 'dueAt': '2099-02-01T00:00:00.000Z'}}}]]", """
                put(base());
                once("pm_loan_watch", "updateOne", 1, () -> instances().updateOne(new Document(), new Document("$set", new Document("halted", halt()))));
                engine(LOANS, new Sent()).handle(renewed(2));
                return List.of(get().get("position"), halt().equals(get().get("halted")), get().get("parked"), inbox().find().into(new ArrayList<>()));""");
    }

    // blueprint-test: R6-2a.timer-on-a-halted-instance-fires-nothing
    @Test
    void timerOnAHaltedInstanceFiresNothing() {
        loans("[[], 'a1', true, []]", """
                put(base("timers", new Document("remind", due("a1")), "nextDue", PAST));
                once("pm_loan_watch", "updateOne", 1, () -> instances().updateOne(new Document(), new Document("$set", new Document("halted", halt()))));
                Sent sent = new Sent();
                ticks(engine(LOANS, sent), 300);
                return List.of(owed(get()), get().getEmbedded(List.of("timers", "remind", "armingId"), String.class), halt().equals(get().get("halted")), sent.ids);""");
    }

    // blueprint-test: R6-2c.lost-races-end-transient
    @Test
    void lostRacesEndTransient() {
        loans("[16, 'TRANSIENT', false, true, 1]", """
                put(base());
                AtomicInteger commits = new AtomicInteger();
                hook = (name, method, arguments) -> {
                    if (method.equals("updateOne")) {
                        commits.incrementAndGet();
                        arguments[0] = new Document("_id", "nobody").append("never", 1);
                        arguments[2] = new com.mongodb.client.model.UpdateOptions();
                    }
                };
                Throwable failure = null;
                try {
                    engine(LOANS, new Sent()).handle(renewed(2));
                } catch (Throwable thrown) {
                    failure = thrown;
                }
                hook = null;
                return List.of(commits.get(), Failure.classify(failure).name(), get().containsKey("stepFailures"), get().get("halted") == null, get().get("position"));""");
    }

    // blueprint-test: R6-2d.new-record-has-halted-and-outbox
    @Test
    void newRecordHasHaltedAndOutbox() {
        loans("[true, true, [], 1]", """
                engine(LOANS, new Sent()).handle(opened(1));
                return List.of(get().containsKey("halted"), get().get("halted") == null, get().get("outbox"), get().get("position"));""");
    }

    // blueprint-test: R6-2e.legacy-halted-false-stays-as-stored
    @Test
    void legacyHaltedFalseStaysAsStored() {
        loans("[2, false]", """
                put(base("halted", false));
                engine(LOANS, new Sent()).handle(renewed(2));
                return List.of(get().get("position"), get().get("halted"));""");
    }

    // blueprint-test: R6-2f.timer-fires-on-record-without-position
    @Test
    void timerFiresOnRecordWithoutPosition() {
        loans("[['loan-watch:l1:a1:0'], ['loan-watch:l1:a1:0']]", """
                put(without(base("timers", new Document("remind", due("a1")), "nextDue", PAST), "position"));
                Sent sent = new Sent();
                var engine = engine(LOANS, sent);
                ticksUntil(engine, () -> sent.ids.size() == 1);
                List<String> first = List.copyOf(sent.ids);
                ticks(engine, 400);
                return List.of(first, sent.ids);""");
    }

    // blueprint-test: R3-2.missing-position-reads-as-minus-one
    @Test
    void missingPositionReadsAsMinusOne() {
        loans("[0, true]", """
                put(without(base(), "position"));
                engine(LOANS, new Sent()).handle(renewed(0));
                return List.of(get().get("position"), get().getEmbedded(List.of("timers", "remind"), Document.class) != null);""");
    }

    // blueprint-test: R3-2.failed-first-event-zero-is-applied-on-retry
    @Test
    void failedFirstEventZeroIsAppliedOnRetry() {
        loans("[0, '2099-02-01T00:00:00.000Z', false, false]", """
                AtomicInteger runs = new AtomicInteger();
                engine(before("loan-opened", fails(runs, Kit::real, null)), new Sent()).handle(opened(0));
                return List.of(get().get("position"), get().getEmbedded(List.of("state", "deadline"), String.class),
                        get().containsKey("stepFailures"), get().containsKey("failingStep"));""");
    }

    // blueprint-test: R3-2.halted-first-event-zero-keeps-no-position
    @Test
    void haltedFirstEventZeroKeepsNoPosition() {
        loans("[-1, 3, 0, 0, '2099-02-01T00:00:00.000Z', true, false, []]", """
                AtomicInteger runs = new AtomicInteger();
                var engine = engine(before("loan-opened", fails(runs, Kit::real, Kit::real, Kit::real, null)), new Sent());
                engine.handle(opened(0));
                Document halted = get();
                Object code = ops("retry-instance", "pm_loan_watch_1", "l1").get("code");
                ticksUntil(engine, () -> !get().containsKey("parked"));
                return List.of(halted.get("position"), halted.getEmbedded(List.of("halted", "attempts"), Integer.class), code, get().get("position"),
                        get().getEmbedded(List.of("state", "deadline"), String.class), get().get("halted") == null, get().containsKey("parked"), parked());""");
    }

    // blueprint-test: P0006-4.replayed-feed-changes-nothing
    @Test
    void replayedFeedChangesNothing() {
        loans("[true, true, true]", """
                Sent sent = new Sent();
                var engine = engine(LOANS, sent);
                var feed = List.of(opened(1), overdue(2), returned(3));
                feed.forEach(engine::handle);
                ticksUntil(engine, () -> owed(get()).isEmpty());
                Document before = get();
                int commands = sent.ids.size();
                feed.forEach(engine::handle);
                ticks(engine, 300);
                return List.of(before.get("retired"), before.equals(get()), commands == sent.ids.size());""");
    }

    // ---- failing steps --------------------------------------------------------------------------------------

    // blueprint-test: R3-12.another-step-starts-at-one
    @Test
    void anotherStepStartsAtOne() {
        loans("[true, 7, false, false, 3]", """
                put(base("stepFailures", 2, "failingStep", "timer:remind:a1"));
                AtomicInteger runs = new AtomicInteger();
                engine(before("loan-renewed", fails(runs, Kit::real, Kit::real, null)), new Sent()).handle(renewed(7));
                return List.of(get().get("halted") == null, get().get("position"), get().containsKey("stepFailures"), get().containsKey("failingStep"), runs.get());""");
    }

    // blueprint-test: R5-3.step-count-survives-a-store-outage
    @Test
    void stepCountSurvivesAStoreOutage() {
        loans("[3, 3, 3, true]", """
                put(base());
                AtomicInteger runs = new AtomicInteger();
                AtomicBoolean lost = new AtomicBoolean();
                hook = (name, method, arguments) -> {
                    if (method.equals("updateOne") && String.valueOf(arguments[1]).contains("stepFailures") && lost.compareAndSet(false, true)) {
                        throw outage();
                    }
                };
                engine(before("loan-renewed", fails(runs, Kit::real)), new Sent()).handle(renewed(2));
                return List.of(get().get("stepFailures"), get().getEmbedded(List.of("halted", "attempts"), Integer.class), runs.get(), lost.get());""");
    }

    // blueprint-test: R6-3.failed-step-keeps-a-queued-command
    @Test
    void failedStepKeepsAQueuedCommand() {
        loans("[1, ['loan-watch:l1:1:0'], 2, false, false, ['loan-watch:l1:1:0']]", """
                put(base());
                AtomicReference<Document> between = new AtomicReference<>();
                AtomicInteger runs = new AtomicInteger();
                var engine = engine(before("loan-renewed", () -> {
                    if (runs.getAndIncrement() == 0) {
                        instances().updateOne(new Document(), new Document("$push", new Document("outbox", charge())));
                        throw new IllegalStateException("boom");
                    }
                    between.set(get());
                }), (type, data, meta) -> {
                    throw Failure.rethrow(outage());
                });
                engine.handle(renewed(2));
                return List.of(between.get().get("stepFailures"), owed(between.get()), get().get("position"), get().containsKey("stepFailures"),
                        get().containsKey("failingStep"), owed(get()));""");
    }

    // blueprint-test: R6-3.step-forgives-only-its-own-count
    @Test
    void stepForgivesOnlyItsOwnCount() {
        loans("[[2, 2, 'timer:remind:a1'], [2, null, null]]", """
                List<Object> out = new ArrayList<>();
                for (Document stored : List.of(base("stepFailures", 2, "failingStep", "timer:remind:a1"), base("stepFailures", 1, "failingStep", "event:2"))) {
                    put(stored);
                    engine(LOANS, new Sent()).handle(renewed(2));
                    out.add(Arrays.asList(get().get("position"), get().get("stepFailures"), get().get("failingStep")));
                }
                return out;""");
    }

    // blueprint-test: R6-6.step-throw-counts-on-instance
    @Test
    void stepThrowCountsOnInstance() {
        loans("[3, 'event:2', 3, true, '2', 1, ['l1:2']]", """
                put(base());
                engine(before("loan-renewed", () -> { throw new StackOverflowError("boom"); }), new Sent()).handle(renewed(2));
                Document halted = get().get("halted", Document.class);
                return List.of(get().get("stepFailures"), get().get("failingStep"), halted.get("attempts"), halted.getString("error").contains("boom"),
                        halted.getEmbedded(List.of("event", "id"), String.class), get().get("position"), parked());""");
    }

    // blueprint-test: R6-6.stop-in-a-step-is-not-counted
    @Test
    void stopInAStepIsNotCounted() {
        loans("[['TRANSIENT', false, false, false, true], ['TRANSIENT', false, false, false, true]]", """
                List<Object> out = new ArrayList<>();
                for (boolean sends : List.of(false, true)) {
                    put(base("outbox", sends ? List.of(charge()) : List.of()));
                    Throwable passed = null;
                    var stopping = engine(before("loan-renewed", () -> { throw Failure.rethrow(new InterruptedException()); }),
                            (type, data, meta) -> { throw Failure.rethrow(new InterruptedException()); });
                    try {
                        if (sends) {
                            stopping.dispatch("l1");
                        } else {
                            stopping.handle(renewed(2));
                        }
                    } catch (Throwable stop) {
                        passed = stop;
                    }
                    Thread.interrupted();
                    out.add(List.of(Failure.classify(passed).name(), get().containsKey("stepFailures"), get().containsKey("failingStep"),
                            get().containsKey("failures"), get().get("halted") == null));
                }
                return out;""");
    }

    // blueprint-test: R6-6.refused-commit-counts-on-instance
    @Test
    void refusedCommitCountsOnInstance() {
        loans("[1, 3, 'event:2', 3, '2', ['l1:2'], 3, 'timer:remind', true, ['loan-watch:t2:b:0']]", """
                put(base());
                var refuse = (java.util.function.Consumer<Document>) rule -> store0().runCommand(new Document("collMod", "pm_loan_watch")
                        .append("validator", rule).append("validationLevel", "strict"));
                refuse.accept(new Document("position", new Document("$ne", 2)));
                engine(LOANS, new Sent()).handle(renewed(2));
                Document l1 = get();
                refuse.accept(new Document());
                List<String> inbox = parked();
                empty();
                put(base("_id", "t1", "state", new Document("id", "t1"), "timers", new Document("remind", due("a")), "nextDue", PAST),
                        base("_id", "t2", "state", new Document("id", "t2"), "timers", new Document("remind", due("b")), "nextDue", PAST));
                refuse.accept(Document.parse("{$or: [{_id: {$ne: 't1'}}, {'timers.remind': {$exists: true}}]}"));
                Sent sent = new Sent();
                var engine = engine(LOANS, sent);
                for (int i = 0; i < 4; i++) {
                    engine.tick();
                }
                until(3_000, () -> !sent.ids.isEmpty());
                Document t1 = get("t1");
                refuse.accept(new Document());
                return List.of(l1.get("position"), l1.get("stepFailures"), l1.get("failingStep"), l1.getEmbedded(List.of("halted", "attempts"), Integer.class),
                        l1.getEmbedded(List.of("halted", "event", "id"), String.class), inbox, t1.getEmbedded(List.of("halted", "attempts"), Integer.class),
                        t1.getEmbedded(List.of("halted", "event", "type"), String.class), t1.getEmbedded(List.of("timers", "remind"), Document.class) != null, sent.ids);""");
    }

    // blueprint-test: R6-6.refused-count-goes-to-the-subscription
    @Test
    void refusedCountGoesToTheSubscription() {
        loans("['FATAL', 0]", """
                put(base("_id", "other"));
                store0().runCommand(new Document("collMod", "pm_loan_watch").append("validator", new Document("_id", new Document("$ne", "l1"))));
                Throwable failure = null;
                try {
                    engine(LOANS, new Sent()).handle(opened(1));
                } catch (Throwable thrown) {
                    failure = thrown;
                }
                store0().runCommand(new Document("collMod", "pm_loan_watch").append("validator", new Document()));
                return List.of(Failure.classify(failure).name(), instances().countDocuments(new Document("_id", "l1")));""");
    }

    // blueprint-test: R6-6.unreadable-record-holds-up-nobody
    @Test
    void unreadableRecordHoldsUpNobody() {
        loans("[true, ['bad', 3]]", """
                put(without(base("_id", "bad", "timers", new Document("remind", null)), "nextDue"),
                        base("_id", "owes", "outbox", List.of(charge())),
                        base("_id", "due", "state", new Document("id", "due"), "timers", new Document("remind", due("a1")), "nextDue", PAST));
                Sent sent = new Sent();
                var engine = engine(LOANS, sent);
                engine.prepare();
                engine.start();
                closing(engine::stop);
                boolean both = until(10_000, () -> sent.ids.containsAll(List.of("loan-watch:l1:1:0", "loan-watch:due:a1:0")));
                Registry registry = new Registry(store0());
                until(10_000, () -> !registry.haltedProcesses(0).isEmpty());
                var halted = registry.haltedProcesses(0).getFirst();
                return List.of(both, List.of(halted.instance(), halted.attempts()));""");
    }

    // blueprint-test: R3-11.timer-step-halts-naming-its-arming
    @Test
    void timerStepHaltsNamingItsArming() {
        loans("[3, {'id': 'a1', 'type': 'timer:remind'}, null, 3, 'timer:remind:a1', 3]", """
                put(base("timers", new Document("remind", due("a1")), "nextDue", PAST));
                AtomicInteger runs = new AtomicInteger();
                var engine = engine(before("remind", fails(runs, Kit::real)), new Sent());
                ticksUntil(engine, () -> get().get("halted") != null);
                ticks(engine, 300);
                Document halted = get().get("halted", Document.class);
                return Arrays.asList(runs.get(), halted.get("event"), halted.get("command"), halted.get("attempts"), get().get("failingStep"), get().get("stepFailures"));""");
    }

    // ---- sending --------------------------------------------------------------------------------------------

    // blueprint-test: R5-1.sent-command-is-pulled-alone
    @Test
    void sentCommandIsPulledAlone() {
        loans("[25, 'a9', 1, true]", """
                put(base("position", 10, "outbox", List.of(charge())));
                Sent sent = new Sent();
                sent.first = id -> {
                    if (id.equals("loan-watch:l1:1:0")) {
                        instances().updateOne(new Document(), new Document("$set", new Document("position", 25)
                                .append("timers.overdue", new Document("armingId", "a9").append("due", LATER)))
                                .append("$push", new Document("outbox", charge("id", "loan-watch:l1:25:0"))));
                    }
                };
                engine(LOANS, sent).dispatch("l1");
                int later = Collections.frequency(sent.ids, "loan-watch:l1:25:0");
                return List.of(get().get("position"), get().getEmbedded(List.of("timers", "overdue", "armingId"), String.class),
                        Collections.frequency(sent.ids, "loan-watch:l1:1:0"), owed(get()).equals(later == 1 ? List.of() : List.of("loan-watch:l1:25:0")));""");
    }

    // blueprint-test: R5-1.sent-command-clears-only-its-count
    @Test
    void sentCommandClearsOnlyItsCount() {
        loans("[1, ['loan-watch:l1:1:1'], false]", """
                put(base("outbox", List.of(charge(), charge("id", "loan-watch:l1:1:1")), "failures", 2));
                AtomicInteger updates = new AtomicInteger();
                AtomicReference<Document> after = new AtomicReference<>();
                hook = (name, method, arguments) -> {
                    if (method.startsWith("update")) {
                        updates.incrementAndGet();
                    }
                };
                Sent sent = new Sent();
                AtomicInteger first = new AtomicInteger();
                sent.first = id -> {
                    if (id.endsWith(":1:1")) {
                        after.set(get());
                        first.set(updates.get());
                        throw Failure.rethrow(outage());
                    }
                };
                engine(LOANS, sent).dispatch("l1");
                return List.of(first.get(), owed(after.get()), after.get().containsKey("failures"));""");
    }

    // blueprint-test: R6-1.step-keeps-the-send-count
    @Test
    void stepKeepsTheSendCount() {
        loans("[3, 3, {'id': 'loan-watch:l1:1:0', 'type': 'charge-fine'}, 2]", """
                put(base("outbox", List.of(charge())));
                Sent sent = new Sent();
                sent.first = id -> { throw new IllegalStateException("boom"); };
                var engine = engine(LOANS, sent);
                engine.dispatch("l1");
                engine.handle(renewed(2));
                ticksUntil(engine, () -> get().get("halted") != null);
                ticks(engine, 300);
                return List.of(sent.ids.size(), get().get("failures"), get().getEmbedded(List.of("halted", "command"), Document.class), get().get("position"));""");
    }

    // blueprint-test: R5-3.send-count-survives-a-store-outage
    @Test
    void sendCountSurvivesAStoreOutage() {
        loans("[3, 3, 3, true]", """
                put(base("outbox", List.of(charge())));
                AtomicBoolean lost = new AtomicBoolean();
                hook = (name, method, arguments) -> {
                    if (method.equals("updateOne") && String.valueOf(arguments[1]).contains("failures") && lost.compareAndSet(false, true)) {
                        throw outage();
                    }
                };
                Sent sent = new Sent();
                sent.first = id -> { throw new IllegalStateException("boom"); };
                var engine = engine(LOANS, sent);
                ticksUntil(engine, () -> get().get("halted") != null);
                ticks(engine, 300);
                return List.of(sent.ids.size(), get().get("failures"), get().getEmbedded(List.of("halted", "attempts"), Integer.class), lost.get());""");
    }

    // blueprint-test: R6-3.failed-send-keeps-a-queued-command
    @Test
    void failedSendKeepsAQueuedCommand() {
        loans("[['loan-watch:l1:1:0', 'loan-watch:l1:13:0'], 1, 13]", """
                put(base("outbox", List.of(charge())));
                Sent sent = new Sent();
                AtomicReference<ProcessEngine> engine = new AtomicReference<>();
                sent.first = id -> {
                    engine.get().commit(step(get(), overdue(13)), ProcessEngine.Guard.event(13));
                    throw new IllegalStateException("boom");
                };
                engine.set(engine(LOANS, sent));
                engine.get().dispatch("l1");
                return List.of(owed(get()), get().get("failures"), get().get("position"));""");
    }

    // blueprint-test: R6-6.send-throw-counts-on-instance
    @Test
    void sendThrowCountsOnInstance() {
        loans("[3, 3, 3, 'loan-watch:l1:1:0', true, ['loan-watch:l1:1:0']]", """
                put(base("outbox", List.of(charge())));
                Sent sent = new Sent();
                sent.first = id -> { throw new StackOverflowError("boom"); };
                var engine = engine(LOANS, sent);
                until(20_000, () -> {
                    engine.dispatch("l1");
                    return get().get("halted") != null;
                });
                engine.dispatch("l1");
                Document halted = get().get("halted", Document.class);
                return List.of(sent.ids.size(), get().get("failures"), halted.get("attempts"), halted.getEmbedded(List.of("command", "id"), String.class),
                        halted.getString("error").contains("boom"), owed(get()));""");
    }

    // blueprint-test: P1002-2.third-failed-send-halts-the-instance
    @Test
    void thirdFailedSendHaltsTheInstance() {
        loans("[4, 3, {'id': 'loan-watch:l1:1:0', 'type': 'charge-fine'}, 3, ['loan-watch:l1:1:0', 'loan-watch:l1:1:1'], 0, 1, 1]", """
                put(base("outbox", List.of(charge(), charge("id", "loan-watch:l1:1:1"))), base("_id", "l2", "outbox", List.of(charge("id", "loan-watch:l2:1:0"))));
                var lines = logged(ProcessEngine.class);
                AtomicInteger runs = new AtomicInteger();
                Runnable plan = fails(runs, Kit::real, Kit::outage, Kit::real, Kit::real);
                Sent sent = new Sent();
                sent.first = id -> {
                    if (id.equals("loan-watch:l1:1:0")) {
                        plan.run();
                    }
                };
                var engine = engine(LOANS, sent);
                ticksUntil(engine, () -> get().get("halted") != null);
                ticks(engine, 1_500);
                Document halted = get().get("halted", Document.class);
                return List.of(Collections.frequency(sent.ids, "loan-watch:l1:1:0"), get().get("failures"), halted.get("command"), halted.get("attempts"), owed(get()),
                        Collections.frequency(sent.ids, "loan-watch:l1:1:1"), Collections.frequency(sent.ids, "loan-watch:l2:1:0"),
                        lines.stream().filter(line -> line.contains("CRITICAL")).count());""");
    }

    // blueprint-test: P1002-12.send-count-survives-a-restart
    @Test
    void sendCountSurvivesARestart() {
        loans("[1, {'id': 'loan-watch:l1:1:0', 'type': 'charge-fine'}, 3]", """
                put(base("outbox", List.of(charge()), "failures", 2));
                Sent sent = new Sent();
                sent.first = id -> { throw new IllegalStateException("boom"); };
                for (int start = 0; start < 2; start++) {
                    var engine = engine(LOANS, sent);
                    engine.prepare();
                    engine.start();
                    until(1_500, () -> false);
                    engine.stop();
                }
                Document halted = get().get("halted", Document.class);
                return List.of(sent.ids.size(), halted.get("command"), halted.get("attempts"));""");
    }

    // ---- repairs --------------------------------------------------------------------------------------------

    // blueprint-test: R3-10.halted-false-is-live
    @Test
    void haltedFalseIsLive() {
        loans("[0, ['loan-watch:l1:1:0'], 9, false]", """
                put(base("_id", "owes", "halted", false, "outbox", List.of(charge())), base("_id", "idle", "halted", false));
                Sent sent = new Sent();
                var engine = engine(LOANS, sent);
                int listed = new Registry(store0()).haltedProcesses(0).size();
                engine.tick();
                until(3_000, () -> !sent.ids.isEmpty());
                engine.handle(renewed(9, "id", "idle"));
                return List.of(listed, sent.ids, get("idle").get("position"), get("idle").containsKey("parked"));""");
    }

    // blueprint-test: R3-10.older-halt-shapes-are-halts
    @Test
    void olderHaltShapesAreHalts() {
        loans("[['unknown', 'loan-watch:l1:1:0', 'charge-fine', 3, 0], ['boom', 'loan-watch:l1:1:0', 'charge-fine', 3, 0]]", """
                List<Object> out = new ArrayList<>();
                for (Object shape : List.of(true, "boom")) {
                    put(base("outbox", List.of(charge()), "halted", shape));
                    Sent sent = new Sent();
                    ticks(engine(LOANS, sent), 200);
                    var halted = new Registry(store0()).haltedProcesses(0).getFirst();
                    out.add(List.of(halted.error(), halted.command().id(), halted.command().type(), halted.attempts(), sent.ids.size()));
                }
                return out;""");
    }

    private static final String TIMER_HALT = """
            Document timerHalt = base("timers", new Document("remind", due("a1")).append("overdue", new Document("armingId", "a2").append("due", LATER)),
                    "nextDue", PAST, "halted", halt("event", new Document("id", "a1").append("type", "timer:remind")), "stepFailures", 3, "failingStep", "timer:remind:a1");
            """;

    // blueprint-test: R3-11.skip-of-a-timer-halt-drops-the-arming
    @Test
    void skipOfATimerHaltDropsTheArming() {
        loans("[0, {'overdue': {'armingId': 'a2', 'due': '2099-02-01T00:00:00.000Z'}}, '2099-02-01T00:00:00.000Z', true, false, false, [], []]", TIMER_HALT + """
                put(timerHalt);
                Object code = ops("skip-instance", "pm_loan_watch_1", "l1", "a1").get("code");
                Sent sent = new Sent();
                Document after = get();
                ticks(engine(LOANS, sent), 200);
                return List.of(code, after.get("timers"), after.get("nextDue"), after.get("halted") == null, after.containsKey("stepFailures"),
                        after.containsKey("failingStep"), owed(get()), sent.ids);""");
    }

    // blueprint-test: R3-11.skip-keeps-a-newer-arming
    @Test
    void skipKeepsANewerArming() {
        loans("[0, true, false, false, 'a9']", TIMER_HALT + """
                timerHalt.get("timers", Document.class).put("remind", due("a9"));
                put(timerHalt);
                Object code = ops("skip-instance", "pm_loan_watch_1", "l1", "a1").get("code");
                return List.of(code, get().get("halted") == null, get().containsKey("stepFailures"), get().containsKey("failingStep"),
                        get().getEmbedded(List.of("timers", "remind", "armingId"), String.class));""");
    }

    // blueprint-test: R3-11.skip-of-an-event-halt-drops-the-parked-event
    @Test
    void skipOfAnEventHaltDropsTheParkedEvent() {
        loans("[0, true, false, false, true, ['l1:3'], 3, [], false, []]", """
                put(base("halted", halt("event", new Document("id", "2").append("type", "library.loan.loan-overdue")), "stepFailures", 3,
                        "failingStep", "event:2", "parked", true));
                holdBack(overdue(2));
                holdBack(held(3));
                Object code = ops("skip-instance", "pm_loan_watch_1", "l1", "2").get("code");
                Document after = get();
                List<String> left = parked();
                Sent sent = new Sent();
                ticksUntil(engine(LOANS, sent), () -> !get().containsKey("parked"));
                return List.of(code, after.get("halted") == null, after.containsKey("stepFailures"), after.containsKey("failingStep"), after.get("parked"), left,
                        get().get("position"), parked(), get().containsKey("parked"), sent.ids);""");
    }

    // blueprint-test: R6-3.park-and-repair-keep-each-other
    @Test
    void parkAndRepairKeepEachOther() {
        loans("[[true, true, ['l1:12']], [true, true, ['l1:12']]]", """
                List<Object> out = new ArrayList<>();
                for (boolean parkFirst : List.of(false, true)) {
                    empty();
                    put(base("halted", halt()));
                    var engine = engine(LOANS, new Sent());
                    if (parkFirst) {
                        once("pm_loan_watch", "updateOne", 1, () -> {
                            engine.handle(renewed(12));
                            return null;
                        });
                        ops("retry-instance", "pm_loan_watch_1", "l1");
                    } else {
                        once("pm_loan_watch_inbox", "updateOne", 1, () -> ops("retry-instance", "pm_loan_watch_1", "l1"));
                        engine.handle(renewed(12));
                    }
                    out.add(Arrays.asList(get().get("halted") == null, get().get("parked"), parked()));
                }
                return out;""");
    }

    // blueprint-test: R6-3.drain-keeps-a-late-park
    @Test
    void drainKeepsALatePark() {
        loans("[2, [], false]", """
                put(base("parked", true));
                once("pm_loan_watch", "updateOne", 1, () -> {
                    engine(LOANS, new Sent()).park("l1", renewed(2));
                    return null;
                });
                var engine = engine(LOANS, new Sent());
                ticksUntil(engine, () -> !get().containsKey("parked"));
                ticks(engine, 600);
                return List.of(get().get("position"), parked(), get().containsKey("parked"));""");
    }

    // blueprint-test: R6-3.skip-keeps-a-late-park
    @Test
    void skipKeepsALatePark() {
        loans("[true, true, ['l1:3'], 3, [], false, {}]", """
                put(base("halted", halt("event", new Document("id", "2").append("type", "library.loan.loan-renewed")), "stepFailures", 3,
                        "failingStep", "event:2", "parked", true));
                holdBack(renewed(2));
                once("pm_loan_watch", "updateOne", 1, () -> {
                    engine(LOANS, new Sent()).park("l1", held(3));
                    return null;
                });
                ops("skip-instance", "pm_loan_watch_1", "l1", "2");
                Document after = get();
                List<String> left = parked();
                ticksUntil(engine(LOANS, new Sent()), () -> !get().containsKey("parked"));
                return Arrays.asList(after.get("halted") == null, after.get("parked"), left, get().get("position"), parked(), get().containsKey("parked"), get().get("timers"));""");
    }

    // blueprint-test: R6-3.no-lane-writes-the-whole-record
    @Test
    void noLaneWritesTheWholeRecord() {
        loans("[[1, 1, 1, 1, 1, 1, 1, 1], 1, true]", """
                put(base("outbox", List.of(charge()), "probe", 1, "timers", new Document("remind", due("a1")), "nextDue", PAST));
                List<Object> probes = new ArrayList<>();
                Sent sent = new Sent();
                AtomicInteger runs = new AtomicInteger();
                Runnable plan = fails(runs, (java.util.function.Supplier<?>) null, null, Kit::real, Kit::real, Kit::real);
                sent.first = id -> plan.run();
                var engine = engine(LOANS, sent);
                engine.handle(held(2));
                until(3_000, () -> owed(get()).isEmpty());
                probes.add(get().get("probe"));
                ticksUntil(engine, () -> sent.ids.contains("loan-watch:l1:a1:0"));
                probes.add(get().get("probe"));
                probes.add(get().get("probe"));
                engine.handle(overdue(3));
                until(5_000, () -> get().containsKey("failures"));
                probes.add(get().get("probe"));
                AtomicInteger steps = new AtomicInteger();
                engine(before("loan-renewed", fails(steps, Kit::real, null)), (type, data, meta) -> { throw Failure.rethrow(outage()); }).handle(renewed(4));
                probes.add(get().get("probe"));
                ticksUntil(engine, () -> get().get("halted") != null);
                probes.add(get().get("probe"));
                Document first = get();
                // A lane that read the record before the halt counts and halts once more.
                once("pm_loan_watch", "updateOne", 1, () -> 0);
                var method = ProcessEngine.class.getDeclaredMethod("halt", String.class, Registry.EventRef.class, Registry.EventRef.class, String.class, int.class);
                method.setAccessible(true);
                method.invoke(engine, "l1", null, new Registry.EventRef("9", "t"), "another error", 3);
                boolean same = first.equals(get());
                probes.add(get().get("probe"));
                ops("retry-instance", "pm_loan_watch_1", "l1");
                probes.add(get().get("probe"));
                return List.of(probes, Collections.frequency(sent.ids, "loan-watch:l1:1:0"), same);""");
    }

    // blueprint-test: R6-3.skip-removes-only-the-named-command
    @Test
    void skipRemovesOnlyTheNamedCommand() {
        loans("[0, ['loan-watch:l1:1:1', 'loan-watch:l1:2:0'], true, false]", """
                put(base("outbox", List.of(charge(), charge("id", "loan-watch:l1:1:1")), "failures", 3,
                        "halted", halt("command", new Document("id", "loan-watch:l1:1:0").append("type", "charge-fine"), "event", null)));
                once("pm_loan_watch", "updateOne", 1, () -> instances().updateOne(new Document(),
                        new Document("$push", new Document("outbox", charge("id", "loan-watch:l1:2:0")))));
                Object code = ops("skip-instance", "pm_loan_watch_1", "l1", "loan-watch:l1:1:0").get("code");
                return List.of(code, owed(get()), get().get("halted") == null, get().containsKey("failures"));""");
    }

    // blueprint-test: P1002-13.skip-instance-refuses-another-id
    @Test
    void skipInstanceRefusesAnotherId() {
        loans("[[1, 'WRONG_EVENT', true], [1, 'WRONG_EVENT', true]]", """
                List<Object> out = new ArrayList<>();
                for (Document halt : List.of(halt("command", new Document("id", "loan-watch:l1:1:0").append("type", "charge-fine"), "event", null),
                        halt("event", new Document("id", "7").append("type", "library.loan.loan-renewed")))) {
                    put(base("outbox", List.of(charge()), "halted", halt));
                    Document before = get();
                    Map<String, Object> answer = ops("skip-instance", "pm_loan_watch_1", "l1", "wrong");
                    out.add(List.of(answer.get("code"), ((Map<?, ?>) answer.get("body")).get("error"), before.equals(get())));
                }
                return out;""");
    }
}
