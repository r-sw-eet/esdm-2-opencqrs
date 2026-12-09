package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.CoursesTest.BILLS;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.CoursesTest.courses;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.CoursesTest.model;

import io.github.rsweet.esdm2opencqrs.adapter.opencqrs.GeneratedApp.Edit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** What a generated app refuses, lets through and stores, on real stores. */
class RulesTest {

    static final Edit DELETE = model("esdm-extensions.io/lifecycle: mutate", "esdm-extensions.io/lifecycle: delete");

    private static final String OPEN_DETAILS = "    details: { type: object, description: 'Open: whatever the school writes down, kept as it is.' }\n  required: [id, title, seats, minimum]\ninvariants:\n";
    private static final String MINIMUM = "    id: { type: string }\n    minimum: { type: integer }\n";
    private static final String NOTED = MINIMUM + "    note: { type: string }\n";

    // blueprint-test: R10-1.unset-state-field-is-null
    @Test
    void unsetStateFieldIsNull() {
        courses("[200, 200, 200, '409 GUARD_VIOLATION']", """
                Answered opened = open();
                Object id = opened.body().get("id");
                return List.of(code(opened), send("change-minimum", "id", id, "minimum", 2), send("change-minimum", "id", id, "minimum", 3, "note", "x"),
                        send("change-minimum", "id", id, "minimum", 4));""",
                model(OPEN_DETAILS, OPEN_DETAILS.replace("  required", "    note: { type: string }\n    rooms: { type: integer, default: 3 }\n  required")
                        + "  - { name: no-empty-note, rule: 'note = null or note != \"\"' }\n  - { name: rooms-by-default, rule: rooms = 3 }\n"),
                model(MINIMUM + "  required: [id, minimum]\n---", NOTED + "  required: [id, minimum]\n---"),
                model(MINIMUM + "  required: [id, minimum]\npublishes: [minimum-changed]\n", NOTED + "  required: [id, minimum]\npublishes: [minimum-changed]\n"),
                new Edit("model/course.statemachine.yaml", "{ command: change-minimum, from: [open] }", "{ command: change-minimum, from: [open], when: \"note = null\" }"));
    }

    private static final String OLD = "append(\"/course/old\", OPENED, map(\"id\", \"old\", \"title\", \"Old\", \"seats\", SEATS, \"minimum\", MINIMUM, \"status\", \"open\"));\n";

    private static String old(int seats, int minimum) {
        return OLD.replace("SEATS", "" + seats).replace("MINIMUM", "" + minimum);
    }

    // blueprint-test: R10-2.delete-is-not-judged-by-its-aggregate
    @Test
    void deleteIsNotJudgedByItsAggregate() {
        courses("['409 INVARIANT_VIOLATION a-course-has-seats', 200, 3]", old(0, 5)
                + "return List.of(send(\"change-minimum\", \"id\", \"old\", \"minimum\", 0), send(\"close-course\", \"id\", \"old\", \"minimum\", 7), events().size());", DELETE);
    }

    private static String consulted(String event) {
        return "  - boundedContext: enrolment\n    aggregate: course\n    event: " + event + "\n    criteria: event.id = course\n";
    }

    // blueprint-test: R10-2.boundary-judges-a-delete
    @Test
    void boundaryJudgesADelete() {
        String booked = "  - boundedContext: enrolment\n    event: seat-booked\n";
        courses("['409 INVARIANT_VIOLATION nobody-is-left-behind', 200, 200]", """
                String id = opened();
                book(id, "s1", 10);
                return List.of(send("close-course", "id", id, "minimum", 1), send("release-seat", "course", id, "student", "s1"), send("close-course", "id", id, "minimum", 1));""",
                DELETE, model("  - name: no-more-students-than-seats\n", """
                          - name: nobody-is-left-behind
                            rule: >-
                              count(events[type = "course-closed"]) = 0 or
                              count(events[type in ["seat-booked", "guest-booked"]]) = count(events[type = "seat-released"])
                          - name: no-more-students-than-seats
                        """), model("consults:\n" + consulted("course-opened") + booked, "consults:\n" + consulted("course-closed") + consulted("course-opened") + booked));
    }

    // blueprint-test: R10-2.allowed-command-repairs-a-boundary
    @Test
    void allowedCommandRepairsABoundary() {
        courses("[200, '409 INVARIANT_VIOLATION no-more-students-than-seats', '409 INVARIANT_VIOLATION only-a-booked-seat-is-released', 200, 200]", """
                String course = opened("seats", 1);
                for (String student : List.of("s1", "s2", "s3")) {
                    booked(course, student);
                }
                return List.of(send("release-seat", "course", course, "student", "s1"), code(book(course, "s4", 10)), send("release-seat", "course", course, "student", "s9"),
                        send("release-seat", "course", course, "student", "s2"), send("release-seat", "course", course, "student", "s3"));""");
    }

    // blueprint-test: R10-2.allowed-command-repairs-an-aggregate
    @Test
    void allowedCommandRepairsAnAggregate() {
        courses("[200, 200, '409 INVARIANT_VIOLATION the-minimum-fits-the-seats', 200]", old(5, 9) + """
                List<Object> out = new ArrayList<>();
                for (int minimum : List.of(8, 3, 6, 5)) {
                    out.add(send("change-minimum", "id", "old", "minimum", minimum));
                }
                return out;""", model("kind: command\nname: change-minimum\n",
                "kind: command\nname: change-minimum\nmetadata: { annotations: { esdm-extensions.io/allowed-while-broken: the-minimum-fits-the-seats } }\n"));
    }

    // ---- the door -------------------------------------------------------------------------------------------

    private static final String RAISE = "name: raise-invoice\nscope: { domain: courses, boundedContext: office, aggregate: invoice }\ndata:\n  type: object\n  properties:\n    course: { type: string }\n";

    // blueprint-test: R10-3.values-are-checked-at-the-door
    @Test
    void valuesAreCheckedAtTheDoor() {
        courses("[['200 ', '400 data.price', '200 ', '400 data.student', '400 data.lines.1.text'], 400, ['running', 0], [['s', 5], ['😀😀😀', 5], ['student', 10]]]", BILLS + """
                List<Object> seen = new ArrayList<>();
                for (Map<String, Object> more : List.of(map(), map("price", 6), map("student", "😀😀😀"), map("student", "😀😀😀😀"), map("lines", List.of(map("text", "a"), map("text", "c"))))) {
                    Map<String, Object> data = map("course", "c", "student", "s", "price", 5);
                    data.putAll(more);
                    Answered answer = post("/office/raise-invoice", data);
                    String paths = answer.body().get("details") instanceof Map<?, ?> details ? ((List<?>) details.get("issues")).stream().map(issue ->
                            String.join(".", ((List<?>) ((Map<?, ?>) issue).get("path")).stream().map(String::valueOf).toList())).reduce("", (a, b) -> a + b) : "";
                    seen.add(answer.status() + " " + paths);
                }
                int title = open("title", "").status();
                String course = opened();
                run(policy);
                book(course, "student", 10);
                settled(policy);
                return List.of(seen, title, state(policy), events(RAISED).stream().map(event -> List.of(event.payload().get("student"), event.payload().get("price"))).toList());""",
                model(RAISE + "    student: { type: string }\n    price: { type: number }\n", RAISE + """
                            student: { type: string, maxLength: 3 }
                            price: { type: number, maximum: 5 }
                            lines: { type: array, items: { type: object, properties: { text: { type: string, enum: [a, b] } } } }
                        """));
    }

    // blueprint-test: R10-3.webhook-values-are-checked
    @Test
    void webhookValuesAreChecked() {
        String amount = "    amount: { type: integer }\n  required: [id, amount]\npublishes";
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("external-systems", postgres, new Edit("model/storefront.esdm.yaml", amount, amount.replace("integer", "integer, minimum: 1")));
            try (Stores stores = Stores.fresh(postgres)) {
                Map<String, String> env = stores.env();
                env.put("PSP_WEBHOOK_SECRET", "s3");
                String low = "{\"paymentId\":\"p1\",\"amount\":0}";
                String fits = "{\"paymentId\":\"p1\",\"amount\":1}";
                Drivers.answers(app, env, Map.of("low", low, "fits", fits, "lowSigned", CommandTest.signature("s3", low), "fitsSigned", CommandTest.signature("s3", fits)),
                        "[400, 'INVALID_INPUT', 200, [1]]", CoursesTest.READY + """
                        External.variables = env::get;
                        Answered low = post("/hooks/psp/payment-settled", input.get("low"), "X-Signature", (String) input.get("lowSigned"));
                        Answered fits = post("/hooks/psp/payment-settled", input.get("fits"), "X-Signature", (String) input.get("fitsSigned"));
                        return List.of(low.status(), low.code(), fits.status(), each("storefront.payment.settled", "amount"));""", "Courses");
            }
        }
    }

    // blueprint-test: R10-9.stored-open-value-passes-a-policy
    @Test
    void storedOpenValuePassesAPolicy() {
        String event = "  required: [id, course, student, price]\n---\napiVersion: schema.esdm.io/core/v1\nkind: command\nname: raise-invoice\n";
        courses("[['running', 0], [{'$kind': 'x', 'n': 2}]]", BILLS + """
                booked("c1", "s1", "details", map("$kind", "x", "n", 2));
                run(policy);
                settled(policy);
                return List.of(state(policy), each(RAISED, "details"));""",
                model("  required: [booking, course, student, price, channel]\n", "    details: { type: object }\n  required: [booking, course, student, price, channel]\n"),
                model("  required: [course, student, price]\npublishes: [invoice-raised]\n", "    details: { type: object }\n  required: [course, student, price]\npublishes: [invoice-raised]\n"),
                model(event, "    details: { type: object }\n" + event));
    }

    private static final String STARTS = "    starts: { type: string, format: date-time }\n    breaks: { type: array, items: { type: string, format: date-time } }\n";

    // blueprint-test: R10-10.date-time-is-stored-in-utc
    @Test
    void dateTimeIsStoredInUtc() {
        courses("[[200, '400 INVALID_INPUT', '400 INVALID_INPUT'], ['2025-12-31T22:30:00.000Z'], [['2026-06-01T12:00:00.123Z']]]", """
                return List.of(List.of(code(open("starts", "2026-01-01T00:30:00+02:00", "breaks", List.of("2026-06-01T12:00:00.1239Z"))),
                        code(open("starts", "2026-01-01T00:30:00", "breaks", List.of())), code(open("starts", "2026-02-30T00:30:00Z", "breaks", List.of()))),
                        each(OPENED, "starts"), each(OPENED, "breaks"));""",
                model("    minimum: { type: integer, default: 0 }\n", "    minimum: { type: integer, default: 0 }\n" + STARTS),
                model("    status: { type: string, default: open }\n", "    status: { type: string, default: open }\n" + STARTS));
    }

    // blueprint-test: R11-34.id-has-a-maximum
    @Test
    void idHasAMaximum() {
        Drivers.fresh("external-systems", """
                [200, [400, 'The id may have at most 200 characters', {'errorCode': 'INVALID_ID'}],
                 [400, 'The id may only hold ASCII letters, digits, underscore and hyphen', {'errorCode': 'INVALID_ID'}], [200, 300]]""", CoursesTest.READY + """
                class Listed {
                    static Map<String, Object> data(String id) {
                        return map("id", id, "name", "Firma", "email", "a@example.org");
                    }

                    static Answered as(String id) throws Exception {
                        return post("/listing/list-company", data(id));
                    }
                }
                List<Object> out = new ArrayList<>(List.of(Listed.as("b".repeat(200)).status(), told(Listed.as("a".repeat(201))), told(Listed.as("/".repeat(201)))));
                // A reaction passes on an id from before the limit.
                bean(app.externalsystems.write.listing.company.CompanyCommands.class).runListCompany(Listed.data("c".repeat(300)), Write.caused("c"));
                out.add(events().stream().map(event -> ((String) event.payload().get("id")).length()).toList());
                return out;""", "Courses");
    }

    // blueprint-test: R11-34.longer-id-of-before-still-works
    @Test
    void longerIdOfBeforeStillWorks() {
        Drivers.fresh("library", "[200, ['fine-charged', 'fine-paid'], [306, 306]]", CoursesTest.READY + """
                String id = "o".repeat(300);
                append("/fine/" + id, "library.fine.fine-charged", map("id", id, "loanId", "l1", "readerId", "r1", "amount", 200, "status", "outstanding"));
                int status = post("/fines/pay-fine", map("id", id, "paidOn", "2026-01-01")).status();
                return List.of(status, types(), events().stream().map(event -> event.subject().length()).toList());""", "Courses");
    }

    // ---- reactions ------------------------------------------------------------------------------------------

    private static String opens(String name, String fields) {
        return """
                ---
                apiVersion: schema.esdm.io/core/v1
                kind: aggregate
                name: NAME
                scope: { domain: lab, boundedContext: desk }
                identifiedBy: { source: state, field: NAME }
                state: { type: object, properties: { FIELDS }, required: [NAME] }
                ---
                apiVersion: schema.esdm.io/core/v1
                kind: event
                name: NAME-opened
                scope: { domain: lab, boundedContext: desk, aggregate: NAME }
                data: { type: object, properties: { FIELDS }, required: [NAME] }
                ---
                apiVersion: schema.esdm.io/core/v1
                kind: command
                name: open-NAME
                metadata: { annotations: { esdm-extensions.io/lifecycle: create } }
                scope: { domain: lab, boundedContext: desk, aggregate: NAME }
                data: { type: object, properties: { FIELDS }, required: [NAME] }
                publishes: [NAME-opened]
                """.replace("NAME", name).replace("FIELDS", fields);
    }

    // blueprint-test: R10-4.taken-subject-is-final-for-a-policy
    @Test
    void takenSubjectIsFinalForAPolicy() {
        CoursesTest.lab(CoursesTest.LAB + opens("left", "left: { type: string }, right: { type: string }") + opens("right", "right: { type: string }") + """
                ---
                apiVersion: schema.esdm.io/core/v1
                kind: policy
                name: open-the-right
                scope: { domain: lab }
                deliveryGuarantee: at-most-once
                handles: [{ boundedContext: desk, aggregate: left, event: left-opened }]
                emits: [{ boundedContext: desk, aggregate: right, command: open-right }]
                """, "[0, 1, ['running', 0], ['r1', 'r3']]", """
                var policy = definition(app.lab.policies.OpenTheRightPolicy.class);
                List<String> lines = logged(null);
                Callable<Long> warned = () -> lines.stream().filter(line -> line.startsWith("WARN") && line.contains("open-right")).count();
                append("/left/l1", "lab.left.left-opened", map("left", "l1", "right", "r1"));
                run(policy);
                settled(policy);
                deliver(policy, store().load("/left/l1").getFirst());
                long own = warned.call();
                append("/left/l2", "lab.left.left-opened", map("left", "l2", "right", "r1"));
                append("/left/l3", "lab.left.left-opened", map("left", "l3", "right", "r3"));
                settled(policy);
                return List.of(own, warned.call(), state(policy), each("lab.right.right-opened", "right"));""");
    }

    // blueprint-test: R10-7.refused-command-before-a-failing-one
    @Test
    void refusedCommandBeforeAFailingOne() {
        courses("[['running', 0], 0, 1, -1]", CoursesTest.FAILS_TWICE + """
                String course = opened();
                run(policy);
                book(course, "s1", 500);
                settled(policy);
                return List.of(state(policy), events(RAISED).size(), events(WRITTEN).size(), failures.get());""", CoursesTest.CHEAP);
    }

    // ---- boundaries -----------------------------------------------------------------------------------------

    // blueprint-test: R10-11.twenty-bookings-on-twenty-seats
    @Test
    void twentyBookingsOnTwentySeats() {
        courses("[[200], 20, '409 INVARIANT_VIOLATION no-more-students-than-seats']", """
                String course = opened("seats", 20);
                Set<Object> codes = new LinkedHashSet<>(together(20, n -> () -> book(course, "s" + n, 10)).stream().map(Courses::code).toList());
                return List.of(codes, events(BOOKED).size(), code(book(course, "late", 10)));""");
    }

    // blueprint-test: R10-12.one-read-for-all-boundaries
    @Test
    void oneReadForAllBoundaries() {
        String head = "    public Long head() {\n";
        String query = "    public List<Subscription.Event> query(List<Clause> clauses) {\n";
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.patched("courses", postgres,
                    new Edit("support/Store.java", head, "    public static final List<String> READS = new java.util.concurrent.CopyOnWriteArrayList<>();\n\n" + head + "        READS.add(\"head\");\n"),
                    new Edit("support/Store.java", query, query + "        READS.add(\"query\");\n"));
            Drivers.fresh(app, "[200, ['head', 'query']]", CoursesTest.READY + """
                    String course = opened();
                    Store.READS.clear();
                    return List.of(code(book(course, "s1", 10)), List.copyOf(Store.READS));""", "Courses");
        }
    }

    // blueprint-test: R10-15.every-character-of-a-key-is-data
    @Test
    void everyCharacterOfAKeyIsData() {
        List<String> keys = List.of("a\" || true || \"@x", "a\\@x", "a\\\"@x", "a\\\\\"@x", "a'@x", "a\n@x", "a\r@x", "a\t@x", "a\u0001@x", "a\b\f@x", "a\\n@x", "a\\u0041@x", "aA@x",
                "a${x}%_@x", "ü@x", "ü@x", "😀@x", "a @x");
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Drivers.answers(GeneratedApp.of("users", postgres), stores.env(), Map.of("keys", keys), "[['200 409 INVARIANT_VIOLATION at-most-one-user'], true]", CoursesTest.READY + """
                        class Register {
                            static Object as(String email) throws Exception {
                                return code(post("/identity/register-user", map("email", email, "name", "N")));
                            }
                        }
                        Register.as("first@x");
                        Set<Object> seen = new TreeSet<>();
                        for (Object email : (List<?>) input.get("keys")) {
                            seen.add(Register.as((String) email) + " " + Register.as((String) email));
                        }
                        return List.of(seen, each("accounts.user.registered", "email").subList(1, 1 + ((List<?>) input.get("keys")).size()).equals(input.get("keys")));""", "Courses");
            }
        }
    }
}
