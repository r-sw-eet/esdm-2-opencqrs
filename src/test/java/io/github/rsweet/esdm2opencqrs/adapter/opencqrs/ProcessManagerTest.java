package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The emitted process managers (trials, library) on the real MongoTemplate against a real Mongo, sending their
 * commands through a stand-in router that stores each accepted command's event in a real EventSourcingDB.
 */
class ProcessManagerTest {

    private static final String ESDB = "w3-opencqrs-t-esdb";
    private static final String MONGO = "w3-opencqrs-t-mongo";
    private static final int ESDB_PORT = 18870;
    private static final int MONGO_PORT = 18871;
    private static final Instant LONG_AGO = Instant.parse("2020-01-01T00:00:00Z");

    private static final String ROUTER = """
            package com.opencqrs.framework.command;
            public class CommandRouter {
                public static volatile java.util.function.BiFunction<Command, java.util.Map<String, ?>, Object> handler =
                        (command, meta) -> null;
                public <R> R send(Command command) { return send(command, java.util.Map.of()); }
                @SuppressWarnings("unchecked")
                public <R> R send(Command command, java.util.Map<String, ?> metaData) {
                    return (R) handler.apply(command, metaData);
                }
            }
            """;

    /** The real template, with a write that never lands (the process died first) and a count of reads. */
    private static final String MONGO_TEMPLATE = """
            package t.drive;
            import java.util.List;
            import java.util.function.Predicate;
            import org.bson.Document;
            import org.springframework.data.mongodb.core.MongoTemplate;
            import org.springframework.data.mongodb.core.query.Query;
            public class CrashingMongo extends MongoTemplate {
                public volatile Predicate<Document> crashOn = doc -> false;
                public final java.util.concurrent.atomic.AtomicInteger finds = new java.util.concurrent.atomic.AtomicInteger();
                public CrashingMongo(com.mongodb.client.MongoClient client, String database) {
                    super(client, database);
                }
                @Override
                public <T> T save(T object, String collection) {
                    if (object instanceof Document doc && crashOn.test(doc)) {
                        throw new IllegalStateException("the process died before this write");
                    }
                    return super.save(object, collection);
                }
                @Override
                public <T> List<T> find(Query query, Class<T> type, String collection) {
                    finds.incrementAndGet();
                    return super.find(query, type, collection);
                }
            }
            """;

    private static final String PROBE = """
            package app.EXAMPLE.support;
            import java.util.*;
            public final class PmProbe {
                public static final List<Object> SENT = new java.util.concurrent.CopyOnWriteArrayList<>();
                public static final List<Long> SENT_AT = new java.util.concurrent.CopyOnWriteArrayList<>();
                public static volatile String mode = "accept";
                public static final java.util.concurrent.atomic.AtomicInteger ATTEMPTS = new java.util.concurrent.atomic.AtomicInteger();
                public static void route(Store store) {
                    com.opencqrs.framework.command.CommandRouter.handler = (command, meta) -> {
                        ATTEMPTS.incrementAndGet();
                        switch (mode) {
                            case "race" -> throw new com.opencqrs.framework.client.ConcurrencyException("concurrency error",
                                    new com.opencqrs.esdb.client.ClientException.HttpException.HttpClientException(
                                            "HTTP client request error: Failure[statusCode=409, error=state conflict: /preconditions/0]", 409));
                            case "refuse" -> throw new IllegalTransitionException("move-to-free-plan", "free");
                            case "schema" -> throw new com.opencqrs.framework.client.ConcurrencyException("concurrency error",
                                    new com.opencqrs.esdb.client.ClientException.HttpException.HttpClientException(
                                            "HTTP client request error: Failure[statusCode=409, error=schema conflict: payload]", 409));
                            case "bug" -> throw new IllegalArgumentException("no handler takes this command");
                            default -> {
                                Map<String, Object> data = new LinkedHashMap<>();
                                data.put("payload", Map.of());
                                data.put("nimbusMeta", new LinkedHashMap<>(meta));
                                store.append(List.of(Map.of("source", "https://t.io", "subject", command.getSubject(),
                                        "type", "io.t.accepted", "data", data)), List.of());
                                SENT_AT.add(System.currentTimeMillis());
                                SENT.add(command);
                            }
                        }
                        return null;
                    };
                }
                public static Store store(String url, String token) {
                    return new Store(java.net.URI.create(url), token, tools.jackson.databind.json.JsonMapper.builder().build());
                }
                public static Registry registry(com.mongodb.client.MongoDatabase database) {
                    return new Registry(database);
                }
                // The lists /health renders, as the app's JSON mapper writes them.
                public static String health(Registry registry) {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("haltedSubscriptions", registry.halted());
                    body.put("haltedProcesses", registry.haltedProcesses());
                    return tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(body);
                }
                public static Subscription.Event raw(String id, String type, String subject, java.time.Instant time) {
                    return new Subscription.Event(id, type, subject, time, Map.of());
                }
                public static void noPauses() {
                    Failure.pause = millis -> {};
                }
            }
            """;

    private static String url;
    private static MongoClient client;
    private static MongoDatabase database;
    private static final Map<String, InMemoryJava> apps = new LinkedHashMap<>();

    @BeforeAll
    static void start() {
        url = Containers.esdb(ESDB, ESDB_PORT);
        client = MongoClients.create(Containers.mongo(MONGO, MONGO_PORT));
        database = client.getDatabase("pm");
        apps.put("trials", compile("trials", "TrialExpiryProcessManager"));
        apps.put("library", compile("library", "LoanWatchProcessManager"));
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
    void freshStore() throws Exception {
        database.drop();
        for (Map.Entry<String, InMemoryJava> app : apps.entrySet()) {
            Class<?> probe = app.getValue().type("app." + app.getKey() + ".support.PmProbe");
            ((List<?>) probe.getField("SENT").get(null)).clear();
            ((List<?>) probe.getField("SENT_AT").get(null)).clear();
            probe.getField("mode").set(null, "accept");
            ((AtomicInteger) probe.getField("ATTEMPTS").get(null)).set(0);
        }
    }

    /** One example's process manager with the events, commands and runtime it needs, on the real Mongo template. */
    private static InMemoryJava compile(String example, String manager) {
        Map<String, Object> options = new LinkedHashMap<>();
        Path wiring = Path.of("examples", example, "external-systems");
        if (wiring.toFile().isDirectory()) {
            options.put("wiring", io.github.rsweet.esdm2opencqrs.model.Wiring.load(wiring));
        }
        Map<String, String> files = new OpenCqrsAdapter()
                .generate(ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", example, "model"))), options)
                .files();
        List<String> support = List.of("Dyn", "Text", "Worker", "Write", "Reaction", "Registry", "Store", "Subscription", "Failure",
                "Roles", "MalformedSubject", "DomainRuleException", "IllegalTransitionException", "GuardViolationException",
                "BoundaryViolationException", "Errors", "Ops", "Cursor", "Telemetry", "SubscriptionIds");
        Map<String, String> sources = new LinkedHashMap<>();
        files.forEach((path, code) -> {
            String prefix = "src/main/java/app/" + example + "/";
            if (!path.startsWith(prefix) || !path.endsWith(".java")) {
                return;
            }
            String name = path.substring(prefix.length(), path.length() - ".java".length());
            boolean wanted = path.contains("/events/") || path.contains("/commands/") || name.equals("processes/" + manager)
                    || (name.startsWith("support/") && support.contains(name.substring("support/".length())));
            if (wanted) {
                sources.put(("app/" + example + "/" + name).replace('/', '.'), code);
            }
        });
        sources.put("app." + example + ".support.PmProbe", PROBE.replace("EXAMPLE", example));
        sources.put("t.drive.CrashingMongo", MONGO_TEMPLATE);
        sources.put("com.opencqrs.framework.command.CommandRouter", ROUTER);
        sources.put("com.opencqrs.framework.command.Command", RuntimeHarness.COMMAND);
        sources.put("com.opencqrs.framework.client.ConcurrencyException", RuntimeHarness.CONCURRENCY);
        sources.put("com.opencqrs.framework.command.CommandSubjectAlreadyExistsException", RuntimeHarness.ALREADY_EXISTS);
        sources.put("com.opencqrs.esdb.client.ClientException", RuntimeHarness.CLIENT_EXCEPTION);
        sources.put("com.opencqrs.esdb.client.eventql.EventQuery", RuntimeHarness.EVENT_QUERY);
        sources.put("com.opencqrs.esdb.client.Precondition", RuntimeHarness.PRECONDITION);
        sources.put("org.slf4j.Logger", RuntimeHarness.SLF4J_LOGGER);
        sources.put("org.slf4j.LoggerFactory", RuntimeHarness.SLF4J_FACTORY);
        InMemoryJava app = InMemoryJava.compile(sources);
        app.call("app." + example + ".support.PmProbe", "noPauses");
        return app;
    }

    /** An emitted process manager; its poll only runs once {@link #boot} started it. */
    private record Pm(InMemoryJava app, Object mongo, Object manager, String example, String type) {

        static Pm start(String example, String type) throws Exception {
            InMemoryJava app = apps.get(example);
            Object mongo = app.type("t.drive.CrashingMongo").getConstructor(MongoClient.class, String.class)
                    .newInstance(client, database.getName());
            app.call("app." + example + ".support.PmProbe", "route", store(app, example));
            return new Pm(app, mongo, manager(app, mongo, example, type), example, type);
        }

        static Pm trials() throws Exception {
            return start("trials", "TrialExpiryProcessManager");
        }

        static Pm library() throws Exception {
            return start("library", "LoanWatchProcessManager");
        }

        private static Object store(InMemoryJava app, String example) {
            return app.call("app." + example + ".support.PmProbe", "store", url, Containers.ESDB_TOKEN);
        }

        private static Object manager(InMemoryJava app, Object mongo, String example, String type) throws Exception {
            Object router = app.type("com.opencqrs.framework.command.CommandRouter").getConstructor().newInstance();
            Object registry = app.call("app." + example + ".support.PmProbe", "registry", database);
            return app.type("app." + example + ".processes." + type).getConstructors()[0]
                    .newInstance(mongo, router, store(app, example), registry);
        }

        /** A second process on the same stores, as after a restart. */
        Pm restarted() throws Exception {
            return new Pm(app, mongo, manager(app, mongo, example, type), example, type);
        }

        String collection() throws Exception {
            return (String) manager.getClass().getField("COLLECTION").get(null);
        }

        Document doc(String key) throws Exception {
            return database.getCollection(collection()).find(new Document("_id", key)).first();
        }

        @SuppressWarnings("unchecked")
        List<Object> outbox(String key) throws Exception {
            return (List<Object>) doc(key).get("outbox");
        }

        List<Long> inbox(String key) throws Exception {
            return database.getCollection(collection() + "_inbox").find(new Document("instance", key))
                    .map(d -> ((Number) d.get("position")).longValue()).into(new java.util.ArrayList<>());
        }

        void dieBeforeTheOutboxIsCleared(boolean die) throws Exception {
            java.util.function.Predicate<Document> emptied =
                    doc -> die && doc.get("outbox") instanceof List<?> outbox && outbox.isEmpty();
            mongo.getClass().getField("crashOn").set(mongo, emptied);
        }

        /** One event of the feed, handled the way the subscription's lane hands it over. */
        void feed(String eventType, String wireType, String position, Instant at, Map<String, Object> fields) throws Exception {
            Class<?> type = app.type(eventClass(eventType));
            var components = type.getRecordComponents();
            Object[] values = new Object[components.length];
            for (int i = 0; i < components.length; i++) {
                values[i] = fields.get(components[i].getName());
            }
            Object event = type.getDeclaredConstructors()[0].newInstance(values);
            Object raw = app.call("app." + example + ".support.PmProbe", "raw", position, wireType, "/x", at);
            invoke("handle", event, raw);
        }

        private String eventClass(String simple) {
            return example.equals("trials") ? "app.trials.write.billing.account.events." + simple
                    : "app.library.write.circulation.loan.events." + simple;
        }

        void trialStarted(String id, String position) throws Exception {
            trialStarted(id, position, LONG_AGO);
        }

        void trialStarted(String id, String position, Instant at) throws Exception {
            feed("TrialStartedEvent", "trials.account.trial-started", position, at,
                    Map.of("id", id, "plan", "pro", "paid", true));
        }

        Object invoke(String name, Object... arguments) throws Exception {
            for (Method method : manager.getClass().getMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == arguments.length) {
                    try {
                        return method.invoke(manager, arguments);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        if (e.getCause() instanceof Exception cause) {
                            throw cause;
                        }
                        throw new AssertionError(e.getCause());
                    }
                }
            }
            throw new AssertionError("no method " + name);
        }

        void tick() throws Exception {
            invoke("tick", System.currentTimeMillis());
        }

        void boot() throws Exception {
            invoke("afterPropertiesSet");
        }

        void shutdown() throws Exception {
            invoke("destroy");
        }

        void forgetBackoff() throws Exception {
            var backoff = manager.getClass().getDeclaredField("backoff");
            backoff.setAccessible(true);
            ((Map<?, ?>) backoff.get(manager)).clear();
        }

        int finds() throws Exception {
            return ((AtomicInteger) mongo.getClass().getField("finds").get(mongo)).get();
        }

        long nextPoll() throws Exception {
            var due = manager.getClass().getDeclaredField("wakeDue");
            due.setAccessible(true);
            return (long) due.get(manager);
        }

        void mode(String mode) throws Exception {
            app.type("app." + example + ".support.PmProbe").getField("mode").set(null, mode);
        }

        @SuppressWarnings("unchecked")
        List<Object> sent() throws Exception {
            return (List<Object>) app.type("app." + example + ".support.PmProbe").getField("SENT").get(null);
        }

        @SuppressWarnings("unchecked")
        List<Long> sentAt() throws Exception {
            return (List<Long>) app.type("app." + example + ".support.PmProbe").getField("SENT_AT").get(null);
        }

        String haltedProcesses() throws Exception {
            return invoke("haltedInstances").toString();
        }

        int attempts() throws Exception {
            return ((AtomicInteger) app.type("app." + example + ".support.PmProbe").getField("ATTEMPTS").get(null)).get();
        }

        Document halt(String key) throws Exception {
            return (Document) doc(key).get("halted");
        }
    }

    private static void await(Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.call() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
    }

    // ---- the outbox: a lost race waits, a refusal is final, a bug halts the instance -------------

    /** Catches the old drain: five lost races, then the command was logged as rejected and the outbox cleared. */
    @Test
    void aProcessManagerKeepsALostRaceInItsOutboxUntilItGoesThrough() throws Exception {
        Pm trials = Pm.trials();
        trials.mode("race");
        trials.trialStarted("a1", "1");
        trials.tick();

        assertThat(trials.outbox("a1")).hasSize(1);
        assertThat(trials.doc("a1").get("halted")).isNull();
        assertThat(trials.sent()).isEmpty();
        assertThat(trials.doc("a1").get("failures")).as("a lost race is never counted").isIn(null, 0);

        trials.mode("accept");
        trials.tick();
        assertThat(trials.outbox("a1")).as("an owed command waits for its backoff").hasSize(1);

        trials.forgetBackoff();
        trials.tick();
        assertThat(trials.outbox("a1")).isEmpty();
        assertThat(trials.sent()).singleElement().asString().startsWith("MoveToFreePlanCommand[id=a1");
    }

    /** Catches an outbox that paced its retries apart from the family's: 1002 section 1 says 500 ms doubling to 30 s. */
    @Test
    void anOwedCommandWaitsTheFamilyPaceBeforeItIsSentAgain() throws Exception {
        Pm trials = Pm.trials();
        var pace = trials.manager().getClass().getDeclaredMethod("backoffMillis", long.class);
        pace.setAccessible(true);
        assertThat(List.of(1L, 2L, 3L, 7L, 40L)).extracting(failures -> {
            try {
                return pace.invoke(null, failures);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }).containsExactly(500L, 1_000L, 2_000L, 30_000L, 30_000L);
    }

    /** Catches an engine that runs more instances at once than the family's engine (nimbus `MAX_DISPATCHES`). */
    @Test
    void theEngineRunsAtMostEightInstancesAtOnce() throws Exception {
        var limit = Pm.trials().manager().getClass().getDeclaredField("MAX_DISPATCHES");
        limit.setAccessible(true);
        assertThat(limit.get(null)).isEqualTo(8);
    }

    private int sendUntilSettled(Pm pm, String key) throws Exception {
        for (int tick = 0; tick < 6; tick++) {
            pm.forgetBackoff();
            pm.tick();
        }
        return pm.attempts();
    }

    /** Catches a lost race counted towards a halt: it is retried while it lasts and never counted. */
    @Test
    void aLostRaceIsRetriedAndNeverCounted() throws Exception {
        Pm trials = Pm.trials();
        trials.mode("race");
        trials.trialStarted("r1", "1");
        assertThat(sendUntilSettled(trials, "r1")).as("tried on every tick").isGreaterThanOrEqualTo(4);
        assertThat(trials.halt("r1")).isNull();
        assertThat(trials.outbox("r1")).as("kept for the next try").hasSize(1);

        trials.mode("accept");
        trials.forgetBackoff();
        trials.tick();
        assertThat(trials.sent()).singleElement().asString().startsWith("MoveToFreePlanCommand[id=r1");
        assertThat(trials.outbox("r1")).isEmpty();
    }

    /** Catches a domain refusal retried or halted on: the domain said no, so it is sent once and the reaction is done. */
    @Test
    void aDomainRefusalIsSentOnceAndTheReactionIsDone() throws Exception {
        Pm trials = Pm.trials();
        trials.mode("refuse");
        trials.trialStarted("d1", "1");
        assertThat(sendUntilSettled(trials, "d1")).as("sent exactly once").isEqualTo(1);
        assertThat(trials.halt("d1")).isNull();
        assertThat(trials.outbox("d1")).isEmpty();
            }

    /** Catches a refusal of the command itself dropped like a domain answer: it is tried three times, then the instance halts on it. */
    @Test
    void aRefusalOfTheCommandItselfIsSentThreeTimesThenHalts() throws Exception {
        Pm trials = Pm.trials();
        trials.mode("schema");
        trials.trialStarted("s1", "1");
        assertThat(sendUntilSettled(trials, "s1")).as("never a fourth send").isEqualTo(3);
        Document halted = trials.halt("s1");
        assertThat(halted).isNotNull();
        assertThat(halted.getInteger("attempts")).isEqualTo(3);
        assertThat(((Document) halted.get("command")).getString("type")).isEqualTo("move-to-free-plan");
        assertThat(trials.outbox("s1")).as("the halt keeps the command for a repair").hasSize(1);
        assertThat(halted.getString("error")).as("the halt tells a schema conflict from a lost race").contains("schema conflict");
    }

    /** Catches a failed reaction that skips its event or halts the whole feed instead of the one instance. */
    @Test
    void aReactionThatKeepsFailingHaltsItsInstanceOnlyAndKeepsItsEvents() throws Exception {
        Pm trials = Pm.trials();
        database.getCollection(trials.collection()).insertOne(new Document("_id", "broken").append("state", "not a map")
                .append("timers", new Document()).append("retired", false).append("position", 0L)
                .append("outbox", List.of()));

        trials.trialStarted("broken", "1");
        trials.trialStarted("b1", "2");

        Document halted = (Document) trials.doc("broken").get("halted");
        assertThat(halted.get("command")).as("an event halt names no command").isNull();
        assertThat(halted.get("event")).isEqualTo(new Document("id", "1").append("type", "trials.account.trial-started"));
        assertThat(halted.getInteger("attempts")).isEqualTo(3);
        assertThat(halted.getString("error")).contains("ClassCastException");
        assertThat(trials.doc("broken").get("position")).isEqualTo(0L);
        assertThat(trials.doc("b1").get("halted")).isNull();
        assertThat(trials.doc("b1").get("position")).isEqualTo(2L);

        trials.trialStarted("broken", "3");
        assertThat(trials.doc("broken").get("position")).as("a halted instance applies nothing more").isEqualTo(0L);
        assertThat(trials.inbox("broken")).as("its events wait in the durable inbox").containsExactly(1L, 3L);
        assertThat(trials.haltedProcesses()).contains("id=pm_trial_expiry_1, instance=broken, command=null, "
                + "event=EventRef[id=1, type=trials.account.trial-started]");
    }

    /**
     * Catches a halt or inbox held in memory, and a replay in arrival order: after a restart and ops skip-instance,
     * the parked events apply in feed order, none lost.
     */
    @Test
    void aHaltedInstanceReplaysItsInboxInFeedOrderAfterTheRepair() throws Exception {
        Pm library = Pm.library();
        library.feed("LoanOpenedEvent", "library.loan.loan-opened", "1", LONG_AGO, Map.of("id", "l1", "copyId", "copy-1",
                "readerId", "reader-1", "email", "r@example.org", "title", "A title", "dueAt", "2099-01-15T00:00:00Z",
                "remindAt", "2099-01-12T00:00:00Z", "status", "open"));
        library.feed("LoanRenewedEvent", "library.loan.loan-renewed", "2", LONG_AGO,
                Map.of("id", "l1", "dueAt", "2099-02-15T00:00:00Z", "remindAt", "not a time", "status", "open"));
        assertThat(((Document) library.doc("l1").get("halted")).get("event"))
                .isEqualTo(new Document("id", "2").append("type", "library.loan.loan-renewed"));

        Pm restarted = library.restarted();
        restarted.feed("LoanRenewedEvent", "library.loan.loan-renewed", "4", LONG_AGO,
                Map.of("id", "l1", "dueAt", "2099-04-15T00:00:00Z", "remindAt", "2099-04-12T00:00:00Z", "status", "open"));
        restarted.feed("HoldPlacedEvent", "library.loan.hold-placed", "3", LONG_AGO, Map.of("id", "l1", "heldFor", "reader-9"));
        assertThat(restarted.inbox("l1")).as("parked behind the halt after the restart").containsExactlyInAnyOrder(2L, 3L, 4L);
        assertThat(restarted.doc("l1").get("position")).isEqualTo(1L);

        int code = (int) restarted.app().call("app.library.support.Ops", "run", database,
                new String[] {"skip-instance", "pm_loan_watch_1", "l1", "2"});
        assertThat(code).isZero();
        restarted.tick();

        Document l1 = restarted.doc("l1");
        assertThat(l1.get("halted")).isNull();
        assertThat(l1.get("parked")).as("the inbox drained").isNull();
        assertThat(restarted.inbox("l1")).isEmpty();
        assertThat(l1.get("position")).isEqualTo(4L);
        Document state = (Document) l1.get("state");
        assertThat(state.getString("heldFor")).as("position 3 applied before 4, not dropped as old").isEqualTo("reader-9");
        assertThat(state.getString("deadline")).isEqualTo("2099-04-15T00:00:00Z");
    }

    /** Catches a send failure count kept in memory: each restart began at zero and the instance never halted. */
    @Test
    void aCommandThatKeepsFailingHaltsItsInstanceAcrossRestartsAndHealthShowsIt() throws Exception {
        Pm trials = Pm.trials();
        trials.mode("bug");
        trials.trialStarted("h1", "1");
        trials.tick();
        assertThat(trials.doc("h1").get("halted")).as("one failure is not a halt").isNull();
        assertThat(trials.doc("h1").get("failures")).isEqualTo(1);

        Pm second = trials.restarted();
        second.tick();
        second.mode("race");
        second.forgetBackoff();
        second.tick();
        assertThat(second.doc("h1").get("halted")).as("two failures and a lost race are not a halt").isNull();
        assertThat(second.outbox("h1")).hasSize(1);

        Pm third = second.restarted();
        third.mode("bug");
        third.tick();

        Document halted = (Document) third.doc("h1").get("halted");
        Document command = (Document) halted.get("command");
        assertThat(command.getString("id")).matches("trial-expiry:h1:[^:]+:0");
        assertThat(command.getString("type")).isEqualTo("move-to-free-plan");
        assertThat(halted.get("event")).as("a command halt names no event").isNull();
        assertThat(halted.getString("error")).isEqualTo("IllegalArgumentException: no handler takes this command");
        assertThat(halted.getInteger("attempts")).isEqualTo(3);
        assertThat(third.outbox("h1")).as("a halt keeps the command").hasSize(1);
                assertThat(third.haltedProcesses()).contains("id=pm_trial_expiry_1, instance=h1, command={id=trial-expiry:h1:");

        third.mode("accept");
        third.forgetBackoff();
        third.tick();
        assertThat(third.sent()).as("a halted instance sends nothing more").isEmpty();
        third.trialStarted("h2", "2");
        third.tick();
        assertThat(third.sent()).as("the other instances go on").singleElement().asString().startsWith("MoveToFreePlanCommand[id=h2");
    }

    // ---- exactly-once reactions: the outbox is at least once, the command's own event is the marker ----

    /** Catches an outbox command sent twice: the process died after the send, before the outbox write. */
    @Test
    void aCommandSentBeforeACrashIsNotSentAgain() throws Exception {
        Pm trials = Pm.trials();
        trials.trialStarted("c1", "1");
        trials.dieBeforeTheOutboxIsCleared(true);
        trials.tick();
        assertThat(trials.sent()).as("the timer fired and its command went out").hasSize(1);
        assertThat(trials.outbox("c1")).as("the write that clears the outbox never landed").hasSize(1);

        trials.dieBeforeTheOutboxIsCleared(false);
        Pm restarted = trials.restarted();
        restarted.tick();

        assertThat(restarted.sent()).as("the restarted process finds the command's event and does not send it").hasSize(1);
        assertThat(restarted.outbox("c1")).isEmpty();
            }

    private static String subject(Object command) throws Exception {
        return (String) command.getClass().getMethod("getSubject").invoke(command);
    }

    /** Catches a command id without its trigger: the second overdue event minted the first one's fine, which was refused. */
    @Test
    void everyTriggerMintsItsOwnAggregateAndAReplayMintsTheSameOne() throws Exception {
        Pm library = Pm.library();
        library.feed("LoanOpenedEvent", "library.loan.loan-opened", "1", LONG_AGO, Map.of("id", "l2", "copyId", "copy-1",
                "readerId", "reader-1", "email", "r@example.org", "title", "A title", "dueAt", "2099-01-15T00:00:00Z",
                "remindAt", "2099-01-12T00:00:00Z", "status", "open"));
        library.feed("LoanOverdueEvent", "library.loan.loan-overdue", "2", LONG_AGO, Map.of("id", "l2", "status", "overdue"));
        library.dieBeforeTheOutboxIsCleared(true);
        try {
            library.feed("LoanOverdueEvent", "library.loan.loan-overdue", "3", LONG_AGO, Map.of("id", "l2", "status", "overdue"));
        } catch (IllegalStateException died) {
            assertThat(died).hasMessage("the process died before this write");
        }

        assertThat(library.sent()).hasSize(2);
        String first = subject(library.sent().get(0));
        String second = subject(library.sent().get(1));
        assertThat(first).startsWith("/fine/");
        assertThat(second).as("each overdue event charges a fine of its own").startsWith("/fine/").isNotEqualTo(first);
        assertThat(java.util.UUID.fromString(first.substring("/fine/".length())).version()).isEqualTo(5);
        assertThat(((Map<?, ?>) library.outbox("l2").getFirst()).get("id")).isEqualTo("loan-watch:l2:3:0");

        library.dieBeforeTheOutboxIsCleared(false);
        Pm restarted = library.restarted();
        restarted.tick();

        assertThat(restarted.sent()).as("the replayed create finds its fine and is not sent again").hasSize(2);
        assertThat(restarted.outbox("l2")).isEmpty();
    }

    // ---- the poll: asleep until something is due ------------------------------------------------

    /** Catches a poll that only wakes for timers this process armed: one another worker stored waits a long safety poll. */
    @Test
    void aTimerAnotherWorkerStoredFiresWithinOneTickOfItsDueTime() throws Exception {
        Pm trials = Pm.trials();
        trials.boot();
        Pm other = trials.restarted();
        try {
            Thread.sleep(300);
            // The trial ends 3 s after the event, so this one is due in 0.6 s; the other worker never polls.
            other.trialStarted("s1", "1", Instant.now().minusMillis(2_400));
            long due = Instant.parse(trials.doc("s1").getString("nextDue")).toEpochMilli();

            await(() -> !trials.sent().isEmpty());

            assertThat(trials.sentAt().getFirst()).as("fired within one tick (250 ms) of its due time")
                    .isGreaterThanOrEqualTo(due).isLessThan(due + 1_000);
        } finally {
            trials.shutdown();
        }
    }

    /** Catches a timer that waits for the slow safety poll instead of firing when it is due. */
    @Test
    void aTimerArmedByTheFeedFiresWhenItIsDue() throws Exception {
        Pm trials = Pm.trials();
        trials.boot();
        try {
            trials.trialStarted("s2", "1", Instant.now().minusMillis(2_400));
            long due = Instant.parse(trials.doc("s2").getString("nextDue")).toEpochMilli();

            await(() -> !trials.sent().isEmpty());

            assertThat(trials.sent()).hasSize(1);
            long firedAt = trials.sentAt().getFirst();
            assertThat(firedAt).as("when it is due, not before and not a poll interval later")
                    .isGreaterThanOrEqualTo(due).isLessThan(due + 5_000);
        } finally {
            trials.shutdown();
        }
    }

    /** Catches a restart that forgets what the store still holds: a pending timer and an owed command. */
    @Test
    void aRestartedProcessManagerTakesUpStoredTimersAndOwedCommands() throws Exception {
        Pm stopped = Pm.trials();
        stopped.trialStarted("r1", "1", Instant.now().minusMillis(2_400));
        stopped.mode("race");
        stopped.trialStarted("r2", "2");
        stopped.tick();
        assertThat(stopped.outbox("r2")).hasSize(1);
        assertThat(stopped.sent()).isEmpty();
        stopped.mode("accept");

        Pm restarted = stopped.restarted();
        restarted.boot();
        try {
            await(() -> restarted.sent().size() == 2);

            assertThat(restarted.sent()).extracting(Object::toString)
                    .anyMatch(command -> command.startsWith("MoveToFreePlanCommand[id=r1"))
                    .anyMatch(command -> command.startsWith("MoveToFreePlanCommand[id=r2"));
            await(() -> restarted.outbox("r2").isEmpty());
            assertThat(restarted.outbox("r2")).isEmpty();
        } finally {
            restarted.shutdown();
        }
    }

    /** Catches an older instance record (no nextDue, outbox, position, retired) that throws or never fires its timer. */
    @Test
    @SuppressWarnings("unchecked")
    void anOlderInstanceRecordReadsAsAFreshOnesAndItsTimerFires() throws Exception {
        Pm trials = Pm.trials();
        trials.trialStarted("o1", "1", Instant.now().minusMillis(2_400));
        Document full = trials.doc("o1");
        var instances = database.getCollection(trials.collection());
        instances.replaceOne(new Document("_id", "o1"),
                new Document("_id", "o1").append("state", full.get("state")).append("timers", full.get("timers")));
        Map<String, Object> state = new LinkedHashMap<>((Map<String, Object>) full.get("state"));
        state.replaceAll((field, value) -> "o1".equals(value) ? "o2" : value);
        instances.insertOne(new Document("_id", "o2").append("state", new Document(state)));

        trials.boot();
        try {
            trials.trialStarted("o2", "2", Instant.now().minusMillis(2_400));
            await(() -> trials.sent().size() == 2);

            assertThat(trials.sent()).extracting(Object::toString)
                    .anyMatch(command -> command.startsWith("MoveToFreePlanCommand[id=o1"))
                    .anyMatch(command -> command.startsWith("MoveToFreePlanCommand[id=o2"));
            assertThat(trials.doc("o1")).as("written back with the fields the poll selects on").containsKeys("nextDue", "retiredAt", "retired").doesNotContainKey("owes");
        } finally {
            trials.shutdown();
        }
    }

    /** Catches an owed command that is only sent again when something else happens to wake the poll. */
    @Test
    void anOwedCommandIsSentAgainAfterItsBackoff() throws Exception {
        Pm trials = Pm.trials();
        trials.boot();
        try {
            trials.mode("race");
            trials.trialStarted("o1", "1");
            await(() -> trials.doc("o1") != null && !trials.outbox("o1").isEmpty());
            assertThat(trials.sent()).isEmpty();

            trials.mode("accept");
            await(() -> !trials.sent().isEmpty());

            assertThat(trials.sent()).hasSize(1);
            await(() -> trials.outbox("o1").isEmpty());
            assertThat(trials.outbox("o1")).isEmpty();
        } finally {
            trials.shutdown();
        }
    }

    /** Catches a timer halt that names nothing a repair can pass over: it names the timer as its event. */
    @Test
    void aTimerThatKeepsFailingHaltsNamingTheTimer() throws Exception {
        Pm trials = Pm.trials();
        database.getCollection(trials.collection()).insertOne(new Document("_id", "t1").append("state", "not a map")
                .append("timers", new Document("trial-end", new Document("armingId", "arm-1").append("due", "1970-01-01T00:00:00.000Z")))
                .append("retired", false).append("retiredAt", null).append("nextDue", "1970-01-01T00:00:00.000Z")
                .append("position", 0L).append("outbox", List.of()).append("halted", null));
        trials.tick();

        Document halted = trials.halt("t1");
        assertThat(halted).isNotNull();
        assertThat(halted.get("command")).isNull();
        assertThat(halted.get("event")).isEqualTo(new Document("id", "arm-1").append("type", "timer:trial-end"));
        assertThat(trials.doc("t1").get("failingStep")).isEqualTo("timer:trial-end:arm-1");
        assertThat(halted.getInteger("attempts")).isEqualTo(3);

        int code = (int) trials.app().call("app.trials.support.Ops", "run", database,
                new String[] {"skip-instance", "pm_trial_expiry_1", "t1", "arm-1"});
        assertThat(code).as("the timer id /health shows is what skip-instance takes").isZero();
        assertThat(trials.halt("t1")).isNull();
        assertThat(((Document) trials.doc("t1").get("timers")).containsKey("trial-end")).as("the timer is dropped").isFalse();
    }

    /** Catches a /health body off the 1002 section 3 shape: a missing key, a command as a bare string, or an event without its type. */
    @Test
    @SuppressWarnings("unchecked")
    void healthListsHaltsInTheRuntimeContractShape() throws Exception {
        Pm trials = Pm.trials();
        trials.mode("bug");
        trials.trialStarted("cmd", "1");
        for (int tick = 0; tick < 3; tick++) {
            trials.forgetBackoff();
            trials.tick();
        }
        database.getCollection(trials.collection()).insertOne(new Document("_id", "evt").append("state", "not a map")
                .append("timers", new Document()).append("retired", false).append("position", 0L).append("outbox", List.of()));
        trials.trialStarted("evt", "2");
        Object registry = trials.app().call("app.trials.support.PmProbe", "registry", database);
        trials.app().type("app.trials.support.Registry").getMethod("register", String.class).invoke(registry, "tasks_1");
        Object ref = trials.app().type("app.trials.support.Registry$EventRef").getConstructors()[0].newInstance("7", "todo.task.task-added");
        for (Method method : registry.getClass().getMethods()) {
            if (method.getName().equals("halt") && method.getParameterCount() == 4) {
                method.invoke(registry, "tasks_1", ref, "Mismatch: x", 3);
            }
            if (method.getName().equals("registerProcess")) {
                method.invoke(registry, "pm_trial_expiry_1", trials.collection());
            }
        }

        Map<String, Object> body = new tools.jackson.databind.json.JsonMapper().readValue(
                (String) trials.app().call("app.trials.support.PmProbe", "health", registry), Map.class);
        List<Map<String, Object>> subscriptions = (List<Map<String, Object>>) body.get("haltedSubscriptions");
        assertThat(subscriptions).singleElement().satisfies(entry -> {
            assertThat(entry).containsOnlyKeys("id", "state", "event", "error", "attempts", "since");
            assertThat(entry).containsEntry("id", "tasks_1").containsEntry("state", "halted").containsEntry("error", "Mismatch: x")
                    .containsEntry("attempts", 3).containsEntry("event", Map.of("id", "7", "type", "todo.task.task-added"));
            assertThat((String) entry.get("since")).isNotBlank();
        });

        List<Map<String, Object>> processes = (List<Map<String, Object>>) body.get("haltedProcesses");
        assertThat(processes).hasSize(2).allSatisfy(entry -> {
            assertThat(entry).containsOnlyKeys("id", "instance", "command", "event", "error", "attempts", "since");
            assertThat(entry).containsEntry("id", "pm_trial_expiry_1").containsEntry("attempts", 3);
            assertThat((String) entry.get("since")).isNotBlank();
        });
        Map<String, Object> byCommand = processes.stream().filter(p -> "cmd".equals(p.get("instance"))).findFirst().orElseThrow();
        assertThat((Map<String, Object>) byCommand.get("command")).containsOnlyKeys("id", "type")
                .containsEntry("type", "move-to-free-plan");
        assertThat((String) ((Map<String, Object>) byCommand.get("command")).get("id")).matches("trial-expiry:cmd:[^:]+:0");
        assertThat(byCommand.get("event")).isNull();
        assertThat(byCommand.get("error")).isEqualTo("IllegalArgumentException: no handler takes this command");
        Map<String, Object> byEvent = processes.stream().filter(p -> "evt".equals(p.get("instance"))).findFirst().orElseThrow();
        assertThat(byEvent.get("command")).isNull();
        assertThat(byEvent.get("event")).isEqualTo(Map.of("id", "2", "type", "trials.account.trial-started"));

        String controller = new OpenCqrsAdapter().generate(ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", "trials",
                "model"))), new LinkedHashMap<>()).files().get("src/main/java/app/trials/config/HealthController.java");
        assertThat(controller).contains("new Feeds(registry.halted(), registry.degraded())", "READS.submit(registry::haltedProcesses)",
                "body.put(\"haltedProcesses\", processes == null ? List.of() : processes);");
    }

    /** Catches an index clash at boot read as an outage: the read store refused the setup, so the boot exits 78. */
    @Test
    void anIndexClashAtBootIsAMisconfiguration() throws Exception {
        String inbox = Pm.trials().collection() + "_inbox";
        // The runtime's index under a stale name (85), and the runtime's name on other keys (86).
        List<Document> clashes = List.of(
                new Document("keys", new Document("instance", 1).append("position", 1)).append("name", "stale_inbox_order")
                        .append("code", 85),
                new Document("keys", new Document("position", 1)).append("name", "instance_1_position_1").append("code", 86));
        for (Document clash : clashes) {
            database.drop();
            database.getCollection(inbox).createIndex((Document) clash.get("keys"),
                    new com.mongodb.client.model.IndexOptions().name(clash.getString("name")).unique(true));
            Pm trials = Pm.trials();
            Throwable failure = null;
            try {
                trials.boot();
            } catch (Exception e) {
                failure = e;
            }
            assertThat(failure).as("code " + clash.get("code")).isInstanceOf(com.mongodb.MongoServerException.class);
            assertThat(((com.mongodb.MongoServerException) failure).getCode()).isEqualTo(clash.getInteger("code"));
            assertThat(trials.app().call("app.trials.support.Failure", "misconfigured", failure)).as("code " + clash.get("code"))
                    .isEqualTo(true);
        }
        // 68 (an index of that name exists with other options) refuses the setup the same way.
        Object exists = new com.mongodb.MongoCommandException(new org.bson.BsonDocument("code", new org.bson.BsonInt32(68))
                .append("errmsg", new org.bson.BsonString("index already exists with different options")), new com.mongodb.ServerAddress());
        assertThat(Pm.trials().app().call("app.trials.support.Failure", "misconfigured", exists)).as("code 68").isEqualTo(true);
        Object unrelated = new com.mongodb.MongoCommandException(new org.bson.BsonDocument("code", new org.bson.BsonInt32(11600))
                .append("errmsg", new org.bson.BsonString("interrupted at shutdown")), new com.mongodb.ServerAddress());
        assertThat(Pm.trials().app().call("app.trials.support.Failure", "misconfigured", unrelated)).isEqualTo(false);
    }

    /** The stored stepFailures at every pause between two attempts of a failing step. */
    private static List<Object> countsAtEachPause(Pm pm, String key) throws Exception {
        List<Object> counts = new java.util.concurrent.CopyOnWriteArrayList<>();
        Class<?> pause = pm.app().type("app." + pm.example() + ".support.Failure$Pause");
        Object recorder = java.lang.reflect.Proxy.newProxyInstance(pause.getClassLoader(), new Class<?>[] {pause}, (proxy, method, args) -> {
            if (method.getName().equals("sleep")) {
                counts.add(pm.doc(key).get("stepFailures"));
            }
            return null;
        });
        pm.app().type("app." + pm.example() + ".support.Failure").getField("pause").set(null, recorder);
        return counts;
    }

    /** Blueprint step_failures (nimbus step 30): a count belongs to one step; another step starts at one; a pass and a repair clear it. */
    @Test
    void aProcessStepCountsOnlyItsOwnFailuresADifferentStepStartsAgainAtOne() throws Exception {
        Pm trials = Pm.trials();
        var instances = database.getCollection(trials.collection());
        instances.insertOne(new Document("_id", "s1").append("state", "not a map").append("position", 0L).append("retired", false)
                .append("retiredAt", null).append("timers", new Document()).append("nextDue", null).append("outbox", List.of())
                .append("halted", null).append("stepFailures", 2).append("failingStep", "timer:trial-end:a1"));
        List<Object> counts = countsAtEachPause(trials, "s1");
        try {
            trials.trialStarted("s1", "1");
        } finally {
            trials.app().call("app.trials.support.PmProbe", "noPauses");
        }

        assertThat(counts).as("the event step starts at one, not on top of the timer's two").containsExactly(1, 2);
        Document halted = trials.doc("s1");
        assertThat(halted.get("stepFailures")).isEqualTo(3);
        assertThat(halted.get("failingStep")).isEqualTo("event:1");
        assertThat(((Document) halted.get("halted")).get("attempts")).isEqualTo(3);

        int code = (int) trials.app().call("app.trials.support.Ops", "run", database,
                new String[] {"retry-instance", "pm_trial_expiry_1", "s1"});
        assertThat(code).isZero();
        assertThat(trials.doc("s1")).as("ops retry-instance clears both").doesNotContainKeys("stepFailures", "failingStep", "failures");

        instances.insertOne(new Document("_id", "s2").append("state", new Document("id", "s2").append("plan", "pro").append("paid", true))
                .append("position", 0L).append("retired", false).append("retiredAt", null).append("timers", new Document())
                .append("nextDue", null).append("outbox", List.of()).append("halted", null)
                .append("stepFailures", 2).append("failingStep", "timer:trial-end:a1"));
        trials.feed("SubscribedEvent", "trials.account.subscribed", "2", LONG_AGO, Map.of("id", "s2"));
        assertThat(trials.doc("s2")).as("a step that goes through clears both").doesNotContainKeys("stepFailures", "failingStep");
        assertThat(trials.doc("s2").get("halted")).isNull();
    }

    /** Blueprint section 7: the stored instance, its outbox entry and its inbox entry carry exactly the family's fields. */
    @Test
    @SuppressWarnings("unchecked")
    void theInstanceDocumentHasTheFamilyShape() throws Exception {
        Pm trials = Pm.trials();
        trials.mode("race");
        trials.trialStarted("f1", "1");
        trials.tick();

        Document doc = trials.doc("f1");
        assertThat(doc.keySet()).containsExactlyInAnyOrder("_id", "state", "position", "retired", "retiredAt", "timers", "nextDue",
                "outbox", "halted");
        assertThat(doc.get("position")).isEqualTo(1L);
        assertThat(doc.get("halted")).isNull();
        Map<String, Object> entry = (Map<String, Object>) ((List<Object>) doc.get("outbox")).get(0);
        assertThat(entry.keySet()).containsExactly("id", "command", "type", "data");
        assertThat(entry.get("command")).isEqualTo("move-to-free-plan");
        assertThat(entry.get("type")).isEqualTo("trials.account.move-to-free-plan");
        assertThat((String) entry.get("id")).matches("trial-expiry:f1:[0-9a-f-]{36}:0");

        trials.mode("accept");
        trials.trialStarted("f3", "3", Instant.parse("2099-01-01T00:00:00Z"));
        Document armed = trials.doc("f3");
        Document timer = (Document) ((Document) armed.get("timers")).get("trial-end");
        assertThat(timer.keySet()).containsExactly("armingId", "due");
        assertThat(timer.get("due")).isEqualTo("2099-01-01T00:00:03.000Z");
        assertThat(armed.get("nextDue")).isEqualTo("2099-01-01T00:00:03.000Z");

        // A record shaped the way the bench plants it (halted null, parked false) takes its next event.
        database.getCollection(trials.collection()).insertOne(new Document("_id", "p1")
                .append("state", new Document("id", "p1").append("plan", "pro").append("paid", true)).append("position", 0L)
                .append("retired", false).append("retiredAt", null).append("timers", new Document()).append("nextDue", null)
                .append("outbox", List.of()).append("halted", null).append("parked", false));
        trials.feed("SubscribedEvent", "trials.account.subscribed", "4", LONG_AGO, Map.of("id", "p1"));
        assertThat(trials.doc("p1").get("position")).as("not parked behind a halt it does not have").isEqualTo(4L);
        assertThat(trials.inbox("p1")).isEmpty();

        // An event parked behind a halt: the inbox entry and the parked mark.
        database.getCollection(trials.collection()).updateOne(new Document("_id", "p1"),
                new Document("$set", new Document("halted", new Document("error", "x").append("command", null)
                        .append("event", null).append("attempts", 3).append("since", "2026-01-01T00:00:00.000Z"))));
        trials.feed("SubscribedEvent", "trials.account.subscribed", "5", LONG_AGO, Map.of("id", "p1"));
        Document parked = database.getCollection(trials.collection() + "_inbox").find(new Document("instance", "p1")).first();
        assertThat(parked.keySet()).containsExactlyInAnyOrder("_id", "instance", "position", "event");
        assertThat(parked.get("_id")).isEqualTo("p1:5");
        assertThat(((Document) parked.get("event")).keySet()).containsExactlyInAnyOrder("id", "position", "type", "time", "data");
        assertThat(trials.doc("p1").get("parked")).isEqualTo(true);
    }

    /** Catches an applied event that clears the outbox head's strikes: a failing command was sent again without end. */
    @Test
    void aLaterEventNeverResetsTheCountOfAFailingCommand() throws Exception {
        Pm library = Pm.library();
        library.mode("bug");
        library.feed("LoanOpenedEvent", "library.loan.loan-opened", "1", LONG_AGO, Map.of("id", "o1", "copyId", "copy-1",
                "readerId", "reader-1", "email", "r@example.org", "title", "A title", "dueAt", "2099-01-15T00:00:00Z",
                "remindAt", "2099-01-12T00:00:00Z", "status", "open"));
        library.feed("LoanOverdueEvent", "library.loan.loan-overdue", "2", LONG_AGO, Map.of("id", "o1", "status", "overdue"));
        for (int tick = 0; tick < 10 && library.attempts() < 2; tick++) {
            library.forgetBackoff();
            library.tick();
        }
        assertThat(library.attempts()).isEqualTo(2);
        assertThat(library.halt("o1")).isNull();

        library.feed("HoldPlacedEvent", "library.loan.hold-placed", "3", LONG_AGO, Map.of("id", "o1", "heldFor", "reader-9"));
        assertThat(library.doc("o1").getLong("position")).as("the later event applied").isEqualTo(3L);
        assertThat(library.doc("o1").get("retired")).as("on a live instance").isEqualTo(false);

        for (int tick = 0; tick < 3; tick++) {
            library.forgetBackoff();
            library.tick();
        }
        Pm restarted = library.restarted();
        for (int tick = 0; tick < 3; tick++) {
            restarted.forgetBackoff();
            restarted.tick();
        }
        assertThat(library.attempts()).as("never a fourth send, across a restart too").isEqualTo(3);
        Document halted = restarted.halt("o1");
        assertThat(halted).isNotNull();
        assertThat(halted.getInteger("attempts")).isEqualTo(3);
        assertThat((Document) halted.get("command")).containsOnlyKeys("id", "type").containsEntry("type", "charge-fine");
    }

    // ---- round 3: the position before the first event, halted false, a skipped timer halt ----------

    private static Map<String, Object> opened(String id, String remindAt) {
        return Map.of("id", id, "copyId", "copy-1", "readerId", "reader-1", "email", "r@example.org", "title", "A title",
                "dueAt", "2099-01-15T00:00:00Z", "remindAt", remindAt, "status", "open");
    }

    /**
     * Catches 0 as "none yet": EventSourcingDB numbers its first event 0, so a record halted on it must say -1,
     * its retry must apply event 0, and event 0 delivered again after it applied must be passed over.
     */
    @Test
    void aProcessInstanceThatAppliedNoEventHasPositionMinusOneAndEventZeroAppliesOnItsRetry() throws Exception {
        Pm library = Pm.library();
        library.feed("LoanOpenedEvent", "library.loan.loan-opened", "0", LONG_AGO, opened("h0", "not a time"));
        Document halted = library.doc("h0");
        assertThat(((Document) halted.get("halted")).get("attempts")).isEqualTo(3);
        assertThat(halted.get("position")).as("a record created by a failure on the first event").isEqualTo(-1L);

        database.getCollection(library.collection() + "_inbox").updateOne(new Document("_id", "h0:0"),
                new Document("$set", new Document("event.data.remindAt", "2099-01-12T00:00:00Z")));
        int code = (int) library.app().call("app.library.support.Ops", "run", database,
                new String[] {"retry-instance", "pm_loan_watch_1", "h0"});
        assertThat(code).isZero();
        library.tick();
        Document after = library.doc("h0");
        assertThat(after.get("halted")).isNull();
        assertThat(after.get("parked")).isNull();
        assertThat(after.get("position")).as("event 0 applied on the retry").isEqualTo(0L);
        assertThat(((Document) after.get("state")).getString("deadline")).isEqualTo("2099-01-15T00:00:00Z");

        Pm trials = Pm.trials();
        trials.trialStarted("d0", "0", Instant.parse("2099-01-01T00:00:00Z"));
        Document first = trials.doc("d0");
        assertThat(first.get("position")).isEqualTo(0L);
        trials.trialStarted("d0", "0", Instant.parse("2099-06-01T00:00:00Z"));
        assertThat(trials.doc("d0").get("timers")).as("event 0 delivered again is a duplicate").isEqualTo(first.get("timers"));
        assertThat(trials.doc("d0").get("nextDue")).isEqualTo("2099-01-01T00:00:03.000Z");
    }

    /** Catches an older record's 0 ("none yet" before round 3) kept, and a boot that rewrites a real 0 every time. */
    @Test
    void anOlderRecordAtZeroReadsAsNoneOnceAndARealZeroLaterIsKept() throws Exception {
        Pm trials = Pm.trials();
        var instances = database.getCollection(trials.collection());
        instances.insertOne(new Document("_id", "o0").append("state", new Document("id", "o0").append("paid", true))
                .append("position", 0L).append("retired", false).append("retiredAt", null).append("timers", new Document())
                .append("nextDue", null).append("outbox", List.of()).append("halted", null));
        instances.insertOne(new Document("_id", "o9").append("state", new Document("id", "o9").append("paid", true))
                .append("position", 9L).append("retired", false).append("retiredAt", null).append("timers", new Document())
                .append("nextDue", null).append("outbox", List.of()).append("halted", null));
        trials.boot();
        try {
            assertThat(trials.doc("o0").get("position")).as("an older record at 0 had applied nothing").isEqualTo(-1L);
            assertThat(trials.doc("o9").get("position")).isEqualTo(9L);
            trials.trialStarted("n0", "0", Instant.parse("2099-01-01T00:00:00Z"));
            assertThat(trials.doc("n0").get("position")).isEqualTo(0L);
        } finally {
            trials.shutdown();
        }
        Pm restarted = trials.restarted();
        restarted.boot();
        try {
            assertThat(restarted.doc("n0").get("position")).as("a real 0 is kept across the next boot").isEqualTo(0L);
        } finally {
            restarted.shutdown();
        }
        instances.insertOne(new Document("_id", "bare").append("state", new Document("id", "bare").append("paid", true))
                .append("retired", false).append("timers", new Document()).append("outbox", List.of()));
        trials.trialStarted("bare", "0", Instant.parse("2099-01-01T00:00:00Z"));
        assertThat(trials.doc("bare").get("position")).as("a record without position reads -1").isEqualTo(0L);
    }

    /** Catches halted false read as a halt by a filter on null: its owed command was never sent, its event parked. */
    @Test
    void aProcessInstanceStoredWithHaltedFalseIsLiveNotListedDispatchedNotParked() throws Exception {
        Pm trials = Pm.trials();
        trials.mode("race");
        trials.trialStarted("owes", "1");
        trials.tick();
        assertThat(trials.outbox("owes")).as("the due timer's command lost its race").hasSize(1);
        var instances = database.getCollection(trials.collection());
        instances.updateOne(new Document("_id", "owes"), new Document("$set", new Document("halted", false)));
        instances.insertOne(new Document("_id", "idle").append("state", new Document("id", "idle").append("paid", true))
                .append("position", 5L).append("retired", false).append("retiredAt", null).append("timers", new Document())
                .append("nextDue", null).append("outbox", List.of()).append("halted", false));
        trials.mode("accept");
        int sentBefore = trials.sent().size();

        assertThat(trials.haltedProcesses()).isEqualTo("[]");
        trials.forgetBackoff();
        trials.tick();
        await(() -> trials.sent().size() > sentBefore);
        assertThat(trials.sent()).as("the owed command of a live instance is sent").hasSize(sentBefore + 1);
        assertThat(trials.outbox("owes")).isEmpty();

        trials.feed("SubscribedEvent", "trials.account.subscribed", "9", LONG_AGO, Map.of("id", "idle"));
        assertThat(trials.doc("idle").get("position")).isEqualTo(9L);
        assertThat(trials.doc("idle").get("parked")).isNull();
        assertThat(trials.inbox("idle")).isEmpty();
    }

    /** Catches ops skip-instance on a timer halt that leaves nextDue on the dropped firing. */
    @Test
    void opsSkipInstanceOnATimerHaltDropsThatArmingAndRecomputesNextDue() throws Exception {
        Pm library = Pm.library();
        String past = "2020-01-01T00:00:00.000Z";
        String later = "2099-01-01T00:00:00.000Z";
        database.getCollection(library.collection()).insertOne(new Document("_id", "l1").append("state", new Document("id", "l1"))
                .append("position", 3L).append("retired", false).append("retiredAt", null).append("outbox", List.of())
                .append("timers", new Document("remind", new Document("armingId", "a1").append("due", past))
                        .append("overdue", new Document("armingId", "a2").append("due", later)))
                .append("nextDue", past)
                .append("halted", new Document("error", "TypeError: no reminder").append("command", null)
                        .append("event", new Document("id", "a1").append("type", "timer:remind")).append("attempts", 3)
                        .append("since", past))
                .append("stepFailures", 3).append("failingStep", "timer:remind:a1"));
        int code = (int) library.app().call("app.library.support.Ops", "run", database,
                new String[] {"skip-instance", "pm_loan_watch_1", "l1", "a1"});
        assertThat(code).isZero();
        Document l1 = library.doc("l1");
        assertThat(l1.get("timers")).isEqualTo(new Document("overdue", new Document("armingId", "a2").append("due", later)));
        assertThat(l1.get("nextDue")).isEqualTo(later);
        assertThat(l1.get("halted")).isNull();
        assertThat(l1).doesNotContainKeys("stepFailures", "failingStep");
    }
}
