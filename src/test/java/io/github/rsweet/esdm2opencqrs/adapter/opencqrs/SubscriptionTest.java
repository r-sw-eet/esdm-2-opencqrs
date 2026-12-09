package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

/** One subscription of a generated app on real stores: its failure rule, its lanes, its cursor and its status. */
class SubscriptionTest {

    private static final Map<Boolean, Stores> STORES = new ConcurrentHashMap<>();

    @AfterAll
    static void close() {
        STORES.values().forEach(Stores::close);
    }

    /** Asks a driver on both targets and compares its answer with JSON; single quotes stand for double ones. */
    private static void feed(String expected, String body) {
        for (boolean postgres : VectorsTest.TARGETS) {
            Object answer = GeneratedApp.of("library", postgres)
                    .ask(STORES.computeIfAbsent(postgres, Stores::fresh).env(), Map.of(), "try (var context = beans()) {\n" + body + "\n}", "Feeds");
            assertThat(Vectors.canonical(answer)).as(postgres ? "postgres" : "eventsourcingdb")
                    .isEqualTo(Vectors.canonical(Family.JSON.readValue(expected.replace('\'', '"'), Object.class)));
        }
    }

    // ---- the failure rule -----------------------------------------------------------------------------------

    // blueprint-test: P1002-1.transient-is-retried-for-ever
    @Test
    void transientIsRetriedForEver() {
        feed("[true, 11, [500, 1000, 2000, 4000, 8000, 16000, 30000, 30000, 30000, 30000], ['running', null, 0], 0, [1, 2, 3]]", """
                feed3();
                shortPauses();
                AtomicInteger runs = new AtomicInteger();
                follow(new Numbered(n -> {
                    if (n == 2 && runs.getAndIncrement() < 10) {
                        throw outage();
                    }
                }));
                boolean done = quiet(3);
                return List.of(done, runs.get(), pauses, status(), counts().size(), handled.stream().sorted().toList());""");
    }

    // blueprint-test: P1002-2.lane-key-runs-under-the-rule
    @Test
    void laneKeyRunsUnderTheRule() {
        feed("[true, ['halted', 2, 3], 1, false]", """
                feed3();
                shortPauses();
                Numbered rows = new Numbered();
                rows.key = raw -> {
                    if (raw.payload().get("n").equals(2)) {
                        throw new IllegalStateException("boom");
                    }
                    return raw.subject();
                };
                follow(rows);
                boolean halted = state("halted");
                rest(300);
                return List.of(halted, status(), at(), handled.contains(2));""");
    }

    // blueprint-test: P1002-2.outages-between-neither-count-nor-clear
    @Test
    void outagesBetweenNeitherCountNorClear() {
        feed("[['halted', 2, 3], 6]", """
                feed3();
                shortPauses();
                AtomicInteger runs = new AtomicInteger();
                Runnable plan = fails(runs, Kit::real, Kit::outage, Kit::real, Kit::outage, Kit::outage, Kit::real);
                follow(new Numbered(n -> {
                    if (n == 2) {
                        plan.run();
                    }
                }));
                state("halted");
                rest(300);
                return List.of(status(), runs.get());""");
    }

    // blueprint-test: P1002-12.passed-earlier-step-keeps-the-count
    @Test
    void passedEarlierStepKeepsTheCount() {
        feed("[['halted', 2, 3], 1, 2]", """
                feed3();
                shortPauses();
                subscriptions().updateOne(new Document(), new Document("$set", new Document("failures." + idOf(2), 1)));
                AtomicInteger keys = new AtomicInteger();
                AtomicInteger runs = new AtomicInteger();
                Numbered rows = new Numbered(n -> {
                    if (n == 2) {
                        runs.incrementAndGet();
                        throw real();
                    }
                });
                rows.key = raw -> {
                    if (raw.payload().get("n").equals(2) && keys.getAndIncrement() == 0) {
                        throw new IllegalStateException("boom");
                    }
                    return raw.subject();
                };
                follow(rows);
                state("halted");
                rest(300);
                return List.of(status(), runs.get(), keys.get());""");
    }

    // blueprint-test: R5-3.subscription-count-survives-a-status-outage
    @Test
    void subscriptionCountSurvivesAStatusOutage() {
        feed("[['halted', 1, 3], 3, true]", """
                scene();
                put(1);
                shortPauses();
                AtomicBoolean lost = new AtomicBoolean();
                hook = (name, method, arguments) -> {
                    if (method.equals("updateOne") && String.valueOf(arguments[1]).contains("failures.") && lost.compareAndSet(false, true)) {
                        throw outage();
                    }
                };
                AtomicInteger runs = new AtomicInteger();
                follow(new Numbered(n -> {
                    runs.incrementAndGet();
                    throw real();
                }));
                state("halted");
                rest(300);
                return List.of(status(), runs.get(), lost.get());""");
    }

    // blueprint-test: R6-4.any-throw-halts-at-three
    @Test
    void anyThrowHaltsAtThree() {
        feed("[3, ['halted', 2, 3], 1]", """
                feed3();
                shortPauses();
                AtomicInteger runs = new AtomicInteger();
                follow(new Numbered(n -> {
                    if (n == 2) {
                        runs.incrementAndGet();
                        throw new StackOverflowError("boom");
                    }
                }));
                state("halted");
                rest(300);
                return List.of(runs.get(), status(), at());""");
    }

    // blueprint-test: R6-4.stray-interrupt-is-transient
    @Test
    void strayInterruptIsTransient() {
        feed("[true, [1, 2, 3], 4, ['running', null, 0]]", """
                feed3();
                shortPauses();
                AtomicInteger runs = new AtomicInteger();
                follow(new Numbered(n -> {
                    if (n == 2 && runs.getAndIncrement() < 3) {
                        Thread.currentThread().interrupt();
                        Thread.sleep(10);
                    }
                }));
                boolean done = quiet(3);
                return List.of(done, handled.stream().sorted().toList(), runs.get(), status());""");
    }

    // blueprint-test: R6-4.own-stop-ends-the-lane
    @Test
    void ownStopEndsTheLane() {
        feed("[true, 1, 0, 'running', 0, true, [2, 3]]", """
                feed3();
                shortPauses();
                CountDownLatch inside = new CountDownLatch(1);
                Numbered rows = new Numbered(n -> {
                    if (n == 2) {
                        inside.countDown();
                        try {
                            Thread.sleep(60_000);
                        } catch (InterruptedException swallowed) {
                            throw new IllegalStateException("the handler gave up");
                        }
                    }
                    if (n == 3) {
                        Thread.sleep(60_000);
                    }
                });
                Thread first = follow(rows);
                inside.await();
                until(5_000, () -> at() == 1);
                end(first);
                boolean ended = !first.isAlive();
                int counted = counts().size();
                Object state = stored().get("state");
                int tries = pauses.size();
                int cursor = at();
                handled.clear();
                follow(new Numbered());
                boolean done = quiet(3);
                return List.of(ended, cursor, counted, state, tries, done, handled.stream().sorted().toList());""");
    }

    // blueprint-test: R6-4.escaped-failure-closes-its-event
    @Test
    void escapedFailureClosesItsEvent() {
        feed("[3, ['halted', 2, 3], 'unreadable error', 1, true]", """
                feed3();
                shortPauses();
                AtomicInteger refused = new AtomicInteger();
                hook = (name, method, arguments) -> {
                    if (method.equals("updateOne") && String.valueOf(arguments[1]).contains("state=halted") && refused.getAndIncrement() < 2) {
                        throw new IllegalStateException("the halt cannot be built");
                    }
                };
                AtomicInteger runs = new AtomicInteger();
                follow(new Numbered(n -> {
                    if (n == 2) {
                        runs.incrementAndGet();
                        throw unreadable();
                    }
                }));
                state("halted");
                rest(300);
                return List.of(runs.get(), status(), stored().get("error"), at(), refused.get() > 2);""");
    }

    // blueprint-test: R7-8.halt-text-names-the-root-cause
    @Test
    void haltTextNamesTheRootCause() {
        feed("[true, true]", """
                scene();
                put(1);
                shortPauses();
                follow(new Numbered(n -> {
                    throw new IllegalStateException("event store refused", new IllegalArgumentException("schema conflict: amount is missing"));
                }));
                state("halted");
                return java.util.stream.Stream.of(stored().getString("error"), here().statuses().getFirst().error())
                        .map(text -> text.contains("event store refused") && text.contains("schema conflict: amount is missing")).toList();""");
    }

    // ---- lanes ----------------------------------------------------------------------------------------------

    // blueprint-test: P1002-9.keys-run-side-by-side-one-key-in-order
    @Test
    void keysRunSideBySideOneKeyInOrder() {
        feed("[true, 15, 0, [true, true, true, true], 20]", """
                scene();
                for (int n = 1; n <= 20; n++) {
                    put(n, "" + (n - 1) % 4);
                }
                AtomicInteger before = new AtomicInteger(-1);
                AtomicInteger cursor = new AtomicInteger(-1);
                follow(new Numbered(n -> {
                    if (n == 1) {
                        Thread.sleep(500);
                        before.set(handled.size());
                        cursor.set(at());
                    }
                }));
                boolean done = quiet(20);
                List<Object> ordered = new ArrayList<>();
                for (int lane = 0; lane < 4; lane++) {
                    int of = lane;
                    List<Integer> own = handled.stream().filter(n -> (n - 1) % 4 == of).toList();
                    ordered.add(own.size() == 5 && own.equals(own.stream().sorted().toList()));
                }
                return List.of(done, before.get(), cursor.get(), ordered, at());""");
    }

    // blueprint-test: P1002-9.halt-stops-its-key
    @Test
    void haltStopsItsKey() {
        feed("[[1], 0, true, [1, 2, 3]]", """
                scene();
                put(1, "a");
                put(2, "a");
                put(3, "a");
                shortPauses();
                AtomicBoolean fixed = new AtomicBoolean();
                follow(new Numbered(n -> {
                    if (n == 2 && !fixed.get()) {
                        throw real();
                    }
                }));
                state("halted");
                rest(300);
                List<Integer> first = List.copyOf(handled);
                fixed.set(true);
                Object code = repair("retry").get("code");
                boolean done = quiet(3);
                return List.of(first, code, done, handled);""");
    }

    // blueprint-test: P1002-9.older-events-of-other-keys-finish
    @Test
    void olderEventsOfOtherKeysFinish() {
        feed("[['halted', 2, 3], [1], 1]", """
                scene();
                put(1, "a");
                put(2, "b");
                shortPauses();
                follow(new Numbered(n -> {
                    if (n == 1) {
                        Thread.sleep(300);
                    } else {
                        throw real();
                    }
                }));
                state("halted");
                until(5_000, () -> at() == 1);
                return List.of(status(), handled, at());""");
    }

    // blueprint-test: P1002-9.repair-while-another-lane-writes
    @Test
    void repairWhileAnotherLaneWrites() {
        feed("[0, true, [1, 2, 3], 1]", """
                scene();
                put(1, "a");
                put(2, "b");
                shortPauses();
                CountDownLatch open = new CountDownLatch(1);
                AtomicBoolean fixed = new AtomicBoolean();
                AtomicInteger runs = new AtomicInteger();
                follow(new Numbered(n -> {
                    if (n == 1) {
                        runs.incrementAndGet();
                        open.await();
                    } else if (n == 2 && !fixed.get()) {
                        throw real();
                    }
                }));
                state("halted");
                fixed.set(true);
                Object code = repair("retry").get("code");
                rest(200);
                open.countDown();
                put(3, "c");
                boolean done = quiet(3);
                return List.of(code, done, handled.stream().sorted().toList(), runs.get());""");
    }

    // blueprint-test: P1002-7.unhandled-event-moves-the-cursor
    @Test
    void unhandledEventMovesTheCursor() {
        feed("[true, [1], ['running', null, 0]]", """
                scene();
                put(1);
                append("/row/2", "test.row.b", map("n", "broken"));
                long last = append("/row/3", "test.row.b", map("n", List.of()));
                var plain = Subscription.decoder;
                Subscription.decoder = (raw, type) -> {
                    if (!raw.type().equals(A)) {
                        throw new IllegalStateException("decoded " + raw.type());
                    }
                    return plain.decode(raw, type);
                };
                follow(new Numbered());
                boolean moved = until(10_000, () -> ((Number) stored().get("position")).longValue() == last);
                return List.of(moved, handled, status());""");
    }

    // ---- the status -----------------------------------------------------------------------------------------

    // blueprint-test: P1002-3.halt-wins-over-a-retry
    @Test
    void haltWinsOverARetry() {
        feed("[['halted', 2, 3, 'boom'], ['halted', 2, 3, 'boom'], ['halted', 2, 3, 'boom']]", """
                scene();
                put(1);
                put(2);
                var one = new Registry.EventRef(idOf(1), A);
                var two = new Registry.EventRef(idOf(2), A);
                Registry older = new Registry(store0(), List.of("rows_1"));
                older.register("rows_1");
                here().register("rows_1");
                here().halt("rows_1", two, "boom", 3);
                List<Object> out = new ArrayList<>();
                Runnable look = () -> out.add(List.of(stored().get("state"), named(), stored().get("attempts"), stored().get("error")));
                here().retrying("rows_1", one, "slow", 0);
                look.run();
                here().passed("rows_1", one);
                look.run();
                older.retrying("rows_1", one, "late", 0);
                look.run();
                return out;""");
    }

    // blueprint-test: S3-registry.status-names-the-oldest-stuck-event
    @Test
    void statusNamesTheOldestStuckEvent() {
        feed("[[['retrying', 1, 0], ['retrying', 1, 0], ['running', null, 0]], ['halted', 2, 3]]", """
                scene();
                put(1);
                put(2);
                shortPauses();
                Set<Integer> away = ConcurrentHashMap.newKeySet();
                away.addAll(List.of(1, 2));
                Set<Integer> failed = ConcurrentHashMap.newKeySet();
                Thread worker = follow(new Numbered(n -> {
                    if (away.contains(n)) {
                        failed.add(n);
                        throw outage();
                    }
                }));
                List<Object> out = new ArrayList<>();
                until(10_000, () -> failed.size() == 2 && Integer.valueOf(1).equals(named()));
                rest(200);
                out.add(status());
                away.remove(2);
                until(10_000, () -> handled.contains(2));
                rest(200);
                out.add(status());
                away.remove(1);
                quiet(2);
                out.add(status());
                end(worker);
                scene();
                put(1);
                put(2);
                CountDownLatch second = new CountDownLatch(1);
                follow(new Numbered(n -> {
                    if (n == 1) {
                        second.await();
                    }
                    throw real();
                }));
                until(10_000, () -> Integer.valueOf(2).equals(named()) && "halted".equals(stored().get("state")));
                second.countDown();
                rest(1_500);
                return List.of(out, status());""");
    }

    // blueprint-test: S3-registry.halt-and-skip-log-critical
    @Test
    void haltAndSkipLogCritical() {
        feed("[1, true, 0, 1, true]", """
                scene();
                put(1);
                shortPauses();
                var halts = logged(Failure.class);
                var skips = logged(Registry.class);
                follow(new Numbered(n -> { throw real(); }));
                state("halted");
                rest(200);
                List<String> first = java.util.stream.Stream.concat(halts.stream(), skips.stream()).filter(line -> line.contains("CRITICAL")).toList();
                halts.clear();
                skips.clear();
                Object code = repair("skip", idOf(1)).get("code");
                rest(200);
                List<String> second = java.util.stream.Stream.concat(halts.stream(), skips.stream()).filter(line -> line.contains("CRITICAL")).toList();
                return List.of(first.size(), first.getFirst().contains("rows_1") && first.getFirst().contains(idOf(1)), code, second.size(),
                        second.getFirst().contains("rows_1") && second.getFirst().contains(idOf(1)));""");
    }

    // blueprint-test: S3-registry.one-outage-writes-one-status
    @Test
    void oneOutageWritesOneStatus() {
        feed("[['retrying', 'running'], ['retrying', 'running', 'retrying', 'running']]", """
                scene();
                put(1);
                shortPauses();
                List<String> writes = new CopyOnWriteArrayList<>();
                hook = (name, method, arguments) -> {
                    if (method.equals("updateOne") && arguments[1] instanceof Document update && update.get("$set") instanceof Document set && set.get("state") != null) {
                        writes.add(set.getString("state"));
                    }
                };
                AtomicInteger runs = new AtomicInteger();
                follow(new Numbered(n -> {
                    if (runs.getAndIncrement() < 10) {
                        throw outage();
                    }
                }));
                quiet(1);
                List<String> first = List.copyOf(writes);
                runs.set(0);
                put(2);
                quiet(2);
                return List.of(first, writes);""");
    }

    // blueprint-test: S3-registry.first-pass-clears-an-older-count
    @Test
    void firstPassClearsAnOlderCount() {
        feed("[0, 1, true]", """
                feed3();
                shortPauses();
                subscriptions().updateOne(new Document(), new Document("$set", new Document("failures." + idOf(2), 2)));
                Object before = stored().get("position");
                Thread first = follow(new Numbered());
                quiet(3);
                int cleared = counts().size();
                end(first);
                // The event is handled once more, from the cursor of the start.
                subscriptions().updateOne(new Document(), new Document("$set", new Document("position", before)));
                AtomicInteger runs = new AtomicInteger();
                AtomicInteger count = new AtomicInteger();
                follow(new Numbered(n -> {
                    if (n == 2 && runs.getAndIncrement() == 0) {
                        throw real();
                    }
                    if (n == 2) {
                        count.set((Integer) counts().get(idOf(2)));
                    }
                }));
                return List.of(cleared, until(10_000, () -> count.get() > 0) ? count.get() : -1, quiet(3));""");
    }

    // blueprint-test: S3-registry.retry-clears-every-count
    @Test
    void retryClearsEveryCount() {
        feed("[0, true, {'2': 1, '3': 1}]", """
                feed3();
                shortPauses();
                subscriptions().updateOne(new Document(), new Document("$set", new Document("failures." + idOf(2), 2).append("failures." + idOf(3), 2)
                        .append("failures." + idOf(1), 3).append("state", "halted").append("event_id", idOf(1)).append("event_type", A).append("attempts", 3)));
                Object code = repair("retry").get("code");
                Map<String, Object> seen = new ConcurrentHashMap<>();
                Map<Integer, AtomicInteger> runs = Map.of(1, new AtomicInteger(1), 2, new AtomicInteger(), 3, new AtomicInteger());
                follow(new Numbered(n -> {
                    int run = runs.get(n).getAndIncrement();
                    if (n > 1 && run == 0) {
                        throw real();
                    }
                    if (n > 1) {
                        seen.put("" + n, counts().get(idOf(n)));
                    }
                }));
                return List.of(code, quiet(3), seen);""");
    }

    // blueprint-test: S3-registry.retrying-left-by-a-stopped-worker-ends
    @Test
    void retryingLeftByAStoppedWorkerEnds() {
        feed("[true, ['running', null, 0]]", """
                scene();
                subscriptions().updateOne(new Document(), new Document("$set", new Document("state", "retrying").append("event_id", "7")
                        .append("event_type", A).append("error", "lost").append("attempts", 0)));
                follow(new Numbered());
                return List.of(state("running"), status());""");
    }

    // ---- the cursor -----------------------------------------------------------------------------------------

    // blueprint-test: S3-cursor.saved-while-running-and-again-after-a-failure
    @Test
    void savedWhileRunningAndAgainAfterAFailure() {
        feed("[true, true, true, true]", """
                scene();
                AtomicInteger saves = new AtomicInteger();
                AtomicBoolean lost = new AtomicBoolean();
                hook = (name, method, arguments) -> {
                    if (method.equals("updateOne") && String.valueOf(arguments[1]).contains("position=") && saves.incrementAndGet() == 2) {
                        lost.set(true);
                        throw outage();
                    }
                };
                Thread worker = follow(new Numbered());
                put(1);
                put(2);
                boolean first = until(5_000, () -> at() == 2);
                rest(300);
                put(3);
                put(4);
                boolean second = until(5_000, () -> at() == 4);
                return List.of(first, second, lost.get(), worker.isAlive());""");
    }

    // blueprint-test: S3-cursor.save-never-moves-back
    @Test
    void saveNeverMovesBack() {
        feed("9", """
                scene();
                subscriptions().updateOne(new Document(), new Document("$set", new Document("position", 9L)));
                new Cursor(store0()).save("rows_1", 7, null, List.of());
                return new Cursor(store0()).load("rows_1");""");
    }

    // ---- no answer ------------------------------------------------------------------------------------------

    private static final String STANDSTILL = """
            AtomicLong ahead = new AtomicLong();
            Times.clock = () -> java.time.Instant.now().plusMillis(ahead.get());
            CountDownLatch answer = new CountDownLatch(1);
            CountDownLatch inside = new CountDownLatch(1);
            feed3();
            shortPauses();
            """;

    // blueprint-test: R8-15.event-without-an-answer-shows-as-retrying
    @Test
    void eventWithoutAnAnswerShowsAsRetrying() {
        feed("['running', ['retrying', 2, 0], 'no progress for 30 s', true, false, 0, ['rows_1'], true, [1, 2, 3], ['running', null, 0]]", STANDSTILL + """
                AtomicReference<java.time.Instant> started = new AtomicReference<>();
                follow(new Numbered(n -> {
                    if (n == 2) {
                        started.set(java.time.Instant.now());
                        inside.countDown();
                        answer.await();
                    }
                }));
                inside.await();
                ahead.set(Subscription.STANDSTILL_MS - 5_000);
                rest(500);
                Object before = stored().get("state");
                ahead.set(Subscription.STANDSTILL_MS + 500);
                state("retrying");
                List<Object> shown = status();
                Object error = stored().get("error");
                boolean since = Math.abs(java.time.Duration.between(started.get(), java.time.Instant.parse(stored().getString("since"))).toMillis()) < 2_000;
                boolean counted = stored().containsKey("failures");
                int early = here().report(0).degraded().size();
                ahead.set(Registry.DEGRADED_AFTER_MS + 500);
                List<String> degraded = here().report(0).degraded().stream().map(Registry.Degraded::id).toList();
                answer.countDown();
                boolean done = quiet(3);
                return List.of(before, shown, error, since, counted, early, degraded, done, handled.stream().sorted().toList(), status());""");
    }

    // blueprint-test: R8-15.standstill-ends-in-the-real-failure
    @Test
    void standstillEndsInTheRealFailure() {
        feed("[[3, ['halted', 2, 3], true], [true, ['retrying', 2, 0], true]]", """
                List<Object> out = new ArrayList<>();
                for (boolean fatal : List.of(true, false)) {
                """ + STANDSTILL + """
                    AtomicInteger runs = new AtomicInteger();
                    Thread worker = follow(new Numbered(n -> {
                        if (n == 2) {
                            runs.incrementAndGet();
                            inside.countDown();
                            answer.await();
                            throw fatal ? real() : outage();
                        }
                    }));
                    inside.await();
                    ahead.set(Subscription.STANDSTILL_MS + 500);
                    state("retrying");
                    answer.countDown();
                    if (fatal) {
                        state("halted");
                        rest(200);
                        out.add(List.of(runs.get(), status(), stored().getString("error").contains("boom")));
                    } else {
                        until(10_000, () -> stored().getString("error").contains("lost"));
                        until(10_000, () -> runs.get() > 5);
                        out.add(List.of(runs.get() > 5, status(), stored().getString("error").contains("lost")));
                    }
                    end(worker);
                }
                return out;""");
    }

    // ---- limits ---------------------------------------------------------------------------------------------

    // blueprint-test: S4.cursor-is-saved-in-bursts
    @Test
    void cursorIsSavedInBursts() {
        feed("[true, true, 200]", """
                scene();
                for (int n = 1; n <= 200; n++) {
                    put(n);
                }
                AtomicInteger writes = new AtomicInteger();
                hook = (collection, method, arguments) -> {
                    if (collection.equals("subscriptions") && method.matches("(update|replace|insert|bulk|findOneAnd).*")) {
                        writes.incrementAndGet();
                    }
                };
                follow(new Numbered());
                boolean done = quiet(200);
                rest(500);
                return List.of(done, writes.get() > 0 && writes.get() < 50, at());""");
    }

    // blueprint-test: S4.in-flight-and-window-are-bounded
    @Test
    void inFlightAndWindowAreBounded() {
        feed("[[true, 16, 40], [true, 1024, 1024, true]]", """
                List<Object> out = new ArrayList<>();
                scene();
                for (int n = 1; n <= 40; n++) {
                    put(n);
                }
                CountDownLatch all = new CountDownLatch(1);
                AtomicInteger at = new AtomicInteger();
                AtomicInteger most = new AtomicInteger();
                Thread first = follow(new Numbered(n -> {
                    most.accumulateAndGet(at.incrementAndGet(), Math::max);
                    all.await();
                    at.decrementAndGet();
                }));
                boolean full = until(10_000, () -> at.get() == 16);
                rest(1_000);
                all.countDown();
                quiet(40);
                out.add(List.of(full, most.get(), handled.size()));
                end(first);
                scene();
                for (int n = 1; n <= 1_201; n++) {
                    put(n);
                }
                CountDownLatch one = new CountDownLatch(1);
                AtomicInteger taken = new AtomicInteger();
                Numbered rows = new Numbered(n -> {
                    if (n == 1) {
                        one.await();
                    }
                });
                rows.key = raw -> {
                    taken.incrementAndGet();
                    return raw.subject();
                };
                follow(rows);
                boolean held = until(30_000, () -> handled.size() >= 1_024);
                rest(1_000);
                int window = taken.get() - 1;
                int behind = handled.size();
                one.countDown();
                out.add(List.of(held, behind, window, quiet(1_201) && handled.size() == 1_201));
                return out;""");
    }
}
