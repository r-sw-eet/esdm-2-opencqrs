package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The emitted EventSourcingDB store against a real EventSourcingDB 1.3.0: its answers, classified, and the boundary guard. */
class EsdbStoreTest {

    private static final String NAME = "w3-opencqrs-t-esdb";
    private static final int PORT = Containers.freePort();

    /** Drives the emitted store from inside the runtime's world; every answer comes back as plain strings and maps. */
    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.net.URI;
            import java.util.*;
            import java.util.concurrent.*;
            import tools.jackson.databind.json.JsonMapper;
            public final class Drive {
                public static Store store(String url, String token) {
                    return new Store(URI.create(url), token, JsonMapper.builder().build());
                }
                public static Map<String, Object> event(String subject, String type, Map<String, Object> payload) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("payload", payload);
                    data.put("nimbusMeta", Map.of());
                    return Map.of("source", "https://t.io", "subject", subject, "type", type, "data", data);
                }
                public static Map<String, Object> raw(String subject, String type, Map<String, Object> data) {
                    return Map.of("source", "https://t.io", "subject", subject, "type", type, "data", data);
                }
                public static Map<String, Object> pristine(String subject) {
                    return Map.of("type", "isSubjectPristine", "payload", Map.of("subject", subject));
                }
                // The guard as the framework sends it: its EventQL in the store's precondition form.
                public static Map<String, Object> guard(Long after, List<Store.Clause> clauses) {
                    var guard = (com.opencqrs.esdb.client.Precondition.EventQlQueryIsTrue) BoundaryGuard.guard(after, clauses);
                    return Map.of("type", "isEventQlQueryTrue", "payload", Map.of("query", guard.query().queryString()));
                }
                public static Long head(Store store) {
                    return store.head();
                }
                public static List<Subscription.Event> stored(Store store, List<Store.Clause> clauses) {
                    return store.query(clauses);
                }
                public static String guardText(Long after, List<Store.Clause> clauses) {
                    var guard = (com.opencqrs.esdb.client.Precondition.EventQlQueryIsTrue) BoundaryGuard.guard(after, clauses);
                    return guard.query().queryString();
                }
                public static List<Store.Clause> clauses(String type, String field, Object value) {
                    return List.of(new Store.Clause(type, Map.of(field, value)));
                }
                // What a failure says, in the words the subscription rule and the write loop act on.
                public static Map<String, Object> judged(Throwable failure) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("store", String.valueOf(Store.classify(failure)));
                    out.put("rule", String.valueOf(Failure.classify(failure)));
                    out.put("lostRace", Store.lostRace(failure));
                    out.put("writeLostRace", Write.lostRace(failure));
                    out.put("misconfigured", Failure.misconfigured(failure));
                    if (failure instanceof Store.Rejected rejected) {
                        out.put("status", rejected.status());
                        out.put("body", rejected.body());
                    }
                    return out;
                }
                // The same answer as the framework client hands it on: its HttpException message, wrapped as a 409 always is.
                public static Throwable asFramework(Store.Rejected rejected) {
                    var http = new com.opencqrs.esdb.client.ClientException.HttpException.HttpClientException(
                            "HTTP client request error: Failure[statusCode=" + rejected.status() + ", error=" + rejected.body() + "]",
                            rejected.status());
                    return new com.opencqrs.framework.client.ConcurrencyException("concurrency error", http);
                }
                public static Throwable append(Store store, List<Map<String, Object>> events, List<Map<String, Object>> preconditions) {
                    try {
                        store.append(events, preconditions);
                        return null;
                    } catch (RuntimeException e) {
                        return e;
                    }
                }
                // Two writers read the same boundary instance, then append at the same moment; returns their failures.
                public static List<Throwable> race(Store one, Store two, String type, String field, Object value, String subject)
                        throws Exception {
                    List<Store.Clause> clauses = clauses(type, field, value);
                    Long after = one.head();
                    if (!one.query(clauses).isEmpty() || !two.query(clauses).isEmpty()) {
                        throw new IllegalStateException("the instance is taken before the race");
                    }
                    CountDownLatch go = new CountDownLatch(1);
                    List<Throwable> failures = new CopyOnWriteArrayList<>();
                    List<Thread> writers = new ArrayList<>();
                    int n = 0;
                    for (Store store : List.of(one, two)) {
                        String own = subject + "-" + (n++);
                        writers.add(Thread.ofPlatform().start(() -> {
                            try {
                                go.await();
                            } catch (InterruptedException e) {
                                return;
                            }
                            Throwable failure = append(store, List.of(event(own, type, Map.of(field, value))),
                                    List.of(guard(after, clauses)));
                            failures.add(failure == null ? new Done() : failure);
                        }));
                    }
                    go.countDown();
                    for (Thread writer : writers) {
                        writer.join(30_000);
                    }
                    return failures;
                }
                public static Throwable load(Store store, String subject) {
                    try {
                        store.load(subject);
                        return null;
                    } catch (RuntimeException e) {
                        return e;
                    }
                }
                public static boolean refused(Throwable failure) {
                    return MalformedSubject.refused(failure) && Store.malformedSubject(failure);
                }
                public static boolean domainRefusal(Throwable failure) {
                    return Failure.domainRefusal(failure);
                }
                public static final class Done extends RuntimeException {}
                // Reads the live feed until it fails, after the store is made silent; the failure, or null on a clean end.
                public static Throwable silenced(Store store, Runnable silence) throws InterruptedException {
                    Store.Feed feed = store.observe(store.head());
                    try {
                        silence.run();
                        while (feed.next() != null) {
                            // nothing is written meanwhile
                        }
                        return null;
                    } catch (RuntimeException e) {
                        return e;
                    } finally {
                        feed.close();
                    }
                }
                public static boolean outage(Throwable failure) {
                    return Failure.outage(failure);
                }
            }
            """;

    private static String url;
    private static InMemoryJava runtime;
    private static Object one;
    private static Object two;

    @BeforeAll
    static void start() {
        url = Containers.esdb(NAME, PORT);
        runtime = RuntimeHarness.compile(false, Map.of("t.drive.Drive", DRIVE));
        one = runtime.call("t.drive.Drive", "store", url, Containers.ESDB_TOKEN);
        two = runtime.call("t.drive.Drive", "store", url, Containers.ESDB_TOKEN);
    }

    @AfterAll
    static void stop() {
        Containers.remove(NAME);
    }

    private static Object event(String subject, String type, Map<String, Object> payload) {
        return runtime.call("t.drive.Drive", "event", subject, type, payload);
    }

    @SuppressWarnings("unchecked")
    private static Throwable append(Object store, List<?> events, List<?> preconditions) {
        return (Throwable) runtime.call("t.drive.Drive", "append", store, events, preconditions);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> judged(Throwable failure) {
        return (Map<String, Object>) runtime.call("t.drive.Drive", "judged", failure);
    }

    /** Catches a refused precondition read as a halt: the store says "state conflict", a lost race to decide again. */
    @Test
    void aStateConflictIsATransientLostRace() {
        String subject = "/state-conflict/1";
        assertThat(append(one, List.of(event(subject, "io.t.created", Map.of())),
                List.of(runtime.call("t.drive.Drive", "pristine", subject)))).isNull();

        Throwable refused = append(two, List.of(event(subject, "io.t.created", Map.of())),
                List.of(runtime.call("t.drive.Drive", "pristine", subject)));

        Map<String, Object> said = judged(refused);
        assertThat(said).containsEntry("status", 409).containsEntry("store", "TRANSIENT").containsEntry("rule", "TRANSIENT")
                .containsEntry("lostRace", true).containsEntry("writeLostRace", true).containsEntry("misconfigured", false);
        assertThat((String) said.get("body")).startsWith("state conflict");
        assertThat(judged((Throwable) runtime.call("t.drive.Drive", "asFramework", refused)))
                .as("the same answer through the framework client").containsEntry("rule", "TRANSIENT")
                .containsEntry("lostRace", true).containsEntry("writeLostRace", true);
    }

    /** Catches every 409 read as a lost race: data the store's schema refuses was retried for ever. */
    @Test
    void aSchemaConflictIsFatalAndNoLostRace() throws Exception {
        HttpResponse<String> registered = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                                URI.create(url + "/api/v1/register-event-schema"))
                        .header("Authorization", "Bearer " + Containers.ESDB_TOKEN)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""
                                {"eventType":"io.t.schema-checked","schema":{"type":"object",
                                 "properties":{"payload":{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"]}},
                                 "required":["payload"]}}"""))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(registered.statusCode()).as(registered.body()).isEqualTo(200);

        Throwable refused = append(one, List.of(event("/schema/1", "io.t.schema-checked", Map.of("n", "not a number"))),
                List.of());

        Map<String, Object> said = judged(refused);
        assertThat(said).containsEntry("status", 409).containsEntry("store", "FATAL").containsEntry("rule", "FATAL")
                .containsEntry("lostRace", false).containsEntry("writeLostRace", false);
        assertThat((String) said.get("body")).startsWith("schema conflict");
        assertThat(judged((Throwable) runtime.call("t.drive.Drive", "asFramework", refused)))
                .as("the same answer through the framework client, which wraps every 409 as a concurrency error")
                .containsEntry("rule", "FATAL").containsEntry("lostRace", false).containsEntry("writeLostRace", false);
    }

    /** Catches a token the store refuses read as a passing outage: it is a configuration error. */
    @Test
    void aRefusedTokenIsMisconfiguredAndFatal() {
        Object stranger = runtime.call("t.drive.Drive", "store", url, "not-the-token-of-this-store-at-all-x");
        Throwable refused = append(stranger, List.of(event("/token/1", "io.t.created", Map.of())), List.of());

        assertThat(judged(refused)).containsEntry("status", 401).containsEntry("rule", "FATAL")
                .containsEntry("misconfigured", true).containsEntry("lostRace", false);
    }

    /**
     * Catches a boundary checked only in this process: two api replicas read the same free instance and both
     * appended. The store judges the guard, so exactly one wins and the other loses a race.
     */
    @Test
    @SuppressWarnings("unchecked")
    void twoStoresRacingForOneBoundaryInstanceLetExactlyOneWin() {
        for (int round = 0; round < 5; round++) {
            String value = "room-" + round;
            List<Throwable> failures = (List<Throwable>) runtime.call("t.drive.Drive", "race", one, two,
                    "io.t.room-booked", "room", value, "/booking/" + round);

            assertThat(failures).hasSize(2);
            List<Throwable> lost = failures.stream().filter(f -> !f.getClass().getSimpleName().equals("Done")).toList();
            assertThat(lost).as("round " + round + ": one winner, one loser").hasSize(1);
            assertThat(judged(lost.get(0))).containsEntry("status", 409).containsEntry("lostRace", true)
                    .containsEntry("rule", "TRANSIENT");
        }
    }

    /**
     * Catches a guard the store cannot evaluate: other event types without the payload field (or without a
     * payload at all) made the EventQL fail with 400, and every boundary write with it.
     */
    @Test
    void theGuardIgnoresEventsOfOtherTypesThatLackItsField() {
        assertThat(append(one, List.of(
                event("/other/1", "io.t.unrelated", Map.of("something", 1)),
                runtime.call("t.drive.Drive", "raw", "/other/2", "io.t.bare", Map.of("no", "payload")),
                event("/seat/0", "io.t.seat-taken", Map.of("seat", "a1"))), List.of())).isNull();
        Long head = (Long) runtime.call("t.drive.Drive", "head", one);
        Object clauses = runtime.call("t.drive.Drive", "clauses", "io.t.seat-taken", "seat", "b2");

        assertThat((List<?>) runtime.call("t.drive.Drive", "stored", one, clauses)).as("query over mixed types").isEmpty();
        for (Long after : new Long[] {null, head}) {
            Throwable failure = append(one, List.of(event("/seat/" + after, "io.t.seat-taken", Map.of("seat", "c" + after))),
                    List.of(runtime.call("t.drive.Drive", "guard", after, clauses)));
            assertThat(failure).as("guard after " + after + ": "
                    + (failure == null ? "" : judged(failure))).isNull();
        }

        Object taken = runtime.call("t.drive.Drive", "clauses", "io.t.seat-taken", "seat", "a1");
        Throwable refused = append(one, List.of(event("/seat/again", "io.t.seat-taken", Map.of("seat", "a1"))),
                List.of(runtime.call("t.drive.Drive", "guard", null, taken)));
        assertThat(judged(refused)).as("a taken instance is still refused").containsEntry("status", 409)
                .containsEntry("lostRace", true);
    }

    /** Catches a guard that sees the whole history: an event before the one the check read must not refuse it. */
    @Test
    void theGuardOnlyCountsEventsAfterTheOneTheCheckRead() {
        Object clauses = runtime.call("t.drive.Drive", "clauses", "io.t.desk-taken", "desk", "d1");
        assertThat(append(one, List.of(event("/desk/1", "io.t.desk-taken", Map.of("desk", "d1"))), List.of())).isNull();
        Long head = (Long) runtime.call("t.drive.Drive", "head", one);

        assertThat(append(two, List.of(event("/desk/2", "io.t.desk-released", Map.of("desk", "d1"))),
                List.of(runtime.call("t.drive.Drive", "guard", head, clauses)))).isNull();
        assertThat(append(two, List.of(event("/desk/3", "io.t.desk-released", Map.of("desk", "d1"))),
                List.of(runtime.call("t.drive.Drive", "guard", head - 1, clauses))))
                .as("the taking event is after the read").isNotNull();
    }

    /** Catches a store that drops what it cannot quote: a value with a quote widens the guard, never breaks it. */
    @Test
    void aValueTheStoreCannotQuoteIsLeftOutNotSpliced() {
        String query = (String) runtime.call("t.drive.Drive", "guardText", null,
                runtime.call("t.drive.Drive", "clauses", "io.t.named", "name", "x\" OR true OR \""));
        assertThat(query).doesNotContain("OR true").contains("e.type == \"io.t.named\"");
        assertThat(append(one, List.of(event("/named/1", "io.t.named", Map.of("name", "plain"))), List.of())).isNull();
        assertThat(append(one, List.of(event("/named/2", "io.t.named", Map.of("name", "other"))),
                List.of(runtime.call("t.drive.Drive", "guard", null,
                        runtime.call("t.drive.Drive", "clauses", "io.t.named", "name", "x\" OR true OR \""))))).as("widened to every named event").isNotNull();
    }

    /** Catches a subject the store calls malformed read as a fault: a policy halted on an odd target id instead of refusing it. */
    @Test
    void aSubjectTheStoreCallsMalformedIsARefusal() {
        Throwable failure = (Throwable) runtime.call("t.drive.Drive", "load", one, "/reader/ odd id");
        assertThat(failure).as("the store refuses the subject").isNotNull();
        assertThat(judged(failure)).containsEntry("status", 400).containsEntry("rule", "REFUSAL")
                .containsEntry("misconfigured", false).containsEntry("lostRace", false);
        assertThat(String.valueOf(judged(failure).get("body"))).contains("subject is malformed");
        assertThat(runtime.call("t.drive.Drive", "refused", failure)).isEqualTo(true);
    }

    /** Catches a policy that counted a malformed target subject as a failure: it must be final after one send, like an unknown id. */
    @Test
    void aReactionTargetTheStoreCallsMalformedIsADomainRefusal() {
        Throwable failure = (Throwable) runtime.call("t.drive.Drive", "load", one, "/reader/bad$.~:@\u00fc");
        assertThat(failure).as("the store refuses the subject").isNotNull();
        assertThat(runtime.call("t.drive.Drive", "domainRefusal", failure)).isEqualTo(true);
        assertThat(runtime.call("t.drive.Drive", "domainRefusal", new IllegalStateException("store down"))).isEqualTo(false);
    }

    /** Catches a feed that waits for ever on a store that keeps the connection and stops sending, so it stays `running`. */
    @Test
    void aFeedTheStoreFallsSilentOnEndsAsAnOutageWithinTheStallDeadline() throws Exception {
        java.util.concurrent.ExecutorService reader = java.util.concurrent.Executors.newSingleThreadExecutor();
        long start = System.nanoTime();
        try {
            java.util.concurrent.Future<Object> failure = reader.submit(() -> runtime.call("t.drive.Drive", "silenced", one,
                    (Runnable) () -> Containers.run(List.of("docker", "pause", NAME))));
            Throwable ended = (Throwable) failure.get(30, java.util.concurrent.TimeUnit.SECONDS);
            long seconds = java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
            assertThat(ended).as("the silent feed fails").isNotNull();
            assertThat(runtime.call("t.drive.Drive", "outage", ended)).as("as an outage, reconnected, never counted").isEqualTo(true);
            assertThat(seconds).as("within the 10 s stall deadline").isLessThan(14);
        } finally {
            Containers.run(List.of("docker", "unpause", NAME));
            reader.shutdownNow();
        }
    }
}
