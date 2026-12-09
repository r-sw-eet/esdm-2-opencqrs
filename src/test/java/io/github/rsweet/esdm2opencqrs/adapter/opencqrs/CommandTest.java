package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The command side of generated apps over HTTP: what is refused before the store, and what a race does. */
class CommandTest {

    private static final String ASKED = """
            web();
            positions();
            class Asked {
                static Object of(String path, Object body, String... headers) throws Exception {
                    Answered answer = post(path, body, headers);
                    return List.of(answer.status(), answer.code() == null ? "" : answer.code());
                }

                static Object paths(Answered answer) {
                    return ((List<?>) ((Map<?, ?>) answer.body().get("details")).get("issues")).stream().map(issue -> ((Map<?, ?>) issue).get("path")).toList();
                }

                static int stored() {
                    return store().recent(1_000).size();
                }
            }
            """;

    private static final String LIST_COMPANY = "    email: { type: string }\n  required: [id, name, email]\npublishes: [listed]\nmetadata:";

    private static final String COMPANY = """
            Map<String, Object> company = map("id", "c-1", "name", "Firma", "email", "f@example.org");
            java.util.function.Function<Object, Map<String, Object>> withId = id -> {
                Map<String, Object> out = new LinkedHashMap<>(company);
                out.put("id", id);
                return out;
            };
            """;

    private static void companies(String expected, String body) {
        Drivers.fresh("external-systems", expected, ASKED + COMPANY + body);
    }

    // ---- ids ------------------------------------------------------------------------------------------------

    // blueprint-test: R3-1.unsafe-create-id-never-reaches-the-store
    @Test
    void unsafeCreateIdNeverReachesTheStore() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                AtomicInteger calls = new AtomicInteger();
                AutoCloseable wire;
                Map<String, String> env = stores.env();
                if (postgres) {
                    BrokenWire store = BrokenWire.relay(env.get("POSTGRES_URL"));
                    store.everything = calls::incrementAndGet;
                    env.put("POSTGRES_URL", env.get("POSTGRES_URL").replaceAll(":\\d+/", ":" + store.port() + "/"));
                    wire = store;
                } else {
                    StandIn store = StandIn.before(env.get("ESDB_URL"));
                    store.first = request -> calls.incrementAndGet();
                    env.put("ESDB_URL", store.url());
                    wire = store;
                }
                try (wire) {
                    Drivers.answers(GeneratedApp.of("external-systems", postgres), env, Map.of("calls", calls),
                            "[[[400, 'INVALID_ID'], [400, 'INVALID_ID'], [400, 'INVALID_ID'], [400, 'INVALID_ID']], 0, 200, 'A-b_9', true]", ASKED + COMPANY + """
                                    AtomicInteger calls = (AtomicInteger) input.get("calls");
                                    int before = calls.get();
                                    List<Object> refused = new ArrayList<>();
                                    for (String id : List.of("a.1", "a~1", "..", "a:1")) {
                                        refused.add(Asked.of("/listing/list-company", withId.apply(id)));
                                    }
                                    int asked = calls.get() - before;
                                    Answered last = post("/listing/list-company", withId.apply("A-b_9"));
                                    return List.of(refused, asked, last.status(), last.body().get("id"), calls.get() > before);""");
                } catch (RuntimeException | Error failed) {
                    throw failed;
                } catch (Exception failed) {
                    throw new IllegalStateException(failed);
                }
            }
        }
    }

    // blueprint-test: R3-1.unsafe-mutate-id-is-an-unknown-subject
    @Test
    void unsafeMutateIdIsAnUnknownSubject() {
        Drivers.fresh("orders", "[[409, 'ILLEGAL_TRANSITION'], 0]", ASKED + """
                return List.of(Asked.of("/orders/pay-order", map("id", "a.1", "paidAmount", 5)), Asked.stored());""");
    }

    // blueprint-test: R3-1.other-store-errors-stay-errors
    @Test
    void otherStoreErrorsStayErrors() {
        try (Stores stores = Stores.fresh(false); StandIn store = StandIn.before(stores.env().get("ESDB_URL"))) {
            java.util.Deque<StandIn.Reply> script = new java.util.ArrayDeque<>(
                    List.of(StandIn.Reply.of(400, "invalid event type"), StandIn.Reply.of(500, "broken"), StandIn.Reply.closed()));
            boolean[] armed = {false};
            store.instead = request -> armed[0] && request.path().equals("/api/v2/data/read-events") ? script.removeFirst() : null;
            Map<String, String> env = stores.env();
            env.put("ESDB_URL", store.url());
            Drivers.answers(GeneratedApp.of("orders", false), env, Map.of("arm", (Runnable) () -> armed[0] = true),
                    "[[500, 'INTERNAL_SERVER_ERROR'], [503, 'STORE_UNAVAILABLE'], [503, 'STORE_UNAVAILABLE']]", ASKED + """
                            ((Runnable) input.get("arm")).run();
                            List<Object> out = new ArrayList<>();
                            for (int n = 0; n < 3; n++) {
                                out.add(Asked.of("/orders/pay-order", map("id", "x1", "paidAmount", 5)));
                            }
                            return out;""");
            assertThat(script).isEmpty();
        }
    }

    // blueprint-test: R4-2.wrong-typed-id-on-a-create-is-invalid-id
    @Test
    void wrongTypedIdOnACreateIsInvalidId() {
        companies("[[[400, 'INVALID_ID'], [400, 'INVALID_ID'], [400, 'INVALID_ID'], [400, 'INVALID_ID']], 0]", """
                List<Object> out = new ArrayList<>();
                for (Object id : Arrays.asList(7, true, map("x", 1), null)) {
                    out.add(Asked.of("/listing/list-company", withId.apply(id)));
                }
                return List.of(out, Asked.stored());""");
    }

    // blueprint-test: R4-2.absent-required-id-names-its-field
    @Test
    void absentRequiredIdNamesItsField() {
        companies("[400, 'INVALID_INPUT', [['data', 'id']], 0]", """
                Answered answer = post("/listing/list-company", map("name", "Firma", "email", "f@example.org"));
                return List.of(answer.status(), answer.code(), Asked.paths(answer), Asked.stored());""");
    }

    // blueprint-test: R4-2.absent-optional-id-is-minted
    @Test
    void absentOptionalIdIsMinted() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("external-systems", postgres, new GeneratedApp.Edit("model/storefront.esdm.yaml",
                    LIST_COMPANY, LIST_COMPANY.replace("required: [id, name, email]", "required: [name, email]")));
            Drivers.fresh(app, "[200, true, [400, 'INVALID_ID'], 1]", ASKED + """
                    Answered minted = post("/listing/list-company", map("name", "Firma", "email", "f@example.org"));
                    return List.of(minted.status(), String.valueOf(minted.body().get("id")).matches("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"),
                            Asked.of("/listing/list-company", map("id", null, "name", "Firma", "email", "f@example.org")), Asked.stored());""");
        }
    }

    // blueprint-test: R4-2.wrong-typed-id-on-a-mutate-is-an-unknown-subject
    @Test
    void wrongTypedIdOnAMutateIsAnUnknownSubject() {
        Drivers.fresh("orders", "[[409, 'ILLEGAL_TRANSITION'], [409, 'ILLEGAL_TRANSITION'], [400, 'INVALID_INPUT'], [409, 'ILLEGAL_TRANSITION']]", ASKED + """
                return List.of(Asked.of("/orders/pay-order", map("id", 7, "paidAmount", 5)), Asked.of("/orders/pay-order", map("id", null, "paidAmount", 5)),
                        Asked.of("/orders/pay-order", map("paidAmount", 5)), Asked.of("/orders/pay-order", map("id", "gone-1", "paidAmount", 5)));""");
    }

    // blueprint-test: R4-3.invalid-id-message-names-the-alphabet
    @Test
    void invalidIdMessageNamesTheAlphabet() {
        companies("[400, 'The id may only hold ASCII letters, digits, underscore and hyphen']", """
                Answered answer = post("/listing/list-company", withId.apply("a.1"));
                return List.of(answer.status(), answer.body().get("message"));""");
    }

    // blueprint-test: R3-8.minted-ids-are-uuidv7
    @Test
    void mintedIdsAreUuidv7() {
        Drivers.fresh("directory", "[true, true, true]", ASKED + """
                List<String> ids = new ArrayList<>();
                for (String slug : List.of("a", "b")) {
                    ids.add(String.valueOf(post("/listing/list-company", map("slug", slug, "name", "Firma", "district", "ML", "branchCodes", List.of("25"),
                            "listedOn", "2026-01-01")).body().get("id")));
                    until(6, () -> false);
                }
                String v7 = "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
                return List.of(ids.get(0).matches(v7), ids.get(1).matches(v7), ids.get(0).compareTo(ids.get(1)) < 0);""");
    }

    // ---- bodies ---------------------------------------------------------------------------------------------

    // blueprint-test: R4-5.empty-or-non-json-body-is-invalid-body
    @Test
    void emptyOrNonJsonBodyIsInvalidBody() {
        companies("[[400, 'INVALID_INPUT', 'INVALID_BODY', false], [400, 'INVALID_INPUT', 'INVALID_BODY', false], 0]", """
                List<Object> out = new ArrayList<>();
                for (String body : List.of("", "firm(")) {
                    Answered answer = post("/listing/list-company", body);
                    out.add(List.of(answer.status(), answer.body().get("error"), answer.code(), ((Map<?, ?>) answer.body().get("details")).containsKey("issues")));
                }
                out.add(Asked.stored());
                return out;""");
    }

    // blueprint-test: R4-5.field-issues-name-their-path
    @Test
    void fieldIssuesNameTheirPath() {
        companies("[[400, 'INVALID_INPUT', 'INVALID_INPUT', [['data', 'name']]],"
                + " [400, 'INVALID_INPUT', 'INVALID_INPUT', [['data', 'id'], ['data', 'name'], ['data', 'email']]],"
                + " [400, 'INVALID_INPUT', 'INVALID_INPUT', [['data', 'name']]], 0]", """
                List<Object> out = new ArrayList<>();
                for (Object body : List.of(map("id", "m-1", "email", "f@example.org"), map(), map("id", "w-1", "name", 7, "email", "f@example.org"))) {
                    Answered answer = post("/listing/list-company", body);
                    out.add(List.of(answer.status(), answer.body().get("error"), answer.code(), Asked.paths(answer)));
                }
                out.add(Asked.stored());
                return out;""");
    }

    // blueprint-test: R7-4.nul-in-a-text-is-refused-before-the-store
    @Test
    void nulInATextIsRefusedBeforeTheStore() {
        companies("[[400, 'INVALID_INPUT', 'INVALID_INPUT'], [400, 'INVALID_INPUT', 'INVALID_INPUT'], 0]", """
                List<Object> out = new ArrayList<>();
                for (Map<String, Object> change : List.of(map("name", "Fi\\0rma"), map("branchCodes", List.of("25", "2\\0")))) {
                    Map<String, Object> body = new LinkedHashMap<>(company);
                    body.putAll(change);
                    Answered answer = post("/listing/list-company", body);
                    out.add(List.of(answer.status(), answer.body().get("error"), answer.code()));
                }
                out.add(Asked.stored());
                return out;""");
    }

    // blueprint-test: R8-8.deep-body-is-invalid-input
    @Test
    void deepBodyIsInvalidInput() {
        companies("[2, [400, 'INVALID_INPUT'], [400, 'INVALID_INPUT'], [400, 'INVALID_INPUT'], [400, 'INVALID_INPUT'], 1]", """
                java.util.function.IntFunction<String> lists = depth -> "[".repeat(depth) + "]".repeat(depth);
                String body = "{\\"id\\": %s, \\"name\\": \\"Firma\\", \\"email\\": \\"f@example.org\\", \\"extra\\": %s}";
                return List.of(post("/listing/list-company", body.formatted("\\"d-1\\"", lists.apply(99))).status() / 100,
                        Asked.of("/listing/list-company", body.formatted("\\"d-2\\"", lists.apply(100))),
                        Asked.of("/listing/list-company", body.formatted("\\"d-3\\"", lists.apply(49_999))),
                        Asked.of("/listing/list-company", body.formatted(lists.apply(49_999), "1")),
                        Asked.of("/listing/list-company", lists.apply(50_000)), Asked.stored());""");
    }

    // blueprint-test: S2-errors.unexpected-error-is-the-fixed-500
    @Test
    void unexpectedErrorIsTheFixed500() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.patched("external-systems", postgres, new GeneratedApp.Edit("write/listing/company/CompanyCommands.java",
                    "ListCompanyCommand command = ListCompanyCommand.of(data, meta);",
                    "ListCompanyCommand command = ListCompanyCommand.of(data, meta);\n            if (command.id().equals(\"boom\")) throw new IllegalStateException(\"secret-text\");"));
            Drivers.fresh(app, "[500, {'error': 'INTERNAL_SERVER_ERROR', 'message': 'Internal server error', 'details': {'errorCode': 'INTERNAL_SERVER_ERROR'}}, 1]",
                    ASKED + COMPANY + """
                    List<String> lines = logged(null);
                    Answered answer = post("/listing/list-company", withId.apply("boom"));
                    return List.of(answer.status(), answer.body(), lines.stream().filter(line -> line.startsWith("ERROR") && line.contains("CRITICAL") && line.contains("secret-text")).count());""");
        }
    }

    // blueprint-test: S3-write.event-that-breaks-its-schema-is-not-stored
    @Test
    void eventThatBreaksItsSchemaIsNotStored() {
        Drivers.fresh("directory", "[['INVALID_INPUT', 'SCHEMA_MISMATCH', true], 400, 0]", ASKED + """
                Map<String, Object> company = map("slug", "a", "name", "Firma", "district", "ML", "branchCodes", Arrays.asList("CT-1", 7), "listedOn", "2026-01-01");
                Object inside = "stored";
                try {
                    Object event = bean(app.directory.read.listing.companies.CompaniesProjector.class).types().get("directory.company.listed")
                            .getDeclaredConstructors()[0].newInstance("c1", "a", "Firma", "ML", company.get("branchCodes"), "2026-01-01");
                    bean(com.opencqrs.framework.persistence.EventRepository.class)
                            .publish(List.of(new com.opencqrs.framework.persistence.CapturedEvent("/company/c1", event)), List.of());
                } catch (EventSchemas.Mismatch broken) {
                    ApiError body = new app.directory.config.ApiExceptionHandler().onSchemaMismatch(broken).getBody();
                    inside = List.of(body.error(), body.details().get("errorCode"), broken.getMessage().contains("branchCodes[1]"));
                }
                return List.of(inside, post("/listing/list-company", company).status(), Asked.stored());""");
    }

    // ---- correlation ----------------------------------------------------------------------------------------

    // blueprint-test: R4-6.correlation-header-order
    @Test
    void correlationHeaderOrder() {
        companies("['a', 'b', 'c', true]", """
                List<Object> out = new ArrayList<>();
                for (String[] headers : new String[][] {{"x-correlation-id", "a", "x-request-id", "b", "request-id", "c"}, {"x-request-id", "b", "request-id", "c"},
                        {"request-id", "c"}}) {
                    out.add(post("/listing/list-company", withId.apply("a.1"), headers).headers().firstValue("x-correlation-id").orElse("none"));
                }
                out.add(post("/listing/list-company", withId.apply("a.1")).headers().firstValue("x-correlation-id").orElse("none").matches("[0-9A-HJKMNP-TV-Z]{26}"));
                return out;""");
    }

    // blueprint-test: R4-6.http-command-events-keep-the-correlation
    @Test
    void httpCommandEventsKeepTheCorrelation() {
        companies("['corr-1']", """
                post("/listing/list-company", company, "x-correlation-id", "corr-1");
                return store().load("/company/c-1").stream().map(event -> event.meta().get("correlationid")).toList();""");
    }

    // blueprint-test: R4-6.webhook-command-carries-the-request-correlation
    @Test
    void webhookCommandCarriesTheRequestCorrelation() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                GeneratedApp app = GeneratedApp.of("external-systems", postgres);
                Map<String, String> env = stores.env();
                env.put("APP_ROLE", "all");
                env.put("PSP_WEBHOOK_SECRET", "s3");
                env.put("POSTBOX_API_KEY", "k");
                try (RunningApp running = app.start(env).ready()) {
                    String body = "{\"paymentId\":\"p-1\",\"amount\":5}";
                    RunningApp.Answer answer = running.postText("/hooks/psp/payment-settled", body, "X-Signature", signature("s3", body), "x-correlation-id", "hook-1");
                    assertThat(answer.status()).as(answer + running.output()).isEqualTo(200);
                }
                Drivers.answers(app, stores.env(), Map.of(), "['hook-1']",
                        "return store().load(\"/payment/p-1\").stream().map(event -> event.meta().get(\"correlationid\")).toList();");
            }
        }
    }

    static String signature(String secret, String body) {
        return signature(secret, body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static String signature(String secret, byte[] body) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(mac.doFinal(body));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- races ----------------------------------------------------------------------------------------------

    // blueprint-test: P1002-5.appends-carry-their-precondition
    @Test
    void appendsCarryTheirPrecondition() {
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.fresh(GeneratedApp.of("library", postgres), postgres
                    ? "[['subject moved on: /copy/c1', true], ['subject is not pristine: /copy/c1', true], ['subject is not populated: /copy/c2', true], 2]"
                    : "[['isSubjectOnEventId', true], ['isSubjectPristine', true], ['isSubjectPopulated', true], 2]", """
                    beans();
                    long read = append("/copy/c1", "test.row.a", map("n", 1));
                    append("/copy/c1", "test.row.a", map("n", 2));
                    var tries = new LinkedHashMap<String, List<com.opencqrs.esdb.client.Precondition>>();
                    tries.put("/copy/c1", List.of(new com.opencqrs.esdb.client.Precondition.SubjectIsOnEventId("/copy/c1", "" + read)));
                    tries.put("/copy/c1 ", List.of(new com.opencqrs.esdb.client.Precondition.SubjectIsPristine("/copy/c1")));
                    tries.put("/copy/c2", List.of(new com.opencqrs.esdb.client.Precondition.SubjectIsPristine("/copy/c2"),
                            new com.opencqrs.esdb.client.Precondition.SubjectIsPopulated("/copy/c2")));
                    List<String> names = env.containsKey("POSTGRES_URL") ? List.of("subject moved on: /copy/c1", "subject is not pristine: /copy/c1", "subject is not populated: /copy/c2")
                            : List.of("isSubjectOnEventId", "isSubjectPristine", "isSubjectPopulated");
                    List<Object> out = new ArrayList<>();
                    tries.forEach((subject, preconditions) -> {
                        String name = names.get(out.size());
                        try {
                            client().write(List.of(new com.opencqrs.esdb.client.EventCandidate("https://it", subject.trim(), "test.row.a",
                                    Map.of("payload", map("n", 3), Write.META, map()))), preconditions);
                            out.add("stored");
                        } catch (RuntimeException refused) {
                            String said = Failure.causes(refused).stream().map(Throwable::getMessage).toList().toString();
                            out.add(List.of(said.contains(name) ? name : said, Store.lostRace(refused)));
                        }
                    });
                    out.add(store().recent(10).size());
                    return out;""");
        }
    }

    /** Asks over HTTP while {@code rival} writes before the app's own appends, as often as {@code times} says. */
    static void raced(String example, int times, java.util.function.Consumer<Stores> rival, String expected, String body,
            java.util.function.Consumer<List<Long>> appends, String... kits) {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres); Interposed store = new Interposed(stores)) {
                AtomicInteger left = new AtomicInteger();
                store.beforeAppend = () -> {
                    if (left.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                        rival.accept(stores);
                    }
                };
                Drivers.answers(GeneratedApp.of(example, postgres), store.env, Map.of("arm", (Runnable) () -> {
                    store.appends.clear();
                    left.set(times);
                }), expected, ASKED + body, kits);
                appends.accept(store.appends);
            }
        }
    }

    // blueprint-test: P1002-5.lost-race-decides-again
    @Test
    void lostRaceDecidesAgain() {
        raced("orders", 1, stores -> stores.append("/order/o1", "orders.order.order-shipped", Map.of("id", "o1", "status", "shipped")),
                "[409, 'ILLEGAL_TRANSITION', 'ship-order is not allowed while \\\"shipped\\\"', 1]", """
                        append("/order/o1", "orders.order.order-placed", map("id", "o1", "customerName", "Ada", "total", 5, "status", "placed"));
                        append("/order/o1", "orders.order.order-paid", map("id", "o1", "paidAmount", 5, "status", "paid"));
                        ((Runnable) input.get("arm")).run();
                        Answered answer = post("/orders/ship-order", map("id", "o1"));
                        return List.of(answer.status(), answer.code(), answer.body().get("message"),
                                store().load("/order/o1").stream().filter(event -> event.type().endsWith("order-shipped")).count());""",
                appends -> assertThat(appends).hasSize(1));
    }

    private static void threeTries(List<Long> appends) {
        assertThat(appends).hasSize(3);
        assertThat(appends.get(1) - appends.get(0)).isGreaterThanOrEqualTo(5_000_000);
        assertThat(appends.get(2) - appends.get(1)).isGreaterThanOrEqualTo(10_000_000);
    }

    // blueprint-test: P1002-5.three-lost-races-answer-conflict
    @Test
    void threeLostRacesAnswerConflict() {
        raced("library", 3, stores -> stores.append("/copy/c1", "library.copy.copy-shelved", Map.of("id", "c1", "status", "available")),
                "[409, 'withdraw-copy lost 3 concurrent writes', {'errorCode': 'CONCURRENCY_CONFLICT', 'command': 'withdraw-copy'}, 0]", """
                        append("/copy/c1", "library.copy.copy-added", map("id", "c1", "titleId", "t1", "title", "Faust", "authors", "Goethe",
                                "subjects", List.of("play"), "genre", "drama", "branch", "Olda", "lat", 51.0, "lng", 7.0, "inventoryNumber", "1",
                                "shelfMark", "A", "status", "available"));
                        ((Runnable) input.get("arm")).run();
                        Answered answer = post("/circulation/withdraw-copy", map("id", "c1", "reason", "worn"));
                        return List.of(answer.status(), answer.body().get("message"), answer.body().get("details"),
                                store().load("/copy/c1").stream().filter(event -> event.type().endsWith("copy-withdrawn")).count());""", CommandTest::threeTries);
    }

    private static void registerAndRemove(Stores stores) {
        String id = java.util.UUID.randomUUID().toString();
        stores.append("/user/" + id, "accounts.user.registered", Map.of("id", id, "email", "a@x", "name", "R", "status", "active"));
        stores.append("/user/" + id, "accounts.user.removed", Map.of("id", id, "email", "a@x", "status", "removed"));
    }

    private static final String REGISTER = """
            ((Runnable) input.get("arm")).run();
            Answered answer = post("/identity/register-user", map("email", "a@x", "name", "Ada"));
            """;

    // blueprint-test: S3-boundary.changed-boundary-is-read-again
    @Test
    void changedBoundaryIsReadAgain() {
        raced("users", 1, CommandTest::registerAndRemove, "[200, 3]", REGISTER + "return List.of(answer.status(), Asked.stored());",
                appends -> assertThat(appends).hasSize(2));
    }

    // blueprint-test: R10-11.sixteen-lost-races-name-the-boundary
    @Test
    void sixteenLostRacesNameTheBoundary() {
        raced("users", 16, CommandTest::registerAndRemove, "[409, 'CONFLICT', 'register-user lost 16 concurrent writes on one-user-per-email',"
                + " {'errorCode': 'CONCURRENT_WRITE', 'command': 'register-user', 'boundary': 'one-user-per-email'}, 32]", REGISTER + """
                return List.of(answer.status(), answer.body().get("error"), answer.body().get("message"), answer.body().get("details"), Asked.stored());""",
                appends -> assertThat(appends).hasSize(16));
    }

    // blueprint-test: P1002-14.schema-conflict-is-not-a-lost-race
    @Test
    void schemaConflictIsNotALostRace() {
        try (Stores stores = Stores.fresh(false); Interposed store = new Interposed(stores)) {
            stores.post("/api/v2/data/register-event-schema", Map.of("type", "library.fine.fine-charged", "schema",
                    Map.of("type", "object", "properties", Map.of("other", Map.of("type", "string")), "required", List.of("other"), "additionalProperties", false)));
            Drivers.answers(GeneratedApp.of("library", false), store.env, Map.of(), "[[500, 'INTERNAL_SERVER_ERROR'], 0]", ASKED + """
                    return List.of(Asked.of("/fines/charge-fine", map("loanId", "l1", "readerId", "r1", "amount", 200)), Asked.stored());""");
            assertThat(store.appends).hasSize(1);
        }
    }

}
