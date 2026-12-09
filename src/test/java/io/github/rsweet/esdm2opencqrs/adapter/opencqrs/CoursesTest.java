package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.adapter.opencqrs.GeneratedApp.Edit;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** What the proposals promise beyond one event of one aggregate, on real stores: the example app courses. */
class CoursesTest {

    static final String READY = "web();\npositions();\n";

    private static final String INVOICE = "name: invoice\nscope: { domain: courses, boundedContext: office }\n";

    static final Edit CHEAP = model(INVOICE, "name: invoice\nmetadata: { annotations: { esdm-extensions.io/lang: feel } }\n"
            + "scope: { domain: courses, boundedContext: office }\ninvariants: [{ name: cheap, rule: price < 100 }]\n");

    /** The policy of the app, whose second command fails twice before it works. */
    static final String FAILS_TWICE = """
            AtomicInteger failures = new AtomicInteger(2);
            Failure.pause = millis -> {};
            var router = bean(com.opencqrs.framework.command.CommandRouter.class);
            var policy = new app.courses.policies.BillAndTellPolicy(bean(app.courses.write.office.invoice.InvoiceCommands.class),
                    new app.courses.write.office.notice.NoticeCommands(router, store()) {
                        @Override
                        public String runAddNotice(Object data, Map<String, ?> meta) {
                            if (failures.getAndDecrement() > 0) {
                                throw new IllegalStateException("no");
                            }
                            return super.runAddNotice(data, meta);
                        }
                    });
            """;

    static final String BILLS = "var policy = definition(app.courses.policies.BillAndTellPolicy.class);\n";
    private static final String LISTS = "var courses = definition(app.courses.read.enrolment.courses.CoursesProjector.class);\n";

    static Edit model(String from, String to) {
        return new Edit("model/courses.esdm.yaml", from, to);
    }

    static void courses(String expected, String body, Edit... edits) {
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.fresh(GeneratedApp.of("courses", postgres, edits), expected, READY + body, "Courses");
        }
    }

    private static GeneratedApp app(String name, boolean postgres, String model) {
        try {
            Path folder = Files.createTempDirectory("opencqrs-model-");
            Files.createDirectories(folder.resolve("model"));
            Files.writeString(folder.resolve("model/" + name + ".esdm.yaml"), model);
            try {
                return GeneratedApp.from(name, folder, postgres);
            } finally {
                try (Stream<Path> files = Files.walk(folder)) {
                    files.sorted(java.util.Comparator.reverseOrder()).forEach(file -> file.toFile().delete());
                }
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static void lab(String model, String expected, String body) {
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.fresh(app("lab", postgres, model), expected, READY + body, "Courses");
        }
    }

    // ---- several events -------------------------------------------------------------------------------------

    private static final String C1 = "append(\"/course/c1\", OPENED, map(\"id\", \"c1\", \"title\", \"Yoga\", \"seats\", 5, \"minimum\", 1, \"status\", \"open\"));\n";

    // blueprint-test: R9-1.several-events-are-one-write
    @Test
    void severalEventsAreOneWrite() {
        CommandTest.raced("courses", 0, stores -> {}, "[409, ['course-opened'], 200, {'id': 'c1', 'minimum': 3}, {'id': 'c1', 'status': 'closed'},"
                + " ['course-opened', 'minimum-changed', 'course-closed']]", C1 + """
                ((Runnable) input.get("arm")).run();
                List<Object> out = new ArrayList<>();
                out.add(post("/enrolment/close-course", map("id", "c1", "minimum", 99)).status());
                out.add(types());
                out.add(post("/enrolment/close-course", map("id", "c1", "minimum", 3)).status());
                events().stream().skip(1).forEach(event -> out.add(event.payload()));
                out.add(types());
                return out;""", appends -> assertThat(appends).hasSize(1), "Courses");
    }

    // blueprint-test: R9-1.only-the-last-event-deletes
    @Test
    void onlyTheLastEventDeletes() {
        courses("[[2], []]", LISTS + """
                run(courses);
                String id = opened();
                post("/enrolment/change-minimum", map("id", id, "minimum", 2));
                settled(courses);
                Object changed = rows("/enrolment/list-courses").stream().map(row -> row.get("minimum")).toList();
                post("/enrolment/close-course", map("id", id, "minimum", 3));
                settled(courses);
                return List.of(changed, rows("/enrolment/list-courses"));""", RulesTest.DELETE);
    }

    // ---- invariants of an aggregate -------------------------------------------------------------------------

    private static String refusal(String command, String invariant) {
        return "[409, '" + command + " breaks " + invariant + "', {'errorCode': 'INVARIANT_VIOLATION', 'command': '" + command + "', 'invariant': '" + invariant + "'}]";
    }

    // blueprint-test: R9-2.broken-invariant-stores-nothing
    @Test
    void brokenInvariantStoresNothing() {
        courses("[" + refusal("open-course", "a-course-has-seats") + "," + refusal("open-course", "a-course-has-seats") + ","
                + refusal("change-minimum", "the-minimum-fits-the-seats") + ", 200, ['course-opened', 'minimum-changed']]", """
                List<Object> out = new ArrayList<>(List.of(told(open("seats", 0, "minimum", 0)), told(open("seats", 0, "minimum", 5))));
                String id = opened();
                out.add(told(post("/enrolment/change-minimum", map("id", id, "minimum", 6))));
                out.add(send("change-minimum", "id", id, "minimum", 5));
                out.add(types());
                return out;""");
    }

    // blueprint-test: R9-2.null-does-not-hold
    @Test
    void invariantThatGivesNullIsBroken() {
        courses("['409 INVARIANT_VIOLATION a-course-has-seats', '409 INVARIANT_VIOLATION a-course-has-seats', 200]",
                "return List.of(code(open()), code(open(\"details\", map())), code(open(\"details\", map(\"rooms\", 1))));",
                model("rule: seats >= 1", "rule: details.rooms >= 1"));
    }

    // blueprint-test: R9-2.lost-race-judges-again
    @Test
    void lostRaceJudgesAgain() {
        CommandTest.raced("courses", 1, stores -> stores.append("/course/c1", "courses.course.course-opened",
                Map.of("id", "c1", "title", "Yoga", "seats", 2, "minimum", 0, "status", "open")),
                "[" + refusal("change-minimum", "the-minimum-fits-the-seats") + ", ['course-opened', 'course-opened']]", C1 + """
                ((Runnable) input.get("arm")).run();
                return List.of(told(post("/enrolment/change-minimum", map("id", "c1", "minimum", 4))), types());""",
                appends -> assertThat(appends).hasSize(1), "Courses");
    }

    // blueprint-test: R9-2.stored-events-are-not-judged
    @Test
    void storedEventsAreNotJudged() {
        courses("[['running', 0], [9], '409 INVARIANT_VIOLATION the-minimum-fits-the-seats', 200]", LISTS + """
                append("/course/old", OPENED, map("id", "old", "title", "Old", "seats", 1, "minimum", 9, "status", "open"));
                run(courses);
                settled(courses);
                return List.of(state(courses), rows("/enrolment/list-courses").stream().map(row -> row.get("minimum")).toList(),
                        send("change-details", "id", "old", "details", map()), send("change-minimum", "id", "old", "minimum", 1));""");
    }

    // ---- policies -------------------------------------------------------------------------------------------

    // blueprint-test: R9-3.every-event-sends-every-command
    @Test
    void everyEventSendsEveryCommand() {
        courses("[['invoice-raised', 's1', 10, true], ['notice-written', 's1', null, true], ['invoice-raised', 's2', 20, true], ['notice-written', 's2', null, true]]", BILLS + """
                String course = opened();
                run(policy);
                book(course, "s1", 10);
                guest(course, "s2", "price", 20);
                settled(policy);
                Map<Object, String> ids = new HashMap<>();
                events().stream().filter(event -> event.type().endsWith("-booked")).forEach(event -> ids.put(event.payload().get("student"), event.id()));
                List<List<Object>> out = new ArrayList<>();
                events().stream().filter(event -> event.meta().get(Write.CAUSATION) != null).forEach(event -> {
                    Map<String, Object> data = event.payload();
                    out.add(Arrays.asList(last(event), data.get("student"), data.get("price"), event.meta().get(Write.CAUSATION)
                            .equals(POLICY + ":" + ids.get(data.get("student")) + ":" + (last(event).endsWith("raised") ? 0 : 1))));
                });
                out.sort(Comparator.comparing(each -> (String) each.get(1)));
                return out;""");
    }

    // blueprint-test: R9-3.refused-command-does-not-stop-the-next
    @Test
    void refusedCommandDoesNotStopTheNext() {
        courses("[['running', 0], ['notice-written'], 1]", BILLS + """
                List<String> lines = logged(null);
                String course = opened();
                run(policy);
                book(course, "s1", 500);
                settled(policy);
                return List.of(state(policy), types().stream().skip(2).toList(),
                        lines.stream().filter(line -> line.startsWith("WARN") && line.contains("the reaction is done")).count());""", CHEAP);
    }

    // blueprint-test: R9-3.retry-sends-only-what-is-missing
    @Test
    void retrySendsOnlyWhatIsMissing() {
        courses("[['invoice-raised', 'notice-written'], -1, 'running']", FAILS_TWICE + """
                String course = opened();
                run(policy);
                book(course, "s1", 10);
                settled(policy);
                return List.of(types().stream().skip(2).toList(), failures.get(), state(policy).get(0));""");
    }

    // blueprint-test: R9-18.field-nothing-gives-has-its-default
    @Test
    void fieldNothingGivesHasItsDefault() {
        courses("['Your seat is paid for.']", BILLS + """
                String course = opened();
                run(policy);
                book(course, "s1", 10);
                settled(policy);
                return each(WRITTEN, "text");""");
    }

    private static String target(String name, String id, String other) {
        return """
                ---
                apiVersion: schema.esdm.io/core/v1
                kind: aggregate
                name: NAME
                scope: { domain: lab, boundedContext: desk }
                identifiedBy: { source: state, field: ID }
                state: { type: object, properties: { ID: { type: string }, OTHER: { type: string } }, required: [ID] }
                ---
                apiVersion: schema.esdm.io/core/v1
                kind: event
                name: NAME-opened
                scope: { domain: lab, boundedContext: desk, aggregate: NAME }
                data: { type: object, properties: { ID: { type: string }, OTHER: { type: string } }, required: [ID, OTHER] }
                ---
                apiVersion: schema.esdm.io/core/v1
                kind: command
                name: open-NAME
                scope: { domain: lab, boundedContext: desk, aggregate: NAME }
                data: { type: object, properties: { OTHER: { type: string } }, required: [OTHER] }
                publishes: [NAME-opened]
                ---
                apiVersion: schema.esdm.io/core/v1
                kind: event
                name: NAME-marked
                scope: { domain: lab, boundedContext: desk, aggregate: NAME }
                data: { type: object, properties: { ID: { type: string } }, required: [ID] }
                ---
                apiVersion: schema.esdm.io/core/v1
                kind: command
                name: mark-NAME
                scope: { domain: lab, boundedContext: desk, aggregate: NAME }
                data: { type: object, properties: { ID: { type: string } }, required: [ID] }
                publishes: [NAME-marked]
                """.replace("NAME", name).replace("OTHER", other).replace("ID", id);
    }

    static final String LAB = """
            apiVersion: schema.esdm.io/core/v1
            kind: domain
            name: lab
            ---
            apiVersion: schema.esdm.io/core/v1
            kind: bounded-context
            name: desk
            scope: { domain: lab }
            """;

    // blueprint-test: R9-17.several-targets-have-one-lane
    @Test
    void severalTargetsHaveOneLane() {
        lab(LAB + target("left", "id", "right") + target("right", "right", "note") + """
                ---
                apiVersion: schema.esdm.io/core/v1
                kind: policy
                name: mark-both
                scope: { domain: lab }
                deliveryGuarantee: at-most-once
                handles: [{ boundedContext: desk, aggregate: left, event: left-opened }]
                emits:
                  - { boundedContext: desk, aggregate: left, command: mark-left }
                  - { boundedContext: desk, aggregate: right, command: mark-right }
                """, "[['l1'], ['l1', 'r', 'l2', 'r']]", """
                List<Object> begun = new CopyOnWriteArrayList<>();
                CountDownLatch go = new CountDownLatch(1);
                java.util.function.Function<Object, String> begin = id -> {
                    begun.add(id);
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    return "";
                };
                var policy = new app.lab.policies.MarkBothPolicy(new app.lab.write.desk.left.LeftCommands(null, null) {
                    @Override
                    public String runMarkLeft(Object data, Map<String, ?> meta) {
                        return begin.apply(((Map<?, ?>) data).get("id"));
                    }
                }, new app.lab.write.desk.right.RightCommands(null, null) {
                    @Override
                    public String runMarkRight(Object data, Map<String, ?> meta) {
                        return begin.apply(((Map<?, ?>) data).get("right"));
                    }
                });
                for (int n : List.of(1, 2)) {
                    append("/left/l" + n, "lab.left.left-opened", map("id", "l" + n, "right", "r"));
                }
                run(policy);
                until(10_000, () -> !begun.isEmpty());
                Thread.sleep(300);
                List<Object> before = List.copyOf(begun);
                go.countDown();
                until(10_000, () -> begun.size() == 4);
                return List.of(before, begun);""");
    }

    private static final String SKIPPED = "lines.stream().filter(line -> line.startsWith(\"INFO\") && line.contains(\"only-paid-seats\"))";

    // blueprint-test: R9-4.false-constraint-ends-the-reaction
    @Test
    void falseConstraintEndsTheReaction() {
        courses("[['running', 0], ['s2'], ['INFO event N skipped, only-paid-seats does not hold, the reaction is done']]", BILLS + """
                List<String> lines = logged(null);
                String course = opened();
                run(policy);
                book(course, "s1", 0);
                settled(policy);
                book(course, "s2", 1);
                settled(policy);
                String free = events(BOOKED).getFirst().id();
                return List.of(state(policy), each(RAISED, "student"), SKIPPED.map(line -> line.replace("event " + free + " ", "event N ")).toList());""".replace("SKIPPED", SKIPPED));
    }

    // blueprint-test: R9-4.null-does-not-hold
    @Test
    void constraintThatGivesNullDoesNotHold() {
        courses("[['running', 0], ['course-opened', 'guest-booked'], 1]", BILLS + """
                List<String> lines = logged(null);
                String course = opened();
                run(policy);
                guest(course, "s1");
                settled(policy);
                return List.of(state(policy), types(), SKIPPED.count());""".replace("SKIPPED", SKIPPED),
                model("    price: { type: number, default: 0 }\n  required: [booking, course, student, price]", "    price: { type: number }\n  required: [booking, course, student]"));
    }

    private static final String ONE_INVOICE = """
            kind: dynamic-consistency-boundary
            name: one-invoice-per-student
            metadata: { annotations: { esdm-extensions.io/lang: feel } }
            scope: { domain: courses, boundedContext: office }
            identifiedBy:
              - { name: student, source: command-payload, field: student }
            consults:
              - { boundedContext: office, aggregate: invoice, event: invoice-raised, criteria: event.student = student }
            invariants:
              - { name: only-one, rule: count(events) <= 1 }
            ---
            apiVersion: schema.esdm.io/core/v1
            kind: policy
            name: bill-and-tell
            """;

    // blueprint-test: R9-16.repeated-create-is-recognised-first
    @Test
    void repeatedCreateIsRecognisedFirst() {
        courses("[0, 1, 1, 2]", BILLS + """
                List<String> lines = logged(null);
                String course = opened();
                book(course, "s1", 10);
                deliver(policy, events(BOOKED).getLast());
                deliver(policy, events(BOOKED).getLast());
                Callable<Long> refused = () -> lines.stream().filter(line -> line.startsWith("WARN") && line.contains("the reaction is done")).count();
                long repeated = refused.call();
                post("/enrolment/release-seat", map("course", course, "student", "s1"));
                book(course, "s1", 10);
                deliver(policy, events(BOOKED).getLast());
                return List.of(repeated, refused.call(), events(RAISED).size(), events(WRITTEN).size());""",
                model("kind: policy\nname: bill-and-tell\n", ONE_INVOICE));
    }

    // ---- commands of a boundary -----------------------------------------------------------------------------

    // blueprint-test: R9-5.bound-command-writes-its-own-stream
    @Test
    void boundCommandWritesItsOwnStream() {
        courses("""
                [200, ['id'], true, [true, true, 's1', 10, 'web'],
                 [409, 'book-seat breaks the-course-exists of booking', {'errorCode': 'INVARIANT_VIOLATION', 'command': 'book-seat', 'boundary': 'booking', 'invariant': 'the-course-exists'}],
                 {'errorCode': 'INVARIANT_VIOLATION', 'command': 'book-seat', 'boundary': 'one-seat-per-student', 'invariant': 'one-seat-at-a-time'}, 2]""", """
                String course = opened();
                Answered answer = book(course, "s1", 10);
                Object id = answer.body().get("id");
                var event = events(BOOKED).getFirst();
                Map<String, Object> data = new HashMap<>(event.payload());
                List<Object> fields = List.of(id.equals(data.remove("booking")), course.equals(data.remove("course")), data.remove("student"), data.remove("price"), data.remove("channel"));
                return List.of(answer.status(), answer.body().keySet(), event.subject().equals("/enrolment/" + id) && data.isEmpty(), fields,
                        told(book("nobody", "s1", 10)), book(course, "s1", 10).body().get("details"), types().size());""");
    }

    // blueprint-test: R9-5.last-seat-goes-to-one-of-eight
    @Test
    void lastSeatGoesToOneOfEight() {
        String check = "    public static List<Precondition> check(";
        String guard = "        return List.of(BoundaryGuard.guard(position, clauses));";
        Edit hook = new Edit("support/Boundaries.java", check, "    public static volatile Runnable beforeAppend = () -> {};\n\n" + check);
        Edit held = new Edit("support/Boundaries.java", guard, "        beforeAppend.run();\n" + guard);
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.fresh(GeneratedApp.patched("courses", postgres, hook, held), "[1, [], 2, true]", READY + """
                    String course = opened("seats", 1);
                    AtomicInteger reads = new AtomicInteger();
                    CyclicBarrier all = new CyclicBarrier(8);
                    AtomicBoolean together = new AtomicBoolean();
                    Boundaries.beforeAppend = () -> {
                        if (reads.incrementAndGet() <= 8) {
                            try {
                                all.await(20, TimeUnit.SECONDS);
                                together.set(true);
                            } catch (Exception late) {
                                throw new IllegalStateException(late);
                            }
                        }
                    };
                    List<Object> codes = new ArrayList<>(together(8, n -> () -> n % 2 == 1 ? book(course, "s" + n, 10) : guest(course, "s" + n)).stream().map(Courses::code).toList());
                    long won = codes.stream().filter(one -> one.equals(200)).count();
                    codes.removeIf(one -> one.equals(200) || one.toString().startsWith("409 INVARIANT_VIOLATION") || one.equals("409 CONCURRENT_WRITE"));
                    return List.of(won, codes, types().size(), together.get());""", "Courses");
        }
    }

    // blueprint-test: R9-6.each-free-standing-event-inserts-its-row
    @Test
    void eachFreeStandingEventInsertsItsRow() {
        courses("[['s1', true], ['s2', true]]", """
                var bookings = definition(app.courses.read.enrolment.bookings.BookingsProjector.class);
                run(bookings);
                String course = opened();
                Map<Object, Object> ids = new HashMap<>();
                ids.put("s1", guest(course, "s1").body().get("id"));
                ids.put("s2", book(course, "s2", 10).body().get("id"));
                settled(bookings);
                List<List<Object>> out = new ArrayList<>();
                rows("/enrolment/list-bookings").forEach(row -> out.add(List.of(row.get("student"), row.get("booking").equals(ids.get(row.get("student"))))));
                out.sort(Comparator.comparing(each -> (String) each.get(0)));
                return out;""");
    }

    // ---- open values ----------------------------------------------------------------------------------------

    private static final String OPEN = """
            [{}, {"a": {"b": {"c": [1, [2, [3]], {"d": null}]}}, "e": [], "f": ""},
             {"whole": [0, -5, 2147483648, 9007199254740991], "decimal": [1.5, 0.1, 1e-7, 12345.678901]},
             {"a.b": 1, "c": {"d.e": {"f": 2}}, ".": 3, "": 4, "x$y": 5},
             {"_id": 1, "_position": 5, "revision": "x", "snake_case": 1, "camelCase": 2, "n": {"_id": 2}},
             {"text": "$title", "list": ["$$ROOT"], "date": "2020-01-01T00:00:00Z", "ü\\n": "😀"},
             {"10": "a", "2": "b", "constructor": 1, "toString": 2, "length": 3}]""";

    // blueprint-test: R9-12.open-value-travels-unchanged
    @Test
    void openValueTravelsUnchanged() {
        List<?> open = Family.JSON.readValue(OPEN, List.class);
        String expected = Family.JSON.writeValueAsString(open.stream().map(value -> List.of(value, value, value, value)).toList());
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Map<String, String> env = stores.env();
                env.put("DEV_CONSOLE", "true");
                Drivers.answers(GeneratedApp.of("courses", postgres), env, Map.of("open", open), expected, READY + LISTS + """
                        run(courses);
                        class Row {
                            static Object of(Object id) throws Exception {
                                return rows("/enrolment/list-courses?pageSize=200").stream().filter(row -> id.equals(row.get("id"))).findFirst().orElseThrow().get("details");
                            }
                        }
                        List<Object> seen = new ArrayList<>();
                        for (Object details : (List<?>) input.get("open")) {
                            String id = opened("details", details);
                            settled(courses);
                            List<Object> one = new ArrayList<>();
                            one.add(Row.of(id));
                            String other = opened("details", map("old", map("left", 1)));
                            post("/enrolment/change-details", map("id", other, "details", details));
                            settled(courses);
                            one.add(Row.of(other));
                            for (Object each : (List<?>) get("/_dev/events").body().get("list")) {
                                Map<?, ?> event = (Map<?, ?>) each;
                                Object stored = ((Map<?, ?>) event.get("payload")).get("details");
                                if (List.of(id, other).contains(event.get("aggregate_id")) && !((Map<?, ?>) stored).containsKey("old")) {
                                    one.add(stored);
                                }
                            }
                            seen.add(one);
                        }
                        return seen;""", "Courses");
            }
        }
    }

    // blueprint-test: R9-12.open-value-that-cannot-be-kept-is-refused
    @Test
    void openValueThatCannotBeKeptIsRefused() {
        courses("[['400 INVALID_INPUT [[data, details]]'], 1]", """
                String id = opened();
                Set<Object> seen = new TreeSet<>();
                for (String details : List.of("{'$set':{'a':1}}", "{'a':[{'$ref':'x'}]}", "{'a':{'__proto__':{'b':1}}}", "{'_bsontype':'ObjectId'}", "{'n':9007199254740993}", "{'n':[1e300]}")) {
                    for (String[] each : new String[][] {{"open-course", "'title':'T','seats':5,'minimum':1"}, {"change-details", "'id':'" + id + "'"}}) {
                        Answered answer = post("/enrolment/" + each[0], ("{" + each[1] + ",'details':" + details + "}").replace('\\'', '"'));
                        Object issues = answer.body().get("details") instanceof Map<?, ?> told ? told.get("issues") : null;
                        seen.add(code(answer) + " " + (issues instanceof List<?> list ? list.stream().map(issue -> ((Map<?, ?>) issue).get("path")).toList() : ""));
                    }
                }
                return List.of(seen, types().size());""");
    }

    // blueprint-test: R9-12.stored-open-value-is-not-refused
    @Test
    void storedOpenValueIsNotRefused() {
        courses("[['running', 0], [['old', {'$kind': 'x'}]], 200]", LISTS + """
                append("/course/old", OPENED, map("id", "old", "title", "Old", "seats", 5, "minimum", 1, "status", "open", "details", map("$kind", "x")));
                run(courses);
                settled(courses);
                return List.of(state(courses), rows("/enrolment/list-courses").stream().map(row -> List.of(row.get("id"), row.get("details"))).toList(),
                        send("change-minimum", "id", "old", "minimum", 2));""");
    }

    // ---- where an event field comes from --------------------------------------------------------------------

    // blueprint-test: R9-15.event-default-stands-in
    @Test
    void eventDefaultStandsIn() {
        courses("[200, 200, [0, 7]]", """
                String course = opened();
                return List.of(guest(course, "s1").status(), guest(course, "s2", "price", 7).status(), each("courses.enrolment.guest-booked", "price"));""");
    }

    // blueprint-test: R9-15.event-takes-a-field-of-the-state
    @Test
    void eventTakesAFieldOfTheState() {
        courses("[{'status': 'closed', 'title': 'Yoga'}]", """
                String id = opened();
                post("/enrolment/close-course", map("id", id, "minimum", 1));
                return events("courses.course.course-closed").stream().map(event -> {
                    Map<String, Object> data = new HashMap<>(event.payload());
                    data.remove("id");
                    return data;
                }).toList();""", model("    status: { type: string, default: closed }\n  required: [id, status]",
                "    status: { type: string, default: closed }\n    title: { type: string }\n    details: { type: object }\n  required: [id, status, title]"));
    }
}
