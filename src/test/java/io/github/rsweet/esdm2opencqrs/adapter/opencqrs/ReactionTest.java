package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The commands that policies and process managers send: their data, their ids, their one effect and their failures. */
class ReactionTest {

    private static final String POLICY = """
            class Policy {
                static final String BLOCK = "policy_block_on_fee_1";
                static final String STOCK = "policy_stock_first_copy_1";

                static Map<String, Object> fine(String id, String reader) {
                    return map("id", id, "loanId", "l1", "readerId", reader, "amount", 200, "status", "outstanding");
                }

                static Map<String, Object> title() {
                    return map("id", "t1", "title", "T", "authors", "A", "isbn", "i", "genre", "g", "year", 2020, "subjects", List.of("S"),
                            "branch", "b", "lat", 1, "lng", 2, "inventoryNumber", "n", "shelfMark", "s");
                }

                static Map<String, Object> reader(String status) {
                    return map("id", "r1", "name", "Ada", "email", "ada@lib.example", "status", status);
                }

                static void active() {
                    append("/reader/r1", "library.reader.reader-registered", reader("registered"));
                    append("/reader/r1", "library.reader.card-issued", map("id", "r1", "cardNumber", "1", "validUntil", "2027-01-01", "status", "active"));
                }

                static Document status(String id) {
                    return database().getCollection("subscriptions").find(new Document("_id", id)).first();
                }

                static Subscription.Event event(String id, String type, String subject, Map<String, Object> payload) {
                    return new Subscription.Event(id, type, subject, java.time.Instant.parse("2026-01-01T00:00:00Z"), map("payload", payload, Write.META, map()));
                }

                static long stored(String type) {
                    return store().recent(1_000).stream().filter(event -> event.toString().contains(type)).count();
                }

                static List<Map<String, ?>> events(String subject, String type) {
                    List<Map<String, ?>> out = new ArrayList<>();
                    store().load(subject).stream().filter(event -> event.type().endsWith(type)).forEach(event -> out.add(event.meta()));
                    return out;
                }
            }
            """;

    private static void library(String expected, String body, String... kits) {
        Drivers.fresh("library", expected, POLICY + body, kits);
    }

    // blueprint-test: P0005.default-mapping-changes-nothing
    @Test
    void defaultMappingChangesNothing() {
        String mapping = "metadata:\n  annotations:\n    esdm-extensions.io/mapping: '{ id: readerId, reason: \"unpaid fee\" }'\n";
        String reason = "    reason: { type: string }\n  required: [id, reason]\npublishes:\n  - reader-blocked";
        for (boolean postgres : VectorsTest.TARGETS) {
            for (String stated : List.of("", mapping.replace("{ id: readerId, reason: \"unpaid fee\" }", "{ id: id }"))) {
                GeneratedApp app = GeneratedApp.of("library", postgres, new GeneratedApp.Edit("model/members.esdm.yaml", mapping, stated),
                        new GeneratedApp.Edit("model/members.esdm.yaml", reason, reason.replace("string }", "string, default: \"unpaid fee\" }")));
                Drivers.fresh(app, "[['library.reader.block-reader', {'id': 'f1', 'reason': 'unpaid fee'}]]", POLICY + """
                        List<Object> sent = new ArrayList<>();
                        var commands = new app.library.write.members.reader.ReaderCommands(null, null) {
                            @Override
                            public String runBlockReader(Object data, Map<String, ?> meta) {
                                var command = app.library.write.members.reader.commands.BlockReaderCommand.of(data, meta);
                                sent.add(List.of(app.library.write.members.reader.commands.BlockReaderCommand.TYPE, map("id", command.id(), "reason", command.reason())));
                                return "";
                            }
                        };
                        new app.library.policies.BlockOnFeePolicy(commands).onBlockOnFee(Policy.event("41", "library.fine.fine-charged", "/fine/f1", Policy.fine("f1", "r1")));
                        return sent;""");
            }
        }
    }

    // blueprint-test: P0005.mapped-identity-is-the-target
    @Test
    void mappedIdentityIsTheTarget() {
        library("[true, 1, 0, 0, 1]", """
                positions();
                Policy.active();
                append("/fine/f1", "library.fine.fine-charged", Policy.fine("f1", "r1"));
                long last = append("/fine/f2", "library.fine.fine-charged", Policy.fine("f2", "r1"));
                run(definition(app.library.policies.BlockOnFeePolicy.class));
                boolean done = until(10_000, () -> cursor().load(Policy.BLOCK) instanceof Long at && at >= last);
                return List.of(done, Policy.events("/reader/r1", "reader-blocked").size(), store().load("/reader/f1").size(), store().load("/reader/f2").size(),
                        Policy.stored("reader-blocked"));""");
    }

    // blueprint-test: P0005.omitted-field-is-not-filled-by-name
    @Test
    void omittedFieldIsNotFilledByName() {
        String required = "  required: [id, titleId, title, authors, subjects, genre, branch, lat, lng, inventoryNumber, shelfMark, status]\n---\napiVersion: schema.esdm.io/core/v1\nkind: event\nname: copy-checked-out";
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("library", postgres,
                    new GeneratedApp.Edit("model/circulation.esdm.yaml", "shelfMark: { type: string }\n  required: [titleId,", "shelfMark: { type: string }\n    id: { type: string }\n    isbn: { type: string }\n  required: [titleId,"),
                    new GeneratedApp.Edit("model/circulation.esdm.yaml", "available }\n" + required,
                            "available }\n    isbn: { type: string }\n" + required));
            Drivers.fresh(app, "[1, 't1', true, true, false, 0]", POLICY + """
                    positions();
                    append("/title/t1", "library.title.title-cataloged", Policy.title());
                    var event = store().load("/title/t1").getFirst();
                    bean(app.library.policies.StockFirstCopyPolicy.class).onStockFirstCopy(event);
                    var added = events("library.copy.copy-added");
                    var copy = added.getFirst();
                    Object id = copy.payload().get("id");
                    return List.of(added.size(), copy.payload().get("titleId"), id.equals(Reaction.mintedId("policy_stock_first_copy_1:" + event.id() + ":0")),
                            copy.subject().equals("/copy/" + id), copy.payload().containsKey("isbn"), store().load("/copy/t1").size());""", "Courses");
        }
    }

    // blueprint-test: R3-8.reaction-create-keeps-uuidv5
    @Test
    void reactionCreateKeepsUuidv5() {
        library("[1, 1, true]", """
                var policy = bean(app.library.policies.StockFirstCopyPolicy.class);
                var event = Policy.event("41", "library.title.title-cataloged", "/title/t1", Policy.title());
                policy.onStockFirstCopy(event);
                policy.onStockFirstCopy(event);
                String id = Reaction.mintedId("policy_stock_first_copy_1:41:0");
                return List.of(Policy.stored("copy-added"), store().load("/copy/" + id).size(), id.equals(%s));""".formatted(minted()));
    }

    private static String minted() {
        return "\"" + Vectors.load("minted-id-v5").cases().stream().filter(each -> each.id().equals("policy")).findFirst().orElseThrow().expect().get("value") + "\"";
    }

    // blueprint-test: R4-6.reaction-command-carries-its-own-id
    @Test
    void reactionCommandCarriesItsOwnId() {
        library("['policy_stock_first_copy_1:41:0', 'loan-watch:l1:1:0']", """
                List<Object> sent = new CopyOnWriteArrayList<>();
                var commands = new app.library.write.circulation.copy.CopyCommands(null, null) {
                    @Override
                    public String runAddCopy(Object data, Map<String, ?> meta) {
                        sent.add(meta.get(Write.CORRELATION));
                        return "";
                    }
                };
                new app.library.policies.StockFirstCopyPolicy(commands).onStockFirstCopy(Policy.event("41", "library.title.title-cataloged", "/title/t1", Policy.title()));
                empty();
                put(base("outbox", List.of(charge())));
                ProcessEngine engine = engine(LOANS, (type, data, meta) -> sent.add(meta.get(Write.CORRELATION)));
                ticksUntil(engine, () -> owed(get()).isEmpty());
                return sent;""", "Loans");
    }

    // blueprint-test: R3-1.reaction-to-a-malformed-id-is-final
    @Test
    void reactionToAMalformedIdIsFinal() {
        library("[true, ['running', 0], 1, 1]", """
                positions();
                AtomicInteger sends = new AtomicInteger();
                var commands = new app.library.write.members.reader.ReaderCommands(bean(com.opencqrs.framework.command.CommandRouter.class), store()) {
                    @Override
                    public String runBlockReader(Object data, Map<String, ?> meta) {
                        sends.incrementAndGet();
                        return super.runBlockReader(data, meta);
                    }
                };
                long last = append("/fine/f1", "library.fine.fine-charged", Policy.fine("f1", "a.1"));
                run(new app.library.policies.BlockOnFeePolicy(commands));
                boolean done = until(10_000, () -> cursor().load(Policy.BLOCK) instanceof Long at && at >= last);
                Document status = Policy.status(Policy.BLOCK);
                return List.of(done, List.of(status.get("state"), status.get("attempts")), sends.get(), store().recent(100).size());""");
    }

    /** A policy whose command fails as the plan says, in turn, then works. */
    private static final String FAILING = """
            positions();
            Policy.active();
            AtomicInteger sends = new AtomicInteger();
            Deque<Throwable> plan = new ConcurrentLinkedDeque<>();
            var commands = new app.library.write.members.reader.ReaderCommands(bean(com.opencqrs.framework.command.CommandRouter.class), store()) {
                @Override
                public String runBlockReader(Object data, Map<String, ?> meta) {
                    sends.incrementAndGet();
                    Throwable failure = plan.poll();
                    if (failure != null) {
                        throw Failure.rethrow(failure);
                    }
                    return super.runBlockReader(data, meta);
                }
            };
            long last = append("/fine/f1", "library.fine.fine-charged", Policy.fine("f1", "r1"));
            """;

    // blueprint-test: P1002-6.lost-race-of-a-reaction-is-retried
    @Test
    void lostRaceOfAReactionIsRetried() {
        library("[[true, 7, 1, ['running', 0], 0], [7, true, 0]]", FAILING + """
                Failure.pause = millis -> Thread.sleep(1);
                for (int n = 0; n < 5; n++) {
                    plan.add(Errors.concurrencyConflict("block-reader", null));
                }
                plan.add(Errors.concurrentWrite("block-reader", "some-boundary", null));
                run(new app.library.policies.BlockOnFeePolicy(commands));
                boolean done = until(20_000, () -> cursor().load(Policy.BLOCK) instanceof Long at && at >= last);
                Document status = Policy.status(Policy.BLOCK);
                Object policy = List.of(done, sends.get(), Policy.stored("reader-blocked"), List.of(status.get("state"), status.get("attempts")),
                        status.get("failures") instanceof Document counts ? counts.size() : 0);
                empty();
                put(base("outbox", List.of(charge())));
                Sent sent = new Sent();
                sent.first = id -> {
                    if (sent.ids.size() <= 6) {
                        throw sent.ids.size() <= 5 ? Errors.concurrencyConflict("charge-fine", null) : Errors.concurrentWrite("charge-fine", "some-boundary", null);
                    }
                };
                // Every pause is cut short; its length is tested with the rule itself.
                ProcessEngine engine = engine(LOANS, sent);
                ticksUntil(engine, () -> {
                    engine.pauses.clear();
                    return owed(get()).isEmpty();
                });
                Document instance = get();
                return List.of(policy, List.of(sent.ids.size(), instance.get("halted") == null, instance.get("failures") == null ? 0 : instance.get("failures")));""", "Loans");
    }

    // blueprint-test: P1002-6.infrastructure-failure-reaches-the-rule
    @Test
    void infrastructureFailureReachesTheRule() {
        library("[['retrying', 0], true, 2, 1, ['running', 0]]", FAILING + """
                plan.add(outage());
                CountDownLatch paused = new CountDownLatch(1);
                Failure.pause = millis -> paused.await();
                run(new app.library.policies.BlockOnFeePolicy(commands));
                until(10_000, () -> "retrying".equals(Policy.status(Policy.BLOCK).get("state")));
                Document between = Policy.status(Policy.BLOCK);
                paused.countDown();
                boolean done = until(10_000, () -> cursor().load(Policy.BLOCK) instanceof Long at && at >= last && "running".equals(Policy.status(Policy.BLOCK).get("state")));
                Document after = Policy.status(Policy.BLOCK);
                return List.of(List.of(between.get("state"), between.get("attempts")), done, sends.get(), Policy.stored("reader-blocked"),
                        List.of(after.get("state"), after.get("attempts")));""");
    }

    // blueprint-test: P1002-6.wrong-command-counts
    @Test
    void wrongCommandCounts() {
        library("[[3, 'loan-watch:l1:1:0', 3], [3, 'loan-watch:l1:1:0', 3]]", """
                List<Object> out = new ArrayList<>();
                for (RuntimeException refusal : List.of(Errors.invalidId(), Errors.invalidInput("no"))) {
                    empty();
                    put(base("outbox", List.of(charge())));
                    Sent sent = new Sent();
                    sent.first = id -> {
                        throw refusal;
                    };
                    ProcessEngine engine = engine(LOANS, sent);
                    ticksUntil(engine, () -> get().get("halted") != null);
                    ticks(engine, 1_500);
                    Document halted = get().get("halted", Document.class);
                    out.add(List.of(sent.ids.size(), halted.get("command", Document.class).get("id"), halted.get("attempts")));
                }
                return out;""", "Loans");
    }

    // blueprint-test: R10-4.taken-subject-is-final-for-a-process-manager
    @Test
    void takenSubjectIsFinalForAProcessManager() {
        library("[1, true, 0, 0, 1]", """
                List<String> lines = logged(null);
                empty();
                put(base("outbox", List.of(charge())));
                Sent sent = new Sent();
                RuntimeException refusal = Errors.subjectNotPristine(app.library.write.fines.fine.commands.ChargeFineCommand.of(charge().get("data"), Write.caused("c")));
                sent.first = id -> {
                    throw refusal;
                };
                ProcessEngine engine = engine(LOANS, sent);
                ticksUntil(engine, () -> owed(get()).isEmpty());
                ticks(engine, 1_500);
                Document instance = get();
                return List.of(sent.ids.size(), instance.get("halted") == null, owed(instance).size(), instance.get("failures") == null ? 0 : instance.get("failures"),
                        lines.stream().filter(line -> line.startsWith("WARN") && line.contains("loan-watch:l1:1:0") && line.contains("rejected")).count());""", "Loans");
    }

    // blueprint-test: P1002-6.waiting-command-holds-back-the-next
    @Test
    void waitingCommandHoldsBackTheNext() {
        library("['loan-watch:l1:1:0', 'loan-watch:l1:1:0', 'loan-watch:l1:1:0', 'loan-watch:l1:1:1']", """
                empty();
                put(base("outbox", List.of(charge(), charge("id", "loan-watch:l1:1:1"))));
                Sent sent = new Sent();
                sent.first = id -> {
                    if (sent.ids.size() <= 2) {
                        throw Failure.rethrow(outage());
                    }
                };
                ticksUntil(engine(LOANS, sent), () -> owed(get()).isEmpty());
                return sent.ids;""", "Loans");
    }

    // blueprint-test: P1002-14.schema-conflict-of-a-reaction-counts
    @Test
    void schemaConflictOfAReactionCounts() {
        try (Stores stores = Stores.fresh(false); StandIn store = StandIn.before(stores.env().get("ESDB_URL"))) {
            for (String type : List.of("library.fine.fine-charged", "library.copy.copy-added")) {
                stores.post("/api/v2/data/register-event-schema", Map.of("type", type, "schema",
                        Map.of("type", "object", "properties", Map.of("other", Map.of("type", "string")), "required", List.of("other"), "additionalProperties", false)));
            }
            Map<String, String> env = stores.env();
            env.put("ESDB_URL", store.url());
            Drivers.answers(GeneratedApp.of("library", false), env, Map.of(), "[[3, true], ['halted', 3, true]]", POLICY + """
                    positions();
                    empty();
                    put(base("outbox", List.of(charge())));
                    Object fines = bean(app.library.write.fines.fine.FineCommands.class);
                    ProcessEngine engine = engine(LOANS, (type, data, meta) -> ((app.library.write.fines.fine.FineCommands) fines).runChargeFine(data, meta));
                    ticksUntil(engine, () -> get().get("halted") != null);
                    ticks(engine, 1_500);
                    Document halted = get().get("halted", Document.class);
                    Failure.pause = millis -> Thread.sleep(1);
                    append("/title/t1", "library.title.title-cataloged", Policy.title());
                    run(definition(app.library.policies.StockFirstCopyPolicy.class));
                    until(20_000, () -> "halted".equals(Policy.status(Policy.STOCK).get("state")));
                    Document status = Policy.status(Policy.STOCK);
                    return List.of(List.of(halted.get("attempts"), halted.getString("error").contains("schema")),
                            List.of(status.get("state"), status.get("attempts"), status.getString("error").contains("schema")));""", "Loans");
            for (String type : List.of("library.fine.fine-charged", "library.copy.copy-added")) {
                org.assertj.core.api.Assertions.assertThat(store.requests.stream()
                        .filter(request -> request.path().equals("/api/v2/data/write-events") && request.body().contains(type))).as(type).hasSize(3);
            }
        }
    }

    // blueprint-test: S3-reaction.repeated-reaction-has-one-effect
    @Test
    void repeatedReactionHasOneEffect() {
        library("[[true, true, true, 1, 1], [1, 'active', 0]]", """
                beans();
                var stock = bean(app.library.write.circulation.copy.CopyCommands.class);
                var policy = bean(app.library.policies.StockFirstCopyPolicy.class);
                var event = Policy.event("41", "library.title.title-cataloged", "/title/t1", Policy.title());
                String id = Reaction.mintedId("policy_stock_first_copy_1:41:0");
                Map<String, Object> data = new LinkedHashMap<>(Policy.title());
                data.put("titleId", data.remove("id"));
                data.keySet().removeAll(List.of("isbn", "year"));
                List<Object> first = new CopyOnWriteArrayList<>();
                CountDownLatch go = new CountDownLatch(1);
                List<Thread> both = new ArrayList<>();
                for (int n = 0; n < 2; n++) {
                    both.add(Thread.startVirtualThread(() -> {
                        try {
                            go.await();
                            first.add(id.equals(stock.runAddCopy(data, Write.caused("policy_stock_first_copy_1:41:0"))));
                        } catch (Exception e) {
                            first.add(String.valueOf(e));
                        }
                    }));
                }
                go.countDown();
                for (Thread one : both) {
                    one.join();
                }
                policy.onStockFirstCopy(event);
                first.add(id.equals(stock.runAddCopy(data, Write.caused("policy_stock_first_copy_1:41:0"))));
                first.addAll(List.of(Policy.stored("copy-added"), store().load("/copy/" + id).size()));

                Policy.active();
                var block = bean(app.library.policies.BlockOnFeePolicy.class);
                var fined = Policy.event("42", "library.fine.fine-charged", "/fine/f1", Policy.fine("f1", "r1"));
                List<String> lines = logged(app.library.policies.BlockOnFeePolicy.class);
                block.onBlockOnFee(fined);
                append("/reader/r1", "library.reader.reader-unblocked", Policy.reader("active"));
                block.onBlockOnFee(fined);
                var history = store().load("/reader/r1");
                return List.of(first, List.of(Policy.events("/reader/r1", "reader-blocked").stream().filter(meta -> (Policy.BLOCK + ":42:0").equals(meta.get("causation"))).count(),
                        history.getLast().payload().get("status"), lines.size()));""");
    }

    // blueprint-test: S3-reaction.events-store-their-causation
    @Test
    void eventsStoreTheirCausation() {
        library("[['policy_block_on_fee_1:42:0'], ['loan-watch:l1:1:0']]", """
                beans();
                Policy.active();
                bean(app.library.policies.BlockOnFeePolicy.class).onBlockOnFee(Policy.event("42", "library.fine.fine-charged", "/fine/f9", Policy.fine("f9", "r1")));
                empty();
                put(base("outbox", List.of(charge())));
                var fines = bean(app.library.write.fines.fine.FineCommands.class);
                ticksUntil(engine(LOANS, (type, data, meta) -> fines.runChargeFine(data, meta)), () -> owed(get()).isEmpty());
                String fine = store().query(List.of(new Store.Clause("library.fine.fine-charged", Map.of()))).getFirst().subject();
                return List.of(Policy.events("/reader/r1", "reader-blocked").stream().map(meta -> meta.get("causation")).toList(),
                        Policy.events(fine, "fine-charged").stream().map(meta -> meta.get("causation")).toList());""", "Loans");
    }
}
