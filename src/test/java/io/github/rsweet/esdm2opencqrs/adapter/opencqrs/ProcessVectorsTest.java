package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.checkAll;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.inputs;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.load;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The shared vectors of the process managers, asked of the generated apps on both targets. */
class ProcessVectorsTest {

    private static final String STEPS = """
            var definition = %s;
            class Run {
                final Map<String, Document> records = new TreeMap<>();

                Document onEvent(Document record, Map<?, ?> event) {
                    return next(record, ProcessManager.onEvent(definition, ProcessManager.stored(definition, record),
                            new ProcessManager.FeedEvent((String) event.get("id"), ((Number) event.get("position")).longValue(), (String) event.get("type"),
                                    (String) event.get("time"), (Map<String, Object>) event.get("data"))));
                }

                Document onTimer(Document record, String timer, String armingId) {
                    return next(record, ProcessManager.onTimer(definition, ProcessManager.stored(definition, record), timer, armingId));
                }

                Document next(Document before, ProcessManager.Step step) {
                    return step == null ? null : Document.parse(step.instance().toJson());
                }
            }
            """;

    private static final String LOAN_WATCH = STEPS.formatted("app.library.processes.LoanWatchProcessManager.DEFINITION");
    private static final String TRIAL_EXPIRY = STEPS.formatted("app.trials.processes.TrialExpiryProcessManager.DEFINITION");

    private static Object ask(String manager, boolean postgres, Map<String, ?> input, String body) {
        boolean loans = manager.equals("loan-watch");
        return GeneratedApp.of(loans ? "library" : "trials", postgres).ask(Map.of(), input, (loans ? LOAN_WATCH : TRIAL_EXPIRY) + body);
    }

    private static void byManager(Vectors.Suite suite, String body) {
        for (boolean postgres : VectorsTest.TARGETS) {
            for (String manager : List.of("loan-watch", "trial-expiry")) {
                List<Vectors.Case> cases = suite.cases().stream().filter(one -> manager.equals(one.input().get("manager"))).toList();
                Vectors.Suite part = new Vectors.Suite(suite.name(), suite.data(), cases);
                checkAll(part, ask(manager, postgres, Map.of("cases", inputs(part), "data", suite.data()), body));
            }
        }
    }

    // blueprint-test: V.outbox-id
    @Test
    void outboxId() {
        Vectors.Suite suite = load("outbox-id");
        for (boolean postgres : VectorsTest.TARGETS) {
            checkAll(suite, ask("loan-watch", postgres, Map.of("cases", inputs(suite)), """
                    List<Object> out = new ArrayList<>();
                    for (Object one : (List<?>) input.get("cases")) {
                        Map<?, ?> i = (Map<?, ?>) one;
                        out.add(map("value", ProcessManager.outboxId((String) i.get("manager"), (String) i.get("instance"),
                                (String) i.get("trigger"), ((Number) i.get("index")).intValue())));
                    }
                    return out;"""));
        }
    }

    // blueprint-test: V.arming-id
    @Test
    void armingId() {
        Vectors.Suite suite = load("arming-id");
        for (boolean postgres : VectorsTest.TARGETS) {
            checkAll(suite, ask("loan-watch", postgres, Map.of("cases", inputs(suite)), """
                    List<Object> out = new ArrayList<>();
                    for (Object one : (List<?>) input.get("cases")) {
                        Map<?, ?> i = (Map<?, ?>) one;
                        out.add(map("value", ProcessManager.armingId((String) i.get("manager"), (String) i.get("instance"),
                                (String) i.get("timer"), (String) i.get("trigger"))));
                    }
                    return out;"""));
        }
    }

    // blueprint-test: V.timer-due
    @Test
    void timerDue() {
        Vectors.Suite suite = load("timer-due");
        for (boolean postgres : VectorsTest.TARGETS) {
            checkAll(suite, ask("loan-watch", postgres, Map.of("cases", inputs(suite)), """
                    List<Object> out = new ArrayList<>();
                    for (Object one : (List<?>) input.get("cases")) {
                        Map<?, ?> i = (Map<?, ?>) one;
                        out.add(map("value", ProcessManager.addTime((String) i.get("from"), ((Number) i.get("value")).longValue(),
                                java.time.temporal.ChronoUnit.valueOf(((String) i.get("unit")).toUpperCase(Locale.ROOT)))));
                    }
                    return out;"""));
        }
    }

    // blueprint-test: V.pm-step
    @Test
    void pmStep() {
        byManager(load("pm-step"), """
                List<Object> out = new ArrayList<>();
                for (Object one : (List<?>) input.get("cases")) {
                    Map<?, ?> i = (Map<?, ?>) one;
                    Document record = i.get("record") == null ? null : Document.parse(JSON.writeValueAsString(i.get("record")));
                    Map<?, ?> trigger = (Map<?, ?>) i.get("trigger");
                    out.add(map("value", trigger.get("event") != null
                            ? new Run().onEvent(record, (Map<?, ?>) trigger.get("event"))
                            : new Run().onTimer(record, (String) trigger.get("timer"), (String) trigger.get("armingId"))));
                }
                return out;""");
    }

    private static final String SEQUENCE = """
            List<Object> out = new ArrayList<>();
            for (Object one : (List<?>) input.get("cases")) {
                Map<?, ?> i = (Map<?, ?>) one;
                Map<?, ?> events = (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) input.get("data")).get("events")).get(i.get("manager"));
                Map<String, Document> records = new TreeMap<>();
                List<Object> applied = new ArrayList<>();
                for (Object each : (List<?>) i.get("triggers")) {
                    Map<?, ?> trigger = (Map<?, ?>) each;
                    String instance = (String) trigger.get("instance");
                    Document before = records.get(instance);
                    Document after;
                    if (trigger.get("event") != null) {
                        Map<?, ?> event = (Map<?, ?>) events.get(trigger.get("event"));
                        int at = ((Number) trigger.get("at")).intValue();
                        Map<String, Object> data = new LinkedHashMap<>((Map<String, Object>) event.get("data"));
                        data.put("id", instance);
                        after = new Run().onEvent(before, map("id", "" + at, "position", at, "type", event.get("type"),
                                "time", "2026-01-01T00:00:%02d.000Z".formatted(at), "data", data));
                        if (after != null && before != null && before.getBoolean("retired")) {
                            List<Object> owed = new ArrayList<>(before.getList("outbox", Object.class));
                            owed.addAll(after.getList("outbox", Object.class));
                            after.put("outbox", owed);
                        }
                    } else {
                        after = new Run().onTimer(before, (String) trigger.get("timer"), (String) trigger.get("armingId"));
                    }
                    applied.add(after != null);
                    if (after != null) {
                        records.put(instance, after);
                    }
                }
                out.add(map("value", map("applied", applied, "records", new ArrayList<>(records.values()))));
            }
            return out;""";

    // blueprint-test: V.pm-sequence
    @Tag("full")
    @Test
    void pmSequence() {
        byManager(load("pm-sequence"), SEQUENCE);
    }

    // blueprint-test: V.pm-sequence-sample
    @Test
    void pmSequenceSample() {
        Vectors.Suite suite = load("pm-sequence");
        List<?> sample = (List<?>) suite.data().get("sample");
        List<Vectors.Case> cases = suite.cases().stream().filter(one -> sample.contains(one.id())).toList();
        org.junit.jupiter.api.Assertions.assertEquals(sample.size(), cases.size());
        byManager(new Vectors.Suite(suite.name(), suite.data(), cases), SEQUENCE);
    }

    /** What a driver needs to draw the steps of a seed and to let loan-watch take them without a fault. */
    static final String SCHEDULE = LOAN_WATCH + """
            class Schedule {
                long x;

                int pick(int n) {
                    x = x * 48271 % 2147483647L;
                    return (int) (x % n);
                }

                List<Map<String, Object>> steps(long seed) {
                    x = seed;
                    for (int i = 0; i < 10; i++) {
                        pick(1);
                    }
                    List<String> events = List.of("opened", "opened-due", "renewed", "renewed-due", "renewed-due", "held", "reminded", "overdue", "overdue", "returned");
                    List<String> faults = List.of("none", "again", "older", "rival", "kill", "lost-send", "lost-answer", "halt");
                    List<Map<String, Object>> steps = new ArrayList<>();
                    for (int at = 1; at <= 16; at++) {
                        String instance = pick(2) == 0 ? "i1" : "i2";
                        String event = events.get(pick(10));
                        String fault = faults.get(pick(8));
                        int k = pick(10);
                        Map<String, Object> step = map("event", event, "instance", instance, "at", at, "fault", fault);
                        if (fault.equals("kill")) {
                            step.put("after", k % 5);
                        }
                        if (fault.equals("halt")) {
                            step.put("repair", k % 2 == 0 ? "retry" : "skip");
                        }
                        steps.add(step);
                    }
                    return steps;
                }

                Map<String, Object> event(Map<?, ?> events, Map<?, ?> step) {
                    Map<?, ?> event = (Map<?, ?>) events.get(step.get("event"));
                    int at = ((Number) step.get("at")).intValue();
                    Map<String, Object> data = new LinkedHashMap<>((Map<String, Object>) event.get("data"));
                    data.put("id", step.get("instance"));
                    return map("id", "" + at, "position", at, "type", event.get("type"), "time", "2026-01-01T00:00:%02d.000Z".formatted(at), "data", data);
                }

                /** What the steps without their faults leave behind. */
                Map<String, Object> expected(Map<?, ?> events, List<Map<String, Object>> steps) {
                    Run run = new Run();
                    String now = Times.now();
                    List<Object> sent = new ArrayList<>();
                    List<Object> skipped = new ArrayList<>();
                    for (Map<String, Object> step : steps) {
                        String instance = (String) step.get("instance");
                        Document after = run.onEvent(run.records.get(instance), event(events, step));
                        while (after != null) {
                            run.records.put(instance, after);
                            for (Document command : after.getList("outbox", Document.class)) {
                                if ("skip".equals(step.get("repair"))) {
                                    skipped.add(command.get("id"));
                                } else {
                                    sent.add(command);
                                }
                            }
                            after.put("outbox", List.of());
                            Document timers = after.get("timers", Document.class);
                            String due = timers.keySet().stream().filter(name -> ((Document) timers.get(name)).getString("due").compareTo(now) <= 0)
                                    .findFirst().orElse(null);
                            after = due == null ? null : run.onTimer(after, due, ((Document) timers.get(due)).getString("armingId"));
                        }
                    }
                    return map("records", new ArrayList<>(run.records.values()), "sent", sent, "skipped", skipped);
                }
            }
            """;

    // blueprint-test: V.pm-schedule
    @Test
    void pmSchedule() {
        Vectors.Suite suite = load("pm-schedule");
        for (boolean postgres : VectorsTest.TARGETS) {
            checkAll(suite, GeneratedApp.of("library", postgres).ask(Map.of(), Map.of("cases", inputs(suite), "data", suite.data()), SCHEDULE + """
                    List<Object> out = new ArrayList<>();
                    Map<?, ?> events = (Map<?, ?>) ((Map<?, ?>) input.get("data")).get("events");
                    for (Object one : (List<?>) input.get("cases")) {
                        Schedule schedule = new Schedule();
                        List<Map<String, Object>> steps = schedule.steps(((Number) ((Map<?, ?>) one).get("seed")).longValue());
                        Map<String, Object> value = map("steps", steps);
                        value.putAll(schedule.expected(events, steps));
                        out.add(map("value", value));
                    }
                    return out;"""));
        }
    }

    // blueprint-test: V.pm-commit-guard
    @Test
    void pmCommitGuard() {
        Vectors.Suite suite = load("pm-commit-guard");
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                checkAll(suite, GeneratedApp.of("library", postgres).ask(stores.env(), Map.of("cases", inputs(suite)), """
                        var definition = app.library.processes.LoanWatchProcessManager.DEFINITION;
                        ProcessEngine engine = new ProcessEngine(definition, database(), (type, data, meta) -> {}, Subscription.feed(definition.id(), store(), registry()));
                        List<Object> out = new ArrayList<>();
                        for (Object one : (List<?>) input.get("cases")) {
                            Map<?, ?> i = (Map<?, ?>) one;
                            var records = collection(definition.collection());
                            records.drop();
                            String id = "l1";
                            if (i.get("stored") != null) {
                                Document stored = Document.parse(JSON.writeValueAsString(i.get("stored")));
                                id = stored.getString("_id");
                                records.insertOne(stored);
                            }
                            Map<?, ?> guard = (Map<?, ?>) i.get("guard");
                            long position = ((Number) guard.get("position")).longValue();
                            Document next = ProcessManager.fresh(definition, id).append("position", position).append("state", new Document("written", true));
                            boolean applied = engine.commit(new ProcessManager.Step(next, List.of(), List.of()), guard.get("kind").equals("event")
                                    ? ProcessEngine.Guard.event(position)
                                    : new ProcessEngine.Guard(position, (String) guard.get("timer"), (String) guard.get("armingId")));
                            Document after = records.find(new Document("_id", id)).first();
                            boolean written = after != null && after.get("state") instanceof Document state && state.containsKey("written");
                            if (applied != written) {
                                throw new AssertionError("the answer and the record disagree: " + one);
                            }
                            out.add(map("value", applied));
                        }
                        return out;"""));
            }
        }
    }
}
