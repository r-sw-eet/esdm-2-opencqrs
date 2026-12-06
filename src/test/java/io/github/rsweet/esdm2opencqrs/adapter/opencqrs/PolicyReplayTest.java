package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The emitted library policies {@code block-on-fee} (a mutate) and {@code open-loan-on-check-out} (a create
 * whose subject is minted from the event), run by the emitted subscription runner on a real EventSourcingDB and
 * a real Mongo: across a restart with a lagging cursor, in key order, and against a router that fails with a bug.
 */
class PolicyReplayTest {

    private static final String ESDB = "w3-opencqrs-t-esdb";
    private static final String MONGO = "w3-opencqrs-t-mongo";
    private static final int ESDB_PORT = Containers.freePort();
    private static final int MONGO_PORT = Containers.freePort();

    private static final String ROUTER = """
            package com.opencqrs.framework.command;
            public class CommandRouter {
                public static volatile java.util.function.BiFunction<Command, java.util.Map<String, ?>, Object> handler;
                public <R> R send(Command command) { return send(command, java.util.Map.of()); }
                @SuppressWarnings("unchecked")
                public <R> R send(Command command, java.util.Map<String, ?> metaData) { return (R) handler.apply(command, metaData); }
            }
            """;

    // The router appends what the real one does: the command's event in the envelope the app's marshaller
    // writes, { payload, nimbusMeta }, the metadata carrying what the command propagated.
    private static final String PROBE = """
            package app.library.support;
            import java.util.*;
            import tools.jackson.databind.json.JsonMapper;
            public final class Probe {
                private static final JsonMapper JSON = JsonMapper.builder().build();
                public static void install() {
                    Failure.pause = millis -> Thread.sleep(Math.min(millis, 20));
                    Subscription.decoder = (raw, type) -> JSON.convertValue(raw.data().get("payload"), type);
                }
                public static Store store(String url, String token) {
                    return new Store(java.net.URI.create(url), token, JSON);
                }
                private static void accept(Store store, com.opencqrs.framework.command.Command command, Map<String, ?> meta) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("payload", Map.of());
                    data.put(Write.META, new LinkedHashMap<>(meta));
                    store.append(List.of(Map.of("source", "https://t.io", "subject", command.getSubject(),
                            "type", "io.t.accepted", "data", data)), List.of());
                }
                public static void wire(Store store, List<String> sent) {
                    com.opencqrs.framework.command.CommandRouter.handler = (command, meta) -> {
                        accept(store, command, meta);
                        sent.add(command.getSubject());
                        return null;
                    };
                }
                /** Records what reaches the router, holding the reaction whose causation ends this way until the gate opens. */
                public static void hold(Store store, String held, List<String> handled, java.util.concurrent.CountDownLatch gate) {
                    com.opencqrs.framework.command.CommandRouter.handler = (command, meta) -> {
                        String causation = String.valueOf(meta.get(Write.CAUSATION));
                        if (causation.endsWith(held)) {
                            try {
                                gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                throw new Failure.Stopped("stopped at the gate");
                            }
                        }
                        accept(store, command, meta);
                        handled.add(command.getSubject() + " <- " + causation);
                        return null;
                    };
                }
                /** Answers each send as the mode says: a lost race, a domain refusal, a refusal of the command itself, or accept. */
                public static void answer(Store store, List<String> attempts, java.util.concurrent.atomic.AtomicReference<String> mode) {
                    com.opencqrs.framework.command.CommandRouter.handler = (command, meta) -> {
                        attempts.add(command.getSubject());
                        switch (mode.get()) {
                            case "race" -> throw new com.opencqrs.framework.client.ConcurrencyException("concurrency error",
                                    new com.opencqrs.esdb.client.ClientException.HttpException.HttpClientException(
                                            "HTTP client request error: Failure[statusCode=409, error=state conflict: /preconditions/0]", 409));
                            case "refuse" -> throw new IllegalTransitionException("block-reader", "blocked");
                            case "schema" -> throw new com.opencqrs.framework.client.ConcurrencyException("concurrency error",
                                    new com.opencqrs.esdb.client.ClientException.HttpException.HttpClientException(
                                            "HTTP client request error: Failure[statusCode=409, error=schema conflict: payload]", 409));
                            default -> accept(store, command, meta);
                        }
                        return null;
                    };
                }
                public static void failWithABug(List<String> attempts) {
                    com.opencqrs.framework.command.CommandRouter.handler = (command, meta) -> {
                        attempts.add(command.getSubject());
                        throw new IllegalArgumentException("no handler takes this command");
                    };
                }
                public static Thread run(Subscription.Definition policy, Store store, com.mongodb.client.MongoDatabase database) {
                    Subscription subscription = new Subscription(policy, store, new Registry(database), new Cursor(database));
                    return Thread.ofPlatform().daemon().start(() -> {
                        try {
                            subscription.run();
                        } catch (InterruptedException stopped) {
                            // the worker stops
                        }
                    });
                }
                public static Long append(Store store, String subject, String type, Map<String, Object> payload) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("payload", payload);
                    data.put(Write.META, Map.of());
                    store.append(List.of(Map.of("source", "https://t.io", "subject", subject, "type", type, "data", data)), List.of());
                    return store.head();
                }
            }
            """;

    private static String url;
    private static MongoClient client;
    private static MongoDatabase database;
    private static InMemoryJava app;
    private static Object store;
    private final List<Thread> running = new ArrayList<>();

    @BeforeAll
    static void start() {
        url = Containers.esdb(ESDB, ESDB_PORT);
        client = MongoClients.create(Containers.mongo(MONGO, MONGO_PORT));
        database = client.getDatabase("policies");
        app = compile();
        app.call("app.library.support.Probe", "install");
        store = app.call("app.library.support.Probe", "store", url, Containers.ESDB_TOKEN);
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        Containers.remove(ESDB);
        Containers.remove(MONGO);
    }

    @BeforeEach
    void freshStatus() {
        database.drop();
    }

    @AfterEach
    void stopRunners() throws InterruptedException {
        for (Thread thread : running) {
            thread.interrupt();
            thread.join(5_000);
        }
        running.clear();
    }

    private static Map<String, String> library(OpenCqrsAdapter adapter) {
        return RuntimeHarness.library(adapter);
    }

    private static InMemoryJava compile() {
        Map<String, String> files = library(new OpenCqrsAdapter());
        List<String> paths = List.of("write/fines/fine/events/FineChargedEvent", "write/members/reader/commands/BlockReaderCommand",
                "write/circulation/copy/events/CopyCheckedOutEvent", "write/circulation/loan/commands/OpenLoanCommand",
                "policies/BlockOnFeePolicy", "policies/OpenLoanOnCheckOutPolicy", "support/Write", "support/Reaction",
                "support/Failure", "support/Store", "support/Subscription", "support/Registry", "support/Cursor", "support/Worker", "support/Roles",
                "support/MalformedSubject", "support/DomainRuleException", "support/IllegalTransitionException",
                "support/GuardViolationException", "support/BoundaryViolationException", "support/Telemetry", "support/SubscriptionIds");
        Map<String, String> sources = new LinkedHashMap<>();
        for (String path : paths) {
            String file = files.get("src/main/java/app/library/" + path + ".java");
            assertThat(file).as(path).isNotNull();
            sources.put("app.library." + path.replace('/', '.'), file);
        }
        sources.put("app.library.support.Probe", PROBE);
        sources.put("com.opencqrs.framework.command.Command", RuntimeHarness.COMMAND);
        sources.put("com.opencqrs.framework.command.CommandRouter", ROUTER);
        sources.put("com.opencqrs.esdb.client.ClientException", RuntimeHarness.CLIENT_EXCEPTION);
        sources.put("com.opencqrs.esdb.client.eventql.EventQuery", RuntimeHarness.EVENT_QUERY);
        sources.put("com.opencqrs.esdb.client.Precondition", RuntimeHarness.PRECONDITION);
        sources.put("com.opencqrs.framework.client.ConcurrencyException", RuntimeHarness.CONCURRENCY);
        sources.put("com.opencqrs.framework.command.CommandSubjectAlreadyExistsException", RuntimeHarness.ALREADY_EXISTS);
        sources.put("org.slf4j.Logger", RuntimeHarness.SLF4J_LOGGER);
        sources.put("org.slf4j.LoggerFactory", RuntimeHarness.SLF4J_FACTORY);
        return InMemoryJava.compile(sources);
    }

    private Object policy(String type) throws Exception {
        Object router = app.type("com.opencqrs.framework.command.CommandRouter").getConstructor().newInstance();
        return app.type("app.library.policies." + type).getConstructors()[0].newInstance(router, store);
    }

    private Thread run(Object policy) {
        Thread thread = (Thread) app.call("app.library.support.Probe", "run", policy, store, database);
        running.add(thread);
        return thread;
    }

    private static long fineCharged(int n, String reader) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", "fine-" + n);
        payload.put("readerId", reader);
        payload.put("loanId", "loan-" + n);
        payload.put("amount", 5L);
        payload.put("status", "open");
        return (Long) app.call("app.library.support.Probe", "append", store, "/fine/fine-" + n, "library.fine.fine-charged",
                payload);
    }

    private static long copyCheckedOut(int n, String copy) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", copy);
        payload.put("title", "A title");
        payload.put("readerId", "reader-" + n);
        payload.put("email", "reader@example.org");
        payload.put("dueAt", "2026-01-15");
        payload.put("remindAt", "2026-01-12");
        payload.put("status", "out");
        return (Long) app.call("app.library.support.Probe", "append", store, "/copy/" + copy, "library.copy.copy-checked-out",
                payload);
    }

    private static long marker(String subject) {
        return (Long) app.call("app.library.support.Probe", "append", store, subject, "io.t.marker", new LinkedHashMap<>());
    }

    private static Long cursor(String id) {
        Document document = database.getCollection("subscriptions").find(new Document("_id", id)).first();
        return document == null || document.get("position") == null ? null : ((Number) document.get("position")).longValue();
    }

    private static void await(Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.call() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    /** Catches a policy whose mutate goes out twice when a restart reads events again after a lagging cursor. */
    @Test
    void aRestartWithALaggingCursorSendsNoPolicyCommandTwice() throws Exception {
        List<String> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
        app.call("app.library.support.Probe", "wire", store, sent);
        long before = marker("/marker/1");
        long last = 0;
        for (int n = 1; n <= 20; n++) {
            last = fineCharged(n, "reader-" + n);
        }
        Thread first = run(policy("BlockOnFeePolicy"));
        await(() -> sent.size() == 20);
        assertThat(sent).as("the first process sends each reaction").hasSize(20);
        first.interrupt();
        first.join(5_000);

        // The cursor lags behind the batch: the restarted process reads it again, then new events.
        database.getCollection("subscriptions").updateOne(new Document("_id", "policy_block_on_fee_1"),
                new Document("$set", new Document("position", before)));
        for (int n = 21; n <= 30; n++) {
            last = fineCharged(n, "reader-" + n);
        }
        run(policy("BlockOnFeePolicy"));
        long end = last;
        await(() -> cursor("policy_block_on_fee_1") != null && cursor("policy_block_on_fee_1") >= end);

        List<String> expected = new ArrayList<>();
        for (int n = 1; n <= 30; n++) {
            expected.add("/reader/reader-" + n);
        }
        assertThat(sent).as("every block-reader exactly once").containsExactlyInAnyOrderElementsOf(expected);
    }

    /** Catches a create with a minted subject sent again on a replay: its id must come from the event, its marker be found. */
    @Test
    void aReplayedEventMintsTheSameSubjectAndCreatesItOnce() throws Exception {
        List<String> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
        app.call("app.library.support.Probe", "wire", store, sent);
        long before = marker("/marker/2");
        for (int n = 1; n <= 10; n++) {
            copyCheckedOut(n, "replay-copy-" + n);
        }
        Thread first = run(policy("OpenLoanOnCheckOutPolicy"));
        await(() -> sent.size() == 10);
        assertThat(sent).as("one loan per check-out").hasSize(10).doesNotHaveDuplicates();
        first.interrupt();
        first.join(5_000);

        database.getCollection("subscriptions").updateOne(new Document("_id", "policy_open_loan_on_check_out_1"),
                new Document("$set", new Document("position", before)));
        long last = 0;
        for (int n = 11; n <= 12; n++) {
            last = copyCheckedOut(n, "replay-copy-" + n);
        }
        run(policy("OpenLoanOnCheckOutPolicy"));
        long end = last;
        await(() -> cursor("policy_open_loan_on_check_out_1") != null && cursor("policy_open_loan_on_check_out_1") >= end);

        assertThat(sent).as("every open-loan exactly once").hasSize(12).doesNotHaveDuplicates();
    }

    /** Catches a causation looked for under another key than the one the app's marshaller writes: nothing was ever found. */
    @Test
    void theCausationIsReadWhereTheMarshallerWritesIt() {
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            Map<String, String> files = library(adapter);
            assertThat(files.get("src/main/java/app/library/config/NimbusEventDataMarshaller.java")).contains("Write.META");
            assertThat(files.get("src/main/java/app/library/support/Write.java"))
                    .contains("public static final String META = \"nimbusMeta\";")
                    .contains("data.get(META) instanceof Map<?, ?> meta && causation.equals(meta.get(CAUSATION))");
            assertThat(files.get("src/main/resources/application.properties"))
                    .contains("opencqrs.metadata.propagation.keys=causation");
            assertThat(files.get("src/main/java/app/library/policies/BlockOnFeePolicy.java"))
                    .contains("Write.replayed(this::events, toSend.getSubject(), causation)")
                    .doesNotContain("\"metadata\"");
        }
        assertThat(library(new OpenCqrsPostgresAdapter()).get("src/main/java/app/library/policies/BlockOnFeePolicy.java"))
                .as("the policy is the same on both stores")
                .isEqualTo(library(new OpenCqrsAdapter()).get("src/main/java/app/library/policies/BlockOnFeePolicy.java"));
    }

    /** Catches reactions ordered by the subject that raised the event: two fines of one reader reached it out of order. */
    @Test
    void reactionsOnOneTargetKeepStreamOrderWhicheverSubjectRaisedThem() throws Exception {
        List<String> handled = new java.util.concurrent.CopyOnWriteArrayList<>();
        CountDownLatch gate = new CountDownLatch(1);
        long one = fineCharged(101, "reader-x");
        long two = fineCharged(102, "reader-x");
        long three = fineCharged(103, "reader-y");
        app.call("app.library.support.Probe", "hold", store, ":" + one + ":0", handled, gate);
        String id = "policy_block_on_fee_1";
        run(policy("BlockOnFeePolicy"));

        await(() -> handled.contains("/reader/reader-y <- " + id + ":" + three + ":0"));
        Thread.sleep(150);
        assertThat(handled).as("reader-x waits for its first fine, reader-y does not")
                .containsExactly("/reader/reader-y <- " + id + ":" + three + ":0");

        gate.countDown();
        await(() -> handled.size() == 3);
        assertThat(handled).containsExactly(
                "/reader/reader-y <- " + id + ":" + three + ":0",
                "/reader/reader-x <- " + id + ":" + one + ":0",
                "/reader/reader-x <- " + id + ":" + two + ":0");
    }

    /** Catches a create with a minted subject on one shared lane: a slow check-out of one copy held every other copy's loan. */
    @Test
    void aPolicyThatMintsItsTargetRunsItsSourcesInParallel() throws Exception {
        List<String> handled = new java.util.concurrent.CopyOnWriteArrayList<>();
        CountDownLatch gate = new CountDownLatch(1);
        long one = copyCheckedOut(1, "lane-copy-a");
        long two = copyCheckedOut(2, "lane-copy-a");
        long three = copyCheckedOut(3, "lane-copy-b");
        app.call("app.library.support.Probe", "hold", store, ":" + one + ":0", handled, gate);
        String id = "policy_open_loan_on_check_out_1";
        run(policy("OpenLoanOnCheckOutPolicy"));

        await(() -> handled.size() == 1);
        Thread.sleep(150);
        assertThat(causations(handled)).as("copy-b does not wait for copy-a, copy-a keeps its order")
                .containsExactly(id + ":" + three + ":0");

        gate.countDown();
        await(() -> handled.size() == 3);
        assertThat(causations(handled)).containsExactly(id + ":" + three + ":0", id + ":" + one + ":0", id + ":" + two + ":0");
        assertThat(handled.stream().map(entry -> entry.substring(0, entry.indexOf(" <- "))).distinct())
                .as("each event opens a loan of its own").hasSize(3).allMatch(subject -> subject.startsWith("/loan/"));
    }

    private static List<String> causations(List<String> handled) {
        return handled.stream().map(entry -> entry.substring(entry.indexOf(" <- ") + 4)).toList();
    }

    /** Catches a bug of the send read as a domain refusal: the policy logged it and went on past the event. */
    @Test
    void aSendThatFailsWithABugHaltsThePolicyOnItsEvent() throws Exception {
        List<String> attempts = new java.util.concurrent.CopyOnWriteArrayList<>();
        app.call("app.library.support.Probe", "failWithABug", attempts);
        // A cursor of its own before the event: neither earlier tests' events nor the first save's timing decide the start.
        long before = marker("/marker/bug");
        long fine = fineCharged(201, "reader-bug");
        startAfter(before);
        run(policy("BlockOnFeePolicy"));

        await(() -> {
            Document status = database.getCollection("subscriptions").find(new Document("_id", "policy_block_on_fee_1")).first();
            return status != null && "halted".equals(status.getString("state"));
        });
        Document status = database.getCollection("subscriptions").find(new Document("_id", "policy_block_on_fee_1")).first();
        assertThat(status.getString("state")).isEqualTo("halted");
        assertThat(status.getString("event_id")).isEqualTo(String.valueOf(fine));
        assertThat(status.getString("error")).isEqualTo("IllegalArgumentException: no handler takes this command");
        assertThat(status.getInteger("attempts")).isEqualTo(3);
        assertThat(attempts).as("tried three times, never dropped").hasSize(3);
        assertThat(cursor("policy_block_on_fee_1")).as("the cursor stops before it").isEqualTo(before);
    }

    private Document policyStatus() {
        return database.getCollection("subscriptions").find(new Document("_id", "policy_block_on_fee_1")).first();
    }

    // The cursor starts right before this test's event, so earlier tests' events on the shared store stay out of it.
    private static void startAfter(long position) {
        database.getCollection("subscriptions").insertOne(new Document("_id", "policy_block_on_fee_1").append("id", "policy_block_on_fee_1")
                .append("state", "running").append("attempts", 0).append("position", position));
    }

    // Lets the store take this test's commands, so later tests on the shared store find each fine already answered.
    private void settle(java.util.concurrent.atomic.AtomicReference<String> answer, long before, long fine) throws Exception {
        for (Thread thread : running) {
            thread.interrupt();
            thread.join(5_000);
        }
        answer.set("accept");
        database.getCollection("subscriptions").deleteMany(new Document());
        startAfter(before);
        run(policy("BlockOnFeePolicy"));
        await(() -> cursor("policy_block_on_fee_1") != null && cursor("policy_block_on_fee_1") >= fine);
    }

    private java.util.concurrent.atomic.AtomicReference<String> answering(List<String> attempts, String mode) {
        java.util.concurrent.atomic.AtomicReference<String> answer = new java.util.concurrent.atomic.AtomicReference<>(mode);
        app.call("app.library.support.Probe", "answer", store, attempts, answer);
        return answer;
    }

    /** Catches a lost race counted towards a halt: the policy retries it while it lasts, then sends once it goes through. */
    @Test
    void aLostRaceIsRetriedAndNeverCounted() throws Exception {
        List<String> attempts = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicReference<String> answer = answering(attempts, "race");
        startAfter(marker("/marker/301"));
        long fine = fineCharged(301, "reader-race");
        run(policy("BlockOnFeePolicy"));

        await(() -> attempts.size() >= 5);
        assertThat(attempts.size()).as("more tries than a halt would allow").isGreaterThanOrEqualTo(5);
        assertThat(policyStatus() == null ? null : policyStatus().getString("state")).isNotEqualTo("halted");

        answer.set("accept");
        await(() -> cursor("policy_block_on_fee_1") != null && cursor("policy_block_on_fee_1") >= fine);
        assertThat(cursor("policy_block_on_fee_1")).isGreaterThanOrEqualTo(fine);
        assertThat(policyStatus().getString("state")).isEqualTo("running");
    }

    /** Catches a domain refusal retried or halted on: the domain said no, so it is sent once and the event is done. */
    @Test
    void aDomainRefusalIsSentOnceAndTheReactionIsDone() throws Exception {
        List<String> attempts = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicReference<String> answer = answering(attempts, "refuse");
        long before = marker("/marker/302");
        startAfter(before);
        long fine = fineCharged(302, "reader-refused");
        run(policy("BlockOnFeePolicy"));

        try {
            await(() -> cursor("policy_block_on_fee_1") != null && cursor("policy_block_on_fee_1") >= fine);
            Thread.sleep(200);
            assertThat(attempts).as("sent exactly once").containsExactly("/reader/reader-refused");
            assertThat(policyStatus().getString("state")).isEqualTo("running");
        } finally {
            settle(answer, before, fine);
        }
    }

    /** Catches a refusal of the command itself taken as the domain's answer: it is tried three times, then the policy halts on it. */
    @Test
    void aRefusalOfTheCommandItselfIsSentThreeTimesThenHalts() throws Exception {
        List<String> attempts = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicReference<String> answer = answering(attempts, "schema");
        long before = marker("/marker/303");
        startAfter(before);
        long fine = fineCharged(303, "reader-schema");
        run(policy("BlockOnFeePolicy"));

        try {
            await(() -> policyStatus() != null && "halted".equals(policyStatus().getString("state")));
            Thread.sleep(200);
            assertThat(attempts).as("never a fourth send").hasSize(3);
            assertThat(policyStatus().getString("event_id")).isEqualTo(String.valueOf(fine));
            assertThat(policyStatus().getInteger("attempts")).isEqualTo(3);
            assertThat(policyStatus().getString("error")).as("the halt tells a schema conflict from a lost race")
                    .contains("schema conflict");
        } finally {
            settle(answer, before, fine);
        }
    }
}
