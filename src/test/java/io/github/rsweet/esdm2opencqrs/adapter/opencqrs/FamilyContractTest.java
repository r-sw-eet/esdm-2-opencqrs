package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.rsweet.esdm2opencqrs.adapter.Adapter;
import io.github.rsweet.esdm2opencqrs.cli.GenerateCommand;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The family runtime contract (proposal 1002) where it needs no store: what is transient, what is final, the
 * write loop on a lost race, the ids and routes every subscription and process is known by, and the reference app.
 * The rule on real stores runs in RegistryTest, KeyedSubscriptionsTest, ProcessManagerTest and the store tests.
 */
class FamilyContractTest {

    /** Test hooks in the runtime's own package: every failure the classification is asked about. */
    private static final String PROBE = """
            package t.support;
            public final class Probe {
                public static void lostRace() {
                    throw new com.opencqrs.framework.client.ConcurrencyException("concurrency error",
                            new com.opencqrs.esdb.client.ClientException.HttpException.HttpClientException(
                                    "HTTP client request error: Failure[statusCode=409, error=state conflict: /preconditions/0]", 409));
                }
                public static void unreachable() { throw new IllegalStateException("communication error",
                        new com.opencqrs.esdb.client.ClientException.TransportException("Connection refused")); }
                public static void alreadyExists() {
                    throw new com.opencqrs.framework.command.CommandSubjectAlreadyExistsException("subject exists", null);
                }
                public static void illegalArgument() { throw new IllegalArgumentException("no handler takes this command"); }
                public static void badNumber() { Long.parseLong("three"); }
                public static void duplicateKey() { throw new org.springframework.dao.DuplicateKeyException("E11000"); }
                public static void illegalTransition() { throw new IllegalTransitionException("close-loan", "closed"); }
                public static void boundaryViolation() {
                    throw new app.library.support.BoundaryViolationException("renew-loan", "at-most-two-renewals", "renewals");
                }
                public static void subjectMissing() {
                    throw new com.opencqrs.framework.command.CommandSubjectDoesNotExistException("no such subject");
                }
                public static void invalidId() { Write.assertSafeId("a/b"); }
                public static void schemaMismatch() { throw new app.library.support.EventSchemas.Mismatch("x: n must be string, is Integer"); }
                public static void invalidInput() { throw new app.library.support.EventSchemas.InvalidInput("x: n must be string, is Integer"); }
                public static void guardViolation() { throw new GuardViolationException("renew-loan", "renewals < 2"); }
                public static void lostEveryRace() {
                    throw new Write.ConcurrencyConflictException("renew-loan", null, new RuntimeException("409"));
                }
                public static void schemaConflict() {
                    throw new com.opencqrs.framework.client.ConcurrencyException("concurrency error",
                            new com.opencqrs.esdb.client.ClientException.HttpException.HttpClientException(
                                    "HTTP client request error: Failure[statusCode=409, error=schema conflict: /events/0]", 409));
                }
                public static String kind(Throwable failure) { return String.valueOf(Failure.classify(failure)); }
            }
            """;
    private static final String SUBJECT_CONDITION = "package com.opencqrs.framework.command;"
            + " public class CommandSubjectConditionViolatedException extends RuntimeException {"
            + " public CommandSubjectConditionViolatedException(String m) { super(m); } }";
    private static final String SUBJECT_MISSING = "package com.opencqrs.framework.command;"
            + " public class CommandSubjectDoesNotExistException extends CommandSubjectConditionViolatedException {"
            + " public CommandSubjectDoesNotExistException(String m) { super(m); } }";
    // A store error whose name ends like a domain refusal's.
    private static final String DATA_INTEGRITY = "package org.springframework.dao;"
            + " public class DataIntegrityViolationException extends RuntimeException {"
            + " public DataIntegrityViolationException(String m) { super(m); } }";
    private static final String DUPLICATE_KEY = "package org.springframework.dao;"
            + " public class DuplicateKeyException extends DataIntegrityViolationException {"
            + " public DuplicateKeyException(String m) { super(m); } }";

    private static InMemoryJava runtime;
    private static InMemoryJava postgres;

    @BeforeAll
    static void compileRuntime() {
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("t.support.Probe", PROBE);
        extra.put("app.library.support.BoundaryViolationException",
                library(new OpenCqrsAdapter()).get("src/main/java/app/library/support/BoundaryViolationException.java"));
        extra.put("app.library.support.EventSchemas",
                library(new OpenCqrsAdapter()).get("src/main/java/app/library/support/EventSchemas.java"));
        extra.put("com.opencqrs.framework.command.CommandSubjectConditionViolatedException", SUBJECT_CONDITION);
        extra.put("com.opencqrs.framework.command.CommandSubjectDoesNotExistException", SUBJECT_MISSING);
        extra.put("org.springframework.dao.DataIntegrityViolationException", DATA_INTEGRITY);
        extra.put("org.springframework.dao.DuplicateKeyException", DUPLICATE_KEY);
        runtime = RuntimeHarness.compile(false, extra);
        postgres = RuntimeHarness.compile(true, extra);
    }

    private static Map<String, String> library(Adapter adapter) {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/library/model")));
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("wiring", Wiring.load(Path.of("examples/library/external-systems")));
        return adapter.generate(model, options).files();
    }

    private static RuntimeException failure(String probe) {
        try {
            runtime.call("t.support.Probe", probe);
        } catch (RuntimeException e) {
            return e;
        }
        throw new AssertionError(probe + " did not throw");
    }

    private static String kind(InMemoryJava on, Throwable failure) {
        return (String) on.call("t.support.Probe", "kind", failure);
    }

    // ---- ids: every subscription and process manager is known by one family id ---------------

    private static TreeMap<String, String> definitions(Map<String, String> files) {
        TreeMap<String, String> ids = new TreeMap<>();
        files.forEach((path, code) -> {
            if (!path.endsWith(".java") || !code.contains("implements Subscription.Definition")) {
                return;
            }
            Matcher id = Pattern.compile("public static final String ID = \"([^\"]+)\";").matcher(code);
            assertThat(id.find()).as(path + " names its id").isTrue();
            ids.put(path.substring(path.lastIndexOf('/') + 1), id.group(1));
        });
        return ids;
    }

    /** Catches an id outside the family names, and a target that names its subscriptions its own way. */
    @Test
    void everySubscriptionHasAFamilyIdAndTheSameOnBothStores() {
        TreeMap<String, String> esdb = definitions(library(new OpenCqrsAdapter()));
        TreeMap<String, String> postgresIds = definitions(library(new OpenCqrsPostgresAdapter()));

        assertThat(esdb.values()).contains("loans_1", "policy_open_loan_on_check_out_1", "pm_loan_watch_1",
                "handler_send_loan_reminder_1");
        assertThat(esdb.values()).allMatch(id -> id.matches("(pm_|policy_|handler_)?[a-z0-9_]+_1"), "family id");
        assertThat(postgresIds).isEqualTo(esdb);
    }

    /** Catches a handler on the framework's own event processing: its retry and cursor would bypass the rule. */
    @Test
    void noEmittedCodeRunsOnTheFrameworkEventProcessing() {
        for (Adapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            library(adapter).forEach((path, code) -> assertThat(code).as(path)
                    .doesNotContain("@EventHandling", "com.opencqrs.framework.eventhandler", "opencqrs.event-handling",
                            "MongoProgressTracker", "FeedSupervisor", "Subscriptions."));
        }
    }

    /** Catches a missing route, or halted entries in another shape than the listing's. */
    @Test
    void healthReportsHaltsRetriesAndProcessesOnBothStores() {
        String esdb = library(new OpenCqrsAdapter()).get("src/main/java/app/library/config/HealthController.java");
        String pg = library(new OpenCqrsPostgresAdapter()).get("src/main/java/app/library/config/HealthController.java");
        for (String health : List.of(esdb, pg)) {
            assertThat(health)
                    .contains("@GetMapping(\"/health\")", "@GetMapping(\"/health/subscriptions\")")
                    .contains(": !feeds.halted().isEmpty() ? \"HALTED\" : !feeds.degraded().isEmpty() ? \"DEGRADED\" : \"OK\");")
                    .contains("status.put(\"processes\", processes == null ? \"ERROR\" : processes.isEmpty() ? \"OK\" : \"HALTED\");")
                    .contains("body.put(\"haltedSubscriptions\", feeds == null ? List.of() : feeds.halted());",
                            "body.put(\"haltedProcesses\", processes == null ? List.of() : processes);",
                            "body.put(\"degraded\", feeds == null ? List.of() : feeds.degraded());");
        }
        assertThat(esdb).contains("status.put(\"eventSourcingDB\"");
        assertThat(pg).contains("status.put(\"postgres\"");
    }

    // ---- the write loop: decide on a version, re-decide on a lost race -------------------------

    private static Object mutate(String command, Supplier<Object> dispatch) {
        return runtime.call("t.support.Write", "mutate", command, dispatch);
    }

    /** Catches a mutate that answers 409 on its first lost race instead of reading and deciding again. */
    @Test
    void aLostRaceReDecidesAndTheThirdAttemptCanWin() {
        RuntimeException lostRace = failure("lostRace");
        AtomicInteger attempts = new AtomicInteger();

        Object answer = mutate("rename-task", () -> {
            if (attempts.incrementAndGet() < 3) {
                throw lostRace;
            }
            return "t-1";
        });

        assertThat(answer).isEqualTo("t-1");
        assertThat(attempts).hasValue(3);
    }

    /** Catches an endless loop and the old answer ("concurrent modification", no command). */
    @Test
    void threeLostRacesAnswerTheFamilyConflict() {
        RuntimeException lostRace = failure("lostRace");
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> mutate("rename-task", () -> {
                    attempts.incrementAndGet();
                    throw lostRace;
                }))
                .hasMessage("rename-task lost 3 concurrent writes")
                .satisfies(e -> assertThat(e.getClass().getSimpleName()).isEqualTo("ConcurrencyConflictException"));
        assertThat(attempts).hasValue(3);
        assertThat(kind(runtime, lostRace)).isEqualTo("TRANSIENT");
    }

    /** Catches a store refusal (a 409 that is no lost race) re-decided: it is answered at once. */
    @Test
    void aSchemaConflictIsNotReDecided() {
        RuntimeException refused = failure("schemaConflict");
        AtomicInteger attempts = new AtomicInteger();
        assertThatThrownBy(() -> mutate("rename-task", () -> {
                    attempts.incrementAndGet();
                    throw refused;
                }))
                .isSameAs(refused);
        assertThat(attempts).hasValue(1);
        assertThat(kind(runtime, refused)).isEqualTo("FATAL");
    }

    /** Catches a boundary write answering CONCURRENCY_CONFLICT: it names the boundary (CONCURRENT_WRITE). */
    @Test
    void aBoundaryWriteThatLosesEveryRaceNamesItsBoundary() {
        RuntimeException lostRace = failure("lostRace");

        assertThatThrownBy(() -> runtime.call("t.support.Write", "mutateChecked", "renew-loan", "at-most-two-renewals",
                        (Supplier<Object>) () -> {
                            throw lostRace;
                        }))
                .hasMessage("renew-loan lost 3 concurrent writes on at-most-two-renewals");

        Map<String, String> files = library(new OpenCqrsAdapter());
        assertThat(files.get("src/main/java/app/library/write/circulation/loan/LoanCommands.java"))
                .contains("return Write.mutateChecked(\"renew-loan\", \"at-most-two-renewals\", () -> commandRouter.send(toSend, meta));")
                .doesNotContain("Boundaries.locked");
        assertThat(files.get("src/main/java/app/library/config/ApiExceptionHandler.java"))
                .contains("details(\"errorCode\", \"CONCURRENT_WRITE\", \"command\", exception.command(),");
    }

    /** Catches a racing create answered CONCURRENCY_CONFLICT: the re-decision must see the winner's event. */
    @Test
    void aCreateThatLostThePristineRaceAnswersNotPristine() {
        RuntimeException lostRace = failure("lostRace");
        RuntimeException exists = failure("alreadyExists");
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> mutate("add-copy", () -> {
                    throw attempts.incrementAndGet() == 1 ? lostRace : exists;
                }))
                .isSameAs(exists);

        for (Adapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            assertThat(library(adapter).get("src/main/java/app/library/config/ApiExceptionHandler.java"))
                    .contains("\"Subject \" + exception.getCommand().getSubject() + \" already has events\"")
                    .contains("details(\"errorCode\", \"SUBJECT_NOT_PRISTINE\")")
                    .doesNotContain("SUBJECT_EXISTS")
                    .contains("details(\"errorCode\", \"CONCURRENCY_CONFLICT\", \"command\", exception.command())");
        }
    }

    /** Catches a store refusal of the data answered as a conflict: only a lost race is a 409, the rest the fixed 500. */
    @Test
    void aConcurrencyErrorThatIsNoLostRaceIsAnsweredAsAStoreRefusal() {
        for (Adapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            assertThat(library(adapter).get("src/main/java/app/library/config/ApiExceptionHandler.java"))
                    .contains("if (!Write.lostRace(exception)) {\n            return internal(exception);");
        }
    }

    /** Catches a create with a missing caller-assigned id answering 500 (the null id reached Map.of). */
    @Test
    void aCreateRefusesAMissingOrUnaddressableIdWithA400() {
        // The EventSourcingDB subject alphabet on every target: it answers 400 "subject is malformed" for the rest.
        for (Object id : new Object[] {null, "", "a/b", "..", "x y", "a.b", "a~b", "a:b", "a@b", "a+b", "a=b", "a'b",
                "a%b", "\u00e4"}) {
            assertThatThrownBy(() -> runtime.call("t.support.Write", "assertSafeId", id))
                    .as(String.valueOf(id))
                    .hasMessage("The id may only hold letters, digits, _ and -");
        }
        runtime.call("t.support.Write", "assertSafeId", "A-b_9");

        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/external-systems/model")));
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("wiring", Wiring.load(Path.of("examples/external-systems/external-systems")));
        options.put("basePackage", "app.externalsystems");
        Map<String, String> files = new OpenCqrsAdapter().generate(model, options).files();
        assertThat(files.get("src/main/java/app/externalsystems/write/billing/payment/commands/SettlePaymentCommand.java"))
                .contains("    public SettlePaymentCommand {\n        Write.assertSafeId(id);");
        assertThat(files.get("src/main/java/app/externalsystems/write/billing/payment/PaymentController.java"))
                .doesNotContain("assertSafeId")
                .contains("SettlePaymentCommand toSend = new SettlePaymentCommand(input.id(),");
        assertThat(files.get("src/main/java/app/externalsystems/config/ApiExceptionHandler.java"))
                .contains("HttpStatus.BAD_REQUEST", "details(\"errorCode\", \"INVALID_ID\")");
    }

    /** Catches a random (v4) or time-free id for a create nothing caused: minted ids are UUIDv7, later ones sort later. */
    @Test
    void anIdMintedWithoutACauseIsAUuidV7AndALaterOneSortsLater() throws Exception {
        String uuidV7 = "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";
        String first = (String) runtime.call("t.support.Write", "newId");
        Thread.sleep(3);
        String second = (String) runtime.call("t.support.Write", "newId");
        assertThat(first).matches(uuidV7);
        assertThat(second).matches(uuidV7);
        assertThat(second).as("a later millisecond sorts later").isGreaterThan(first);
        assertThat(Long.parseLong(first.replace("-", "").substring(0, 12), 16))
                .isBetween(System.currentTimeMillis() - 60_000, System.currentTimeMillis());
        for (Adapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            library(adapter).forEach((path, code) -> assertThat(code).as(path).doesNotContain("UUID.randomUUID().toString(), input."));
        }
    }

    /** Catches a controller that mints a new id per attempt or sends without the loop. */
    @Test
    void controllersBuildTheCommandOnceAndSendItThroughTheLoop() {
        Map<String, String> files = library(new OpenCqrsAdapter());
        String controller = files.get("src/main/java/app/library/write/circulation/copy/CopyController.java");
        int built = controller.indexOf("AddCopyCommand toSend = new AddCopyCommand(Write.newId(),");
        int sent = controller.indexOf("id = commands.runAddCopy(toSend, meta);");
        assertThat(built).isPositive();
        assertThat(sent).isGreaterThan(built);
        assertThat(controller).doesNotContain("commandRouter.send(");
        assertThat(files.get("src/main/java/app/library/write/circulation/copy/CopyCommands.java"))
                .contains("return Write.mutate(\"add-copy\", () -> commandRouter.send(toSend, meta));");
    }

    // ---- what is final, what is retried, what halts ----------------------------------------------

    /** Catches the old policy, which logged every failure and moved on: a lost race dropped the reaction. */
    @Test
    void aPolicyRetriesALostRaceAndDropsOnlyARefusal() {
        String policy = library(new OpenCqrsAdapter()).get("src/main/java/app/library/policies/OpenLoanOnCheckOutPolicy.java");
        assertThat(policy)
                .contains("String causation = Reaction.causationId(ID, raw.id(), 0);")
                .contains("Map<String, Object> meta = Map.of(Write.CAUSATION, causation);")
                .contains("Write.mutate(\"open-loan\", () -> commandRouter.send(toSend, meta))")
                .contains("refused(e, causation);")
                .doesNotContain("failed to dispatch");
        String refused = policy.substring(policy.indexOf("void refused("));
        assertThat(refused.substring(0, refused.indexOf("\n    }")))
                .contains("if (!Failure.domainRefusal(e)) {\n            throw e;");
        assertThat(kind(runtime, failure("lostRace"))).isEqualTo("TRANSIENT");
        assertThat(kind(runtime, failure("unreachable"))).isEqualTo("TRANSIENT");
        assertThat(kind(runtime, failure("alreadyExists"))).isEqualTo("REFUSAL");
    }

    private static Throwable transport(Throwable cause) throws Exception {
        Throwable wrapper = (Throwable) postgres.type("com.opencqrs.esdb.client.ClientException$TransportException")
                .getConstructor(String.class).newInstance("failed to append events");
        return wrapper.initCause(cause);
    }

    /** Catches every database error read as a lost connection because its client wraps it: a bad statement was retried for ever. */
    @Test
    void aDatabaseErrorIsTransientOnlyWhenTheDatabaseSaysSo() throws Exception {
        Map<String, Throwable> transientOnes = new LinkedHashMap<>();
        for (String state : List.of("08000", "08001", "08006", "40001", "40P01", "57P01", "57P02", "57P03")) {
            transientOnes.put("state " + state, transport(new java.sql.SQLException("x", state)));
        }
        transientOnes.put("refused connection", transport(new java.sql.SQLException("x", new java.net.ConnectException("refused"))));
        transientOnes.put("closed connection", transport(new java.sql.SQLException("x", new java.io.EOFException())));
        transientOnes.put("no connection in time", new java.sql.SQLTransientConnectionException("pool timed out"));
        transientOnes.put("a transport failure without a database answer", transport(null));
        transientOnes.forEach((name, failure) -> assertThat(kind(postgres, failure)).as(name).isEqualTo("TRANSIENT"));

        Map<String, Throwable> real = new LinkedHashMap<>();
        for (String state : List.of("42601", "42P01", "23514", "22P02", "23502", "28P01", "3D000")) {
            real.put("state " + state, transport(new java.sql.SQLException("x", state)));
        }
        real.put("no state, no connection cause", transport(new java.sql.SQLException("x")));
        real.forEach((name, failure) -> assertThat(kind(postgres, failure)).as(name).isEqualTo("FATAL"));
    }

    /** Catches a runtime bug or a store error read as a domain refusal: it would be logged and its event skipped. */
    @Test
    void onlyTheDomainRefusalTypesAreFinal() {
        for (String refusal : List.of("illegalTransition", "guardViolation", "boundaryViolation", "alreadyExists", "invalidId")) {
            assertThat(kind(runtime, failure(refusal))).as(refusal).isEqualTo("REFUSAL");
        }
        // subjectMissing: no emitted command asks for an existing subject, and HTTP has no answer for it either.
        for (String bug : List.of("illegalArgument", "badNumber", "duplicateKey", "subjectMissing")) {
            assertThat(kind(runtime, failure(bug))).as(bug).isEqualTo("FATAL");
        }
    }

    /** Catches a refusal list kept by hand beside the HTTP mapping: a type HTTP answers 4xx for halted a policy. */
    @Test
    void aReactionIsRefusedByExactlyWhatTheHttpMappingAnswersFor() {
        Map<String, String> thrownBy = Map.of(
                "IllegalTransitionException", "illegalTransition", "GuardViolationException", "guardViolation",
                "BoundaryViolationException", "boundaryViolation", "CommandSubjectAlreadyExistsException", "alreadyExists",
                "InvalidIdException", "invalidId", "ConcurrencyException", "lostRace",
                "ConcurrencyConflictException", "lostEveryRace", "Mismatch", "schemaMismatch", "InvalidInput", "invalidInput");
        for (Adapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            Map<String, String> files = library(adapter);
            TreeSet<String> mapped = new TreeSet<>();
            files.forEach((path, code) -> {
                Matcher handler = Pattern.compile("@ExceptionHandler\\((?:\\w+\\.)*(\\w+)\\.class\\)").matcher(code);
                while (handler.find()) {
                    mapped.add(handler.group(1));
                }
            });
            assertThat(mapped).as("every mapped type has a probe").isEqualTo(new TreeSet<>(thrownBy.keySet()));
            String listed = files.get("src/main/java/app/library/support/Failure.java");
            for (String type : mapped) {
                assertThat(listed).as(adapter.name() + " lists " + type).contains("\"" + type + "\"");
                String kind = kind(runtime, failure(thrownBy.get(type)));
                assertThat(kind).as(type + " is either final or retried, never a halt")
                        .isEqualTo(type.startsWith("Concurrency") ? "TRANSIENT" : "REFUSAL");
            }
        }
    }

    /** Catches a reaction that mints a random id (a retried event would create a second aggregate) or a version 3 one. */
    @Test
    void aPolicyMintsTheNewIdFromTheEvent() {
        String policy = library(new OpenCqrsAdapter()).get("src/main/java/app/library/policies/OpenLoanOnCheckOutPolicy.java");
        assertThat(policy)
                .contains("Reaction.mintedId(Reaction.causationId(ID, raw.id(), 0))")
                .doesNotContain("UUID.randomUUID()", "nameUUIDFromBytes");
        // uuid.uuid5(uuid.NAMESPACE_URL, "open-loan-on-check-out:7")
        assertThat(runtime.call("t.support.Reaction", "mintedId", "open-loan-on-check-out:7"))
                .isEqualTo("1024566d-ccf2-5a15-baa9-41f818cd922c");
        assertThat(runtime.call("t.support.Reaction", "causationId", "policy_x_1", "7", 0)).isEqualTo("policy_x_1:7:0");
        assertThat(java.util.UUID.fromString((String) runtime.call("t.support.Reaction", "mintedId", "x")).version())
                .isEqualTo(5);
    }

    // ---- the reference app is the generator's own output -------------------------------------------

    /**
     * Catches the hand-written reference app drifting from the runtime: it must be exactly what the generator
     * emits for examples/todo, file for file, with no file of its own.
     */
    @Test
    void theReferenceAppServesTheSameContract(@TempDir Path out) throws IOException {
        int exit = new picocli.CommandLine(new GenerateCommand())
                .execute("examples/todo", "--skip-lint", "--out", out.toAbsolutePath().toString());
        assertThat(exit).isZero();
        Path generated = out.resolve("opencqrs");
        Path reference = Path.of("reference/todo");

        TreeSet<String> emitted = files(generated);
        TreeSet<String> kept = files(reference);
        assertThat(kept).as("reference files the generator does not emit").isSubsetOf(emitted);
        assertThat(emitted).as("emitted files missing from the reference").isSubsetOf(kept);
        for (String path : emitted) {
            assertThat(Files.readString(reference.resolve(path))).as(path).isEqualTo(Files.readString(generated.resolve(path)));
        }
    }

    private static TreeSet<String> files(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            TreeSet<String> paths = new TreeSet<>();
            walk.filter(Files::isRegularFile).map(path -> root.relativize(path).toString().replace('\\', '/'))
                    .filter(path -> !path.startsWith("target/"))
                    .forEach(paths::add);
            return paths;
        }
    }
}
