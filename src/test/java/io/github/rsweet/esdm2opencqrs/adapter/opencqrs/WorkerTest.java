package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The processes of a generated app: their start, their heartbeat, what they say about themselves, and how they end. */
class WorkerTest {

    @TempDir
    private Path folder;

    // blueprint-test: P1002-13.alive-reads-the-heartbeat
    @Test
    void aliveReadsTheHeartbeat() throws IOException {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.readStore(postgres)) {
                GeneratedApp app = GeneratedApp.of("library", postgres);
                Path beat = folder.resolve("alive-" + postgres);
                Map<String, String> env = stores.env();
                env.put("OPS_HEARTBEAT", beat.toString());
                stores.database.getCollection("subscriptions").insertOne(new Document("_id", "titles_1").append("state", "halted")
                        .append("event_id", "1").append("event_type", "t").append("error", "x").append("attempts", 3));
                Files.createFile(beat);
                int[] codes = new int[3];
                for (int i = 0; i < 2; i++) {
                    Files.setLastModifiedTime(beat, FileTime.from(Instant.now().minusSeconds(i == 0 ? 1 : 31)));
                    codes[i] = app.ops(env, "status", "--alive").code();
                }
                Files.delete(beat);
                codes[2] = app.ops(env, "status", "--alive").code();
                assertThat(codes).containsExactly(0, 1, 1);
            }
        }
    }

    // blueprint-test: S3-app.dead-feed-ends-the-worker
    @Test
    void deadFeedEndsTheWorker() {
        for (String ending : List.of("throw new IllegalStateException(\"dead\");", "return;")) {
            for (boolean postgres : VectorsTest.TARGETS) {
                GeneratedApp app = GeneratedApp.patched("library", postgres, new GeneratedApp.Edit("support/Subscription.java",
                        "    public void run() throws InterruptedException {\n", """
                                public void run() throws InterruptedException {
                                    if (definition.id().equals("fines_1")) {
                                        Thread.sleep(2_000);
                                        log.info("the beat before the end: {}", java.nio.file.Files.exists(java.nio.file.Path.of(Roles.HEARTBEAT)));
                                        %s
                                    }
                            """.formatted(ending)));
                try (Stores stores = Stores.fresh(postgres)) {
                    Path beat = folder.resolve("dead-" + stores.name);
                    Map<String, String> env = stores.env();
                    env.putAll(Map.of("APP_ROLE", "worker", "OPS_HEARTBEAT", beat.toString()));
                    try (RunningApp worker = app.start(env)) {
                        assertThat(worker.exit(60)).isEqualTo(1);
                        assertThat(worker.output()).contains("the beat before the end: true").contains("The feed of fines_1 ended");
                        assertThat(beat).doesNotExist();
                    }
                }
            }
        }
    }

    // blueprint-test: R7-10.old-heartbeat-is-removed-before-the-probe
    @Test
    void oldHeartbeatIsRemovedBeforeTheProbe() throws IOException {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.readStore(postgres); ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
                GeneratedApp app = GeneratedApp.of("library", postgres);
                Path beat = Files.createFile(folder.resolve("old-" + postgres));
                Files.setLastModifiedTime(beat, FileTime.from(Instant.now().minusSeconds(1)));
                Map<String, String> env = stores.env();
                env.putAll(Map.of("APP_ROLE", "worker", "OPS_HEARTBEAT", beat.toString()));
                env.putAll(postgres
                        ? Map.of("POSTGRES_URL", "jdbc:postgresql://127.0.0.1:" + silent.getLocalPort() + "/app", "POSTGRES_USER", "app", "POSTGRES_PASSWORD", "app")
                        : Map.of("ESDB_URL", "http://127.0.0.1:" + silent.getLocalPort(), "ESDB_API_TOKEN", "t"));
                try (RunningApp worker = app.start(env)) {
                    Wait.until(30, () -> "the old beat is still there", () -> !Files.exists(beat));
                    assertThat(worker.output()).doesNotContain("waiting for eventStore");
                    assertThat(app.ops(env, "status", "--alive").code()).isEqualTo(1);
                    assertThat(worker.alive()).isTrue();
                    assertThat(beat).doesNotExist();
                }
            }
        }
    }

    // blueprint-test: R7-10.command-before-start-positions-is-refused
    @Test
    void commandBeforeStartPositionsIsRefused() {
        Drivers.fresh("library", "[503, 'STARTING', '1', 0, true, 1]", """
                web();
                database().getCollection("subscriptions").deleteMany(new Document());
                Object charge = map("loanId", "l1", "readerId", "r1", "amount", 200, "id", "f1");
                Answered early = post("/fines/charge-fine", charge);
                int stored = store().recent(10).size();
                positions();
                Answered late = post("/fines/charge-fine", charge);
                return List.of(early.status(), early.code(), early.headers().firstValue("Retry-After").orElse("none"), stored, late.status() / 100 == 2,
                        store().recent(10).size());""");
    }

    // blueprint-test: P1002-3.unreadable-status-is-error
    @Test
    void unreadableStatusIsError() {
        Drivers.fresh("library", "[[200, 'OK', 'OK'], [200, 'ERROR', 'ERROR']]", """
                web();
                List<Object> out = new ArrayList<>();
                for (boolean refused : List.of(false, true)) {
                    if (refused) {
                        // A view that divides by zero: the store answers every read of it with an error.
                        database().getCollection("subscriptions").renameCollection(new com.mongodb.MongoNamespace(database().getName(), "kept"));
                        database().createView("subscriptions", "kept", List.of(Document.parse("{$addFields: {x: {$divide: [1, 0]}}}")));
                    }
                    Answered health = get("/health");
                    Map<?, ?> status = health.body().get("status") instanceof Map<?, ?> nested ? nested : health.body();
                    out.add(List.of(health.status(), status.get("subscriptions"), status.get("processes")));
                }
                return out;""");
    }

    // blueprint-test: R7-8.undeclared-subscription-is-not-listed
    @Test
    void undeclaredSubscriptionIsNotListed() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                GeneratedApp app = GeneratedApp.of("library", postgres);
                Object health = app.ask(stores.env(), Map.of(), """
                        web();
                        var rows = database().getCollection("subscriptions");
                        rows.insertOne(new Document("_id", "old_rows_1").append("state", "halted").append("event_id", "1").append("event_type", "t")
                                .append("error", "x").append("attempts", 3).append("since", "2026-01-01T00:00:00.000Z"));
                        rows.deleteOne(new Document("_id", "titles_1"));
                        return map("ids", SubscriptionIds.ALL, "health", get("/health").body(), "list", get("/health/subscriptions").body());""");
                RunningApp.Ended ops = app.ops(stores.env(), "status");
                assertThat(ops.code()).isZero();
                List<?> declared = (List<?>) Vectors.object(health).get("ids");
                for (Object answer : List.of(Vectors.object(health).get("health"), ops.json())) {
                    Map<String, Object> body = Vectors.object(answer);
                    assertThat(body.toString()).doesNotContain("old_rows_1");
                    assertThat((List<?>) body.get("haltedSubscriptions")).isEmpty();
                }
                for (Object answer : List.of(ops.json(), Vectors.object(health).get("list"))) {
                    Map<String, Object> body = Vectors.object(answer);
                    List<?> listed = (List<?>) (body.containsKey("subscriptions") ? body.get("subscriptions") : body.get("list"));
                    assertThat(listed.stream().map(Vectors::object).map(each -> each.get("id")).toList()).isEqualTo(declared);
                    assertThat(listed.stream().map(Vectors::object).map(each -> each.get("state")).distinct().toList()).isEqualTo(List.of("running"));
                }
            }
        }
    }

    // blueprint-test: S3-app.read-store-probe-needs-the-login
    @Test
    void readStoreProbeNeedsTheLogin() {
        String container = Containers.PREFIX + "mongo-secured";
        try {
            String url = Containers.securedMongo(container, Containers.freePort());
            String host = url.substring("mongodb://".length());
            try (var admin = com.mongodb.client.MongoClients.create("mongodb://app:app@" + host)) {
                admin.getDatabase("admin").runCommand(Document.parse("{createUser: 'guest', pwd: 'pw', roles: [{role: 'read', db: 'elsewhere'}]}"));
            }
            for (boolean postgres : VectorsTest.TARGETS) {
                Drivers.answers(GeneratedApp.of("library", postgres), Map.of(),
                        Map.of("urls", List.of("mongodb://app:app@" + host, url, "mongodb://app:wrong@" + host, "mongodb://guest:pw@" + host + "/?authSource=admin")),
                        "['passes', 'misconfigured', 'misconfigured', 'misconfigured']", """
                        List<Object> out = new ArrayList<>();
                        for (Object url : (List<?>) input.get("urls")) {
                            try (var client = com.mongodb.client.MongoClients.create((String) url)) {
                                Worker.probeReadStore(new org.springframework.data.mongodb.core.MongoTemplate(client, "app"));
                                out.add("passes");
                            } catch (RuntimeException failure) {
                                out.add(Failure.misconfigured(failure) ? "misconfigured" : Failure.describe(failure));
                            }
                        }
                        return out;""");
            }
        } finally {
            Containers.remove(container);
        }
    }

    // blueprint-test: R8-1.exhausted-pool-is-transient
    @Test
    void exhaustedPoolIsTransient() {
        Drivers.fresh("0009-search-index", "[200, 'TRANSIENT', 503, 'STORE_UNAVAILABLE', 200]", """
                web();
                int before = get("/listing/find-companies").status();
                int size = ((com.mongodb.client.internal.MongoClientImpl) bean(com.mongodb.client.MongoClient.class)).getSettings().getConnectionPoolSettings().getMaxSize();
                var rows = database().getCollection("held");
                rows.insertOne(new Document("a", 1));
                Document slow = Document.parse("{$expr: {$function: {body: 'function () { sleep(7000); return true; }', args: [], lang: 'js'}}}");
                List<Thread> holders = new ArrayList<>();
                for (int i = 0; i < size; i++) {
                    holders.add(Thread.startVirtualThread(() -> {
                        try {
                            rows.find(slow).first();
                        } catch (RuntimeException late) {
                            // only its connection matters
                        }
                    }));
                }
                until(1_000, () -> false);
                AtomicReference<String> kind = new AtomicReference<>("answered");
                Thread direct = Thread.startVirtualThread(() -> {
                    try {
                        rows.find().first();
                    } catch (RuntimeException failure) {
                        kind.set(Failure.classify(failure).name());
                    }
                });
                Answered during = get("/listing/find-companies");
                direct.join();
                for (Thread holder : holders) {
                    holder.join();
                }
                return List.of(before, kind.get(), during.status(), during.code(), get("/listing/find-companies").status());""");
    }

    // ---- rows ------------------------------------------------------------------------------------------------

    // blueprint-test: P1001-2.row-key-is-the-declared-field
    @Test
    void rowKeyIsTheDeclaredField() {
        for (boolean postgres : VectorsTest.TARGETS) {
            Map<String, Object> number = Map.of("invoiceNumber", Models.STRING);
            GeneratedApp app = Models.app(postgres, Models.aggregate("invoice", number), Models.event("invoice", "invoice-raised", number),
                    Models.event("invoice", "invoice-printed", Map.of()), Models.command("invoice", "raise-invoice", "invoice-raised", number),
                    Models.command("invoice", "print-invoice", "invoice-printed", Map.of()),
                    Models.readModel("invoices", number, List.of(Models.at("invoice", "event", "invoice-raised", "rule", "Insert a row."))));
            Drivers.fresh(app, "[true, ['R-7']]", """
                    positions();
                    append("/invoice/i1", "lab.invoice.invoice-raised", map("id", "i1", "invoiceNumber", "R-7"));
                    long last = append("/invoice/i1", "lab.invoice.invoice-printed", map("id", "i1"));
                    run(beans().getBeansOfType(Subscription.Definition.class).values().stream().filter(each -> each.id().equals("invoices_1")).findFirst().orElseThrow());
                    boolean passed = until(10_000, () -> Long.valueOf(last).equals(cursor().load("invoices_1")));
                    return List.of(passed, database().getCollection("rm_invoices").find().map(row -> row.get("_id")).into(new ArrayList<>()));""");
        }
    }

    // blueprint-test: P1001-2.row-keeps-its-newest-position
    @Test
    void rowKeepsItsNewestPosition() {
        Drivers.fresh("directory", "[true, true, true, true, 5, 'Neu', 1]", """
                beans();
                var projector = bean(app.directory.read.listing.companies.CompaniesProjector.class);
                var table = new Rows(database(), app.directory.read.listing.companies.CompaniesRows.MODEL);
                var rows = database().getCollection("rm_companies");
                Function<String, Object> listed = name -> JSON.convertValue(map("id", "c1", "slug", "c1", "name", name, "district", "ML",
                        "branchCodes", List.of("25"), "listedOn", "2026-01-01"), projector.types().get("directory.company.listed"));
                projector.projectCompanies(listed.apply("Neu"), 5);
                String before = rows.find().first().toJson();
                List<Object> out = new ArrayList<>();
                projector.projectCompanies(listed.apply("Alt"), 3);
                out.add(before.equals(rows.find().first().toJson()));
                projector.projectCompanies(JSON.convertValue(map("id", "c1", "name", "Alt"), projector.types().get("directory.company.renamed")), 3);
                out.add(before.equals(rows.find().first().toJson()));
                table.delete("c1", 3);
                out.add(rows.countDocuments() == 1);
                out.add(before.equals(rows.find().first().toJson()));
                out.add(rows.find().first().get("_position"));
                out.add(rows.find().first().get("name"));
                out.add(rows.countDocuments());
                return out;""".replace("Function<", "java.util.function.Function<"));
    }

    // blueprint-test: R8-16.more-work-than-connections-ends
    @Test
    void moreWorkThanConnectionsEnds() throws Exception {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.patched("library", postgres,
                    new GeneratedApp.Edit("config/ReadStoreConfiguration.java", "MONGO_POOL = 100", "MONGO_POOL = 1"),
                    new GeneratedApp.Edit("config/ReadStoreConfiguration.java", ".minSize(10)", ".minSize(1)"));
            try (Stores stores = Stores.fresh(postgres)) {
                Map<String, String> env = stores.env();
                env.put("APP_ROLE", "all");
                env.put("EVENTSTORE_CONNECTIONS", "1");
                env.put("EVENTSTORE_FEED_CONNECTIONS", "1");
                try (RunningApp running = app.start(env).ready(); var clients = java.util.concurrent.Executors.newFixedThreadPool(32)) {
                    Map<String, Object> dates = Map.of("dueAt", "2099-01-01T00:00:00.000Z", "remindAt", "2098-01-01T00:00:00.000Z");
                    long start = System.nanoTime();
                    List<java.util.concurrent.Callable<RunningApp.Answer>> opens = new java.util.ArrayList<>();
                    for (int n = 0; n < 32; n++) {
                        Map<String, Object> loan = new java.util.HashMap<>(dates);
                        loan.putAll(Map.of("copyId", "c" + n, "readerId", "r" + n, "email", "a@b.example", "title", "T"));
                        opens.add(() -> running.post("/circulation/open-loan", loan));
                    }
                    List<java.util.concurrent.Callable<RunningApp.Answer>> renewals = new java.util.ArrayList<>();
                    for (var opened : clients.invokeAll(opens)) {
                        assertThat(opened.get().status() / 100).as(opened.get() + running.output()).isEqualTo(2);
                        Map<String, Object> renewal = new java.util.HashMap<>(dates);
                        renewal.put("id", opened.get().object().get("id"));
                        renewals.add(() -> running.post("/circulation/renew-loan", renewal));
                    }
                    for (var renewed : clients.invokeAll(renewals)) {
                        assertThat(renewed.get().status() / 100).as(renewed.get() + running.output()).isEqualTo(2);
                    }
                    var instances = stores.database.getCollection("pm_loan_watch");
                    Wait.until(20, () -> "only " + instances.countDocuments() + " instances\n" + running.output(), () -> instances.countDocuments() == 32);
                    assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(20_000);
                    assertThat(instances.countDocuments(org.bson.Document.parse("{$or: [{failures: {$gt: 0}}, {stepFailures: {$gt: 0}}]}"))).isZero();
                    assertThat(stores.database.getCollection("subscriptions")
                            .countDocuments(org.bson.Document.parse("{$or: [{failures: {$exists: true, $ne: {}}}, {state: 'halted'}]}"))).isZero();
                }
            }
        }
    }
}
