package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** EventSourcingDB as a generated app talks to it: what its answers mean, and what its silence does. */
class EventSourcingDbStoreTest {

    private static final String KIND = """
            class Judged {
                /** What became of a call, and after how many whole seconds it ended when it took longer than two. */
                static Object call(Callable<?> call) {
                    long start = System.nanoTime();
                    String kind;
                    try {
                        call.call();
                        kind = "passes";
                    } catch (Throwable failure) {
                        kind = Failure.misconfigured(failure) ? "misconfigured" : Store.lostRace(failure) ? "conflict"
                                : Failure.classify(failure).name().toLowerCase(Locale.ROOT);
                    }
                    long seconds = (System.nanoTime() - start) / 1_000_000_000;
                    return seconds < 2 ? kind : kind + (seconds >= 9 && seconds <= 12 ? " in time" : " after " + seconds + " s");
                }
            }
            """;

    private static GeneratedApp app() {
        return GeneratedApp.of("library", false);
    }

    private static final StandIn.Reply VERIFIED =
            StandIn.Reply.of(200, "{\"type\":\"event\",\"data\":{\"specversion\":\"1.0\",\"type\":\"io.eventsourcingdb.api.token-verified\",\"data\":{}}}");
    private static final String STORED = "{\"type\":\"event\",\"data\":{\"specversion\":\"1.0\",\"source\":\"https://it\",\"subject\":\"/row/1\",\"type\":\"test.row.a\","
            + "\"id\":\"7\",\"time\":\"2026-01-01T00:00:00Z\",\"datacontenttype\":\"application/json\",\"data\":{\"payload\":{\"n\":1}},"
            + "\"hash\":\"h\",\"predecessorhash\":\"p\",\"traceparent\":null,\"tracestate\":null}}\n";

    private static void scripted(List<StandIn.Reply> replies, String expected, String body, String path) {
        Deque<StandIn.Reply> script = new ArrayDeque<>(replies);
        try (Stores stores = Stores.readStore(false); StandIn store = StandIn.answering(request -> request.path().equals(path) ? script.removeFirst()
                : request.path().equals("/api/v2/system/verify-token") ? VERIFIED : StandIn.Reply.of(200, StandIn.END))) {
            Map<String, String> env = stores.env();
            env.put("ESDB_URL", store.url());
            env.put("ESDB_API_TOKEN", "t");
            Drivers.answers(app(), env, Map.of("times", replies.size()), expected, KIND + body);
            assertThat(script).isEmpty();
            assertThat(store.paths()).noneMatch(each -> each.contains("ping") || each.startsWith("/api/v1"));
        }
    }

    // blueprint-test: R3-9.probe-knows-the-store-by-its-token-answer
    @Test
    void probeKnowsTheStoreByItsTokenAnswer() {
        scripted(List.of(StandIn.Reply.of(200, "ok"), StandIn.Reply.of(200, "{\"type\":\"something.else\"}").with("Server", "EventSourcingDB/1.3.0"),
                        VERIFIED,
                        StandIn.Reply.of(401, "unauthorized"), StandIn.Reply.stalling(200)),
                "['misconfigured', 'misconfigured', 'passes', 'misconfigured', 'transient in time']", """
                        Store store = storeAt(env.get("ESDB_URL"), "t");
                        List<Object> out = new ArrayList<>();
                        for (int n = 0; n < (Integer) input.get("times"); n++) {
                            out.add(Judged.call(() -> store.probe()));
                        }
                        return out;""", "/api/v2/system/verify-token");
    }

    // blueprint-test: R3-9.answers-are-classified-by-status-and-body
    @Test
    void answersAreClassifiedByStatusAndBody() {
        // Once through the framework's client and once through the app's own call.
        for (String append : List.of("append(\"/row/1\", \"test.row.a\", map(\"n\", 1))",
                "{ store().append(List.of(map(\"source\", \"https://it\", \"subject\", \"/row/1\", \"type\", \"test.row.a\", \"data\", map())), List.of()); return 0; }")) {
            scripted(List.of(StandIn.refusal("precondition-violated"), StandIn.refusal("event-schema-violated"), StandIn.refusal("capacity-exceeded"),
                        StandIn.Reply.of(200, STORED), StandIn.Reply.of(401, "unauthorized"), StandIn.Reply.of(429, "slow down"),
                        StandIn.Reply.of(503, "busy").with("Server", "EventSourcingDB/1.3.0"), StandIn.Reply.of(503, "busy"), StandIn.Reply.of(400, "no"),
                        StandIn.Reply.of(409, "state conflict: not from this store"), StandIn.Reply.of(200, STORED + StandIn.END)),
                "['conflict', 'fatal', 'misconfigured', 'transient', 'misconfigured', 'transient', 'transient', 'transient', 'fatal', 'fatal', 'passes']", """
                        beans();
                        List<Object> out = new ArrayList<>();
                        for (int n = 0; n < (Integer) input.get("times"); n++) {
                            out.add(Judged.call(() -> APPEND));
                        }
                        return out;""".replace("APPEND", append), "/api/v2/data/write-events");
        }
    }

    // blueprint-test: R14-1.write-ends-in-time-with-heartbeats
    @Test
    void aWriteEndsInTimeWhileTheStoreGoesOnSending() {
        scripted(List.of(StandIn.Reply.dripping(200), StandIn.Reply.dripping(200), StandIn.Reply.stalling(200)),
                "['transient in time', 'transient in time', 'transient in time']", """
                beans();
                return List.of(Judged.call(() -> append("/row/1", "test.row.a", map("n", 1))),
                        Judged.call(() -> { store().append(List.of(map("source", "https://it", "subject", "/row/1", "type", "test.row.a", "data", map())), List.of()); return 0; }),
                        Judged.call(() -> append("/row/1", "test.row.a", map("n", 1))));""", "/api/v2/data/write-events");
    }

    /** Catches a probe that takes a refusal of the store for another server. */
    @Test
    void anErrorItemAsTheAnswerToTheProbeIsJudgedByItsCode() {
        scripted(List.of(StandIn.refusal("store-failed"), StandIn.refusal("license-invalid")), "['transient', 'misconfigured']", """
                Store store = storeAt(env.get("ESDB_URL"), "t");
                return List.of(Judged.call(() -> store.probe()), Judged.call(() -> store.probe()));""", "/api/v2/system/verify-token");
    }

    private static final String CLIENT = """
            var client = new com.opencqrs.esdb.client.EsdbClient(java.net.URI.create((String) input.get("url")), "t", new Store.FrameworkMarshaller(JSON), Store.httpClient());
            """;

    /** Catches a decision on half a history: a read of the framework's client, or of the app, that ended without its end. */
    @Test
    void aReadWithoutItsEndIsTransient() {
        Deque<StandIn.Reply> script = new ArrayDeque<>();
        for (int reader = 0; reader < 2; reader++) {
            script.addAll(List.of(StandIn.Reply.of(200, STORED), StandIn.Reply.of(200, STORED + "{\"type\":\"ev"), StandIn.Reply.of(200, ""),
                    StandIn.Reply.of(200, STORED + StandIn.END).cutOff(), StandIn.refusal("subject-malformed"), StandIn.Reply.of(200, "no json"),
                    StandIn.Reply.of(200, STORED + StandIn.END)));
        }
        String judged = "['transient', 'transient', 'transient', 'transient', 'fatal', 'fatal', 'passes']";
        try (StandIn store = StandIn.answering(request -> script.removeFirst())) {
            Drivers.answers(app(), Map.of(), Map.of("url", store.url()), "[" + judged + ", " + judged + "]", KIND + CLIENT + """
                    Store own = storeAt((String) input.get("url"), "t");
                    List<Object> framework = new ArrayList<>();
                    List<Object> app = new ArrayList<>();
                    for (int n = 0; n < 7; n++) {
                        framework.add(Judged.call(() -> client.read("/row/1", Set.of())));
                    }
                    for (int n = 0; n < 7; n++) {
                        app.add(Judged.call(() -> own.load("/row/1")));
                    }
                    return List.of(framework, app);""");
        }
    }

    // blueprint-test: R14-1.answer-without-its-end-is-cut-off
    @Test
    void answerWithoutItsEndIsCutOff() {
        try (StandIn store = StandIn.answering(request -> StandIn.Reply.of(200,
                request.path().endsWith("/run-eventql-query") ? "{\"type\":\"row\",\"data\":{\"value\":" + STORED.strip().replaceFirst("^\\{\"type\":\"event\",\"data\":", "") + "}\n" : STORED))) {
            Drivers.answers(app(), Map.of(), Map.of("url", store.url()), "['transient', 'transient', 'transient', 'transient', 'transient', 0]", KIND + CLIENT + """
                    Store own = storeAt((String) input.get("url"), "t");
                    List<Object> returned = new ArrayList<>();
                    List<Object> out = new ArrayList<>();
                    out.add(Judged.call(() -> client.write(List.of(new com.opencqrs.esdb.client.EventCandidate("https://it", "/row/1", "test.row.a", Map.of())), List.of())));
                    out.add(Judged.call(() -> { own.append(List.of(map("source", "https://it", "subject", "/row/1", "type", "test.row.a", "data", map())), List.of()); return 0; }));
                    out.add(Judged.call(() -> returned.add(client.read("/row/1", Set.of()))));
                    out.add(Judged.call(() -> returned.add(own.load("/row/1"))));
                    out.add(Judged.call(() -> returned.add(own.query(List.of(new Store.Clause("test.row.a", Map.of()))))));
                    out.add(returned.size());
                    return out;""");
            assertThat(store.requests).hasSize(5);
        }
    }

    // blueprint-test: R14-1.dropped-write-is-sent-once
    @Test
    void droppedWriteIsSentOnce() {
        try (Stores stores = Stores.fresh(false); StandIn store = StandIn.before(stores.env().get("ESDB_URL"))) {
            store.answerLost = request -> request.body().contains("/row/dropped");
            Drivers.answers(app(), stores.env(), Map.of("url", store.url()), "[['transient', 'passes', 'transient', 1, 1], ['transient', 'passes', 'transient', 1, 1]]",
                    KIND + """
                    var url = java.net.URI.create((String) input.get("url"));
                    String token = env.get("ESDB_API_TOKEN");
                    interface Appends {
                        void to(String subject);
                    }
                    java.util.function.Supplier<Appends> framework = () -> {
                        var client = new com.opencqrs.esdb.client.EsdbClient(url, token, new Store.FrameworkMarshaller(JSON), Store.httpClient());
                        return subject -> client.write(List.of(new com.opencqrs.esdb.client.EventCandidate("https://it", subject, "test.row.a", Map.of("n", 1))), List.of());
                    };
                    java.util.function.Supplier<Appends> app = () -> {
                        Store own = storeAt(url.toString(), token);
                        return subject -> own.append(List.of(map("source", "https://it", "subject", subject, "type", "test.row.a", "data", map("n", 1))), List.of());
                    };
                    Store plain = storeAt(env.get("ESDB_URL"), token);
                    List<Object> out = new ArrayList<>();
                    for (var opened : List.of(framework, app)) {
                        String name = "-" + out.size();
                        Appends fresh = opened.get();
                        Appends used = opened.get();
                        out.add(List.of(Judged.call(() -> { fresh.to("/row/dropped-new" + name); return 0; }), Judged.call(() -> { used.to("/row/first" + name); return 0; }),
                                Judged.call(() -> { used.to("/row/dropped-used" + name); return 0; }),
                                plain.load("/row/dropped-new" + name).size(), plain.load("/row/dropped-used" + name).size()));
                    }
                    return out;""");
            assertThat(store.requests).hasSize(6);
            for (int client = 0; client < 6; client += 3) {
                assertThat(store.requests.get(client + 2).port()).as("the connection of the write before").isEqualTo(store.requests.get(client + 1).port())
                        .isNotEqualTo(store.requests.get(client).port());
            }
        }
    }

    /** Catches an item that is judged by its first piece only: the items of an answer come cut anywhere. */
    @Test
    void itemsInPiecesAreJudgedLikeWholeOnes() {
        StandIn.Reply refused = StandIn.refusal("precondition-violated");
        List<StandIn.Reply> answers = List.of(StandIn.Reply.of(200, STORED + STORED + StandIn.END).inPieces(), StandIn.Reply.of(200, STORED + refused.body()).inPieces(),
                refused.inPieces(), StandIn.Reply.of(200, STORED).inPieces(), StandIn.Reply.of(200, STORED + "{\"type\":\"en").inPieces());
        Deque<StandIn.Reply> script = new ArrayDeque<>(answers);
        script.addAll(answers);
        String judged = "['passes', 'conflict', 'conflict', 'transient', 'transient']";
        try (StandIn store = StandIn.answering(request -> script.removeFirst())) {
            Drivers.answers(app(), Map.of(), Map.of("url", store.url()), "[" + judged + ", " + judged + "]", KIND + CLIENT + """
                    List<Object> read = new ArrayList<>();
                    List<Object> written = new ArrayList<>();
                    for (int n = 0; n < 5; n++) {
                        read.add(Judged.call(() -> client.read("/row/1", Set.of())));
                    }
                    for (int n = 0; n < 5; n++) {
                        written.add(Judged.call(() -> client.write(List.of(new com.opencqrs.esdb.client.EventCandidate("https://it", "/row/1", "test.row.a", Map.of())), List.of())));
                    }
                    return List.of(read, written);""");
        }
    }

    /** Catches a client that sends a call again by itself: a dropped write may be stored already. */
    @Test
    void aDroppedCallIsSentOnce() {
        Deque<StandIn.Reply> script = new ArrayDeque<>();
        for (int call = 0; call < 4; call++) {
            // The first answer leaves a connection that the second call uses again.
            script.addAll(List.of(StandIn.Reply.of(200, STORED + StandIn.END), StandIn.Reply.closed()));
        }
        try (StandIn store = StandIn.answering(request -> script.removeFirst())) {
            Drivers.answers(app(), Map.of(), Map.of("url", store.url()),
                    "['passes', 'transient', 'passes', 'transient', 'passes', 'transient', 'passes', 'transient']", KIND + CLIENT + """
                    Store own = storeAt((String) input.get("url"), "t");
                    List<Callable<?>> calls = List.of(
                            () -> client.write(List.of(new com.opencqrs.esdb.client.EventCandidate("https://it", "/row/1", "test.row.a", Map.of())), List.of()),
                            () -> client.read("/row/1", Set.of()),
                            () -> { own.append(List.of(map("source", "https://it", "subject", "/row/1", "type", "test.row.a", "data", map())), List.of()); return 0; },
                            () -> own.load("/row/1"));
                    List<Object> out = new ArrayList<>();
                    for (Callable<?> call : calls) {
                        out.add(Judged.call(call));
                        out.add(Judged.call(call));
                    }
                    return out;""");
            assertThat(store.requests).hasSize(8);
        }
    }

    /** Catches an answer that is not read to its end: every call then opens a connection of its own. */
    @Test
    void connectionIsUsedAgainAfterAGoodAndARefusedWrite() {
        try (Stores stores = Stores.fresh(false); BrokenWire wire = BrokenWire.relay(stores.env().get("ESDB_URL"))) {
            String url = "http://127.0.0.1:" + wire.port();
            Drivers.answers(app(), stores.env(), Map.of("url", url, "connections", wire.connections), "[[100, 100, 1], [100, 100, 1], [200, 1]]", KIND
                    + CLIENT.replace("\"t\"", "env.get(\"ESDB_API_TOKEN\")") + """
                    AtomicInteger connections = (AtomicInteger) input.get("connections");
                    Store own = storeAt((String) input.get("url"), env.get("ESDB_API_TOKEN"));
                    java.util.function.Function<java.util.function.IntFunction<Callable<?>>, Object> writes = write -> {
                        int before = connections.get();
                        List<Object> kinds = new ArrayList<>();
                        for (int n = 0; n < 200; n++) {
                            kinds.add(Judged.call(write.apply(n / 2)));
                        }
                        return List.of(Collections.frequency(kinds, "passes"), Collections.frequency(kinds, "conflict"), connections.get() - before);
                    };
                    Object framework = writes.apply(n -> () -> client.write(
                            List.of(new com.opencqrs.esdb.client.EventCandidate("https://it", "/row/f" + n, "test.row.a", Map.of("n", n))),
                            List.of(new com.opencqrs.esdb.client.Precondition.SubjectIsPristine("/row/f" + n))));
                    Object app = writes.apply(n -> () -> {
                        own.append(List.of(map("source", "https://it", "subject", "/row/a" + n, "type", "test.row.a", "data", map("n", n))),
                                List.of(map("type", "isSubjectPristine", "payload", map("subject", "/row/a" + n))));
                        return 0;
                    });
                    int before = connections.get();
                    Store reader = storeAt((String) input.get("url"), env.get("ESDB_API_TOKEN"));
                    int read = 0;
                    for (int n = 0; n < 200; n++) {
                        read += reader.load("/row/a" + n % 100).size();
                    }
                    return List.of(framework, app, List.of(read, connections.get() - before));""");
        }
    }

    /** Catches an OpenCQRS whose client calls the store on other paths than the two the app moves to v2. */
    @Test
    void theFrameworkCallsTheStoreOnThePathsTheAppMoves() throws java.io.IOException {
        assertThat(Bootstrap.OPENCQRS_VERSION).isEqualTo("2.0.0");
        assertThat(java.nio.file.Files.readString(java.nio.file.Path.of("build.gradle.kts")))
                .contains("appEventSourcingDb(\"com.opencqrs:framework-spring-boot-starter:" + Bootstrap.OPENCQRS_VERSION + "\")");
        try (StandIn store = StandIn.answering(request -> StandIn.Reply.of(200, STORED + StandIn.END))) {
            Drivers.answers(app(), Map.of(), Map.of("url", store.url()),
                    "[['/api/v1/health', '/api/v1/observe-events', '/api/v1/ping', '/api/v1/read-events', '/api/v1/read-subjects', '/api/v1/run-eventql-query',"
                            + " '/api/v1/verify-api-token', '/api/v1/write-events'], ['/api/v1/read-events', '/api/v1/write-events'], ['7', '7'],"
                            + " 'the app speaks the v2 API of the store only, not /api/v1/ping']", CLIENT + """
                    String code = new String(com.opencqrs.esdb.client.EsdbClient.class.getResourceAsStream("EsdbClient.class").readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1);
                    List<String> paths = java.util.regex.Pattern.compile("/api/[a-z0-9/-]+").matcher(code).results().map(found -> found.group()).distinct().sorted().toList();
                    String written = client.write(List.of(new com.opencqrs.esdb.client.EventCandidate("https://it", "/row/1", "test.row.a", Map.of())), List.of()).getFirst().id();
                    String read = client.read("/row/1", Set.of()).getFirst().id();
                    String refused = "sent";
                    try {
                        client.ping();
                    } catch (UnsupportedOperationException other) {
                        refused = other.getMessage();
                    }
                    return List.of(paths, Store.FRAMEWORK_PATHS.keySet().stream().sorted().toList(), List.of(written, read), refused);""");
            assertThat(store.requests.stream().map(request -> request.method() + " " + request.path()))
                    .containsExactly("POST /api/v2/data/write-events", "QUERY /api/v2/data/read-events");
        }
    }

    // blueprint-test: R3-9.probe-passes-on-the-real-store
    @Test
    void probePassesOnTheRealStore() {
        Drivers.fresh(app(), "['passes', 'misconfigured']", KIND + """
                return List.of(Judged.call(() -> storeAt(env.get("ESDB_URL"), env.get("ESDB_API_TOKEN")).probe()),
                        Judged.call(() -> storeAt(env.get("ESDB_URL"), "not-the-token").probe()));""");
    }

    // blueprint-test: R3-9.ping-is-never-called
    @Test
    void pingIsNeverCalled() {
        try (Stores stores = Stores.fresh(false); StandIn store = StandIn.before(stores.env().get("ESDB_URL"))) {
            Map<String, String> env = stores.env();
            env.put("ESDB_URL", store.url());
            env.put("APP_ROLE", "all");
            try (RunningApp running = app().start(env).ready()) {
                assertThat(running.get("/health").status()).isEqualTo(200);
            }
            assertThat(store.paths()).contains("/api/v2/system/verify-token").noneMatch(path -> path.endsWith("/ping") || path.startsWith("/api/v1"));
        }
    }

    // blueprint-test: S4.silent-eventsourcingdb-ends-the-call
    @Test
    void silentEventSourcingDbEndsTheCall() {
        try (Stores stores = Stores.fresh(false); BrokenWire wire = BrokenWire.relay(stores.env().get("ESDB_URL"))) {
            Map<String, String> env = stores.env();
            String plain = env.get("ESDB_URL");
            env.put("ESDB_URL", "http://127.0.0.1:" + wire.port());
            Drivers.answers(app(), env, Map.of("plain", plain, "silence", (Runnable) () -> wire.silent = true),
                    "[['transient in time', 'transient in time', 'transient in time', 'transient in time', 'transient in time', 'transient in time',"
                            + " 'transient in time'], 'open']", KIND + """
                    beans();
                    long last = append("/row/1", "test.row.a", map("n", 1));
                    var quiet = storeAt((String) input.get("plain"), env.get("ESDB_API_TOKEN")).observe(last);
                    AtomicReference<Object> ended = new AtomicReference<>("open");
                    Thread waiting = Thread.startVirtualThread(() -> {
                        try {
                            while (quiet.next() != null) {
                            }
                            ended.compareAndSet("open", "closed");
                        } catch (Throwable failure) {
                            ended.compareAndSet("open", String.valueOf(failure));
                        }
                    });
                    ((Runnable) input.get("silence")).run();
                    Store store = store();
                    List<Callable<?>> calls = List.of(
                            () -> store.load("/row/1"),
                            () -> append("/row/2", "test.row.a", map("n", 2)),
                            () -> store.query(List.of(new Store.Clause("test.row.a", Map.of()))),
                            () -> store.head(),
                            () -> store.recent(3),
                            () -> store.probe(),
                            () -> store.observe(null).next());
                    long start = System.nanoTime();
                    List<Object> got = new CopyOnWriteArrayList<>(Collections.nCopies(calls.size(), "open"));
                    List<Thread> threads = new ArrayList<>();
                    for (int i = 0; i < calls.size(); i++) {
                        int at = i;
                        threads.add(Thread.startVirtualThread(() -> got.set(at, Judged.call(calls.get(at)))));
                    }
                    for (Thread thread : threads) {
                        thread.join();
                    }
                    until(Math.max(1, 25_000 - (System.nanoTime() - start) / 1_000_000), () -> false);
                    Object after = ended.get();
                    quiet.close();
                    return List.of(got, after);""");
        }
    }

    // blueprint-test: S5.each-command-is-one-write-request
    @Test
    void eachCommandIsOneWriteRequest() {
        Map<String, Object> text = Map.of("text", Models.STRING);
        Map<String, Object> raised = Map.of("board", Models.STRING, "text", Models.STRING);
        GeneratedApp app = Models.app(false, Models.aggregate("ticket", raised), Models.event("ticket", "ticket-raised", raised),
                Models.command("ticket", "raise-ticket", "ticket-raised", raised), Models.aggregate("board", text),
                Models.event("board", "board-opened", Map.of()), Models.command("board", "open-board", "board-opened", Map.of()),
                Models.event("board", "ticket-noted", text), Models.command("board", "note-ticket", "ticket-noted", text),
                Models.policy("note-on-ticket", Models.at("ticket", "event", "ticket-raised"), Models.at("board", "command", "note-ticket"),
                        Map.of("mapping", "{ id: board, text: text }")));
        try (Stores stores = Stores.fresh(false); StandIn store = StandIn.before(stores.env().get("ESDB_URL"))) {
            Map<String, String> env = stores.env();
            env.put("ESDB_URL", store.url());
            Drivers.answers(app, env, Map.of(), "true", """
                    positions();
                    for (String board : List.of("b1", "b2")) {
                        append("/board/" + board, "lab.board.board-opened", map("id", board));
                    }
                    for (int n = 1; n <= 5; n++) {
                        append("/ticket/t" + n, "lab.ticket.ticket-raised", map("id", "t" + n, "board", n % 2 == 1 ? "b1" : "b2", "text", "text " + n));
                    }
                    long last = store().head();
                    run(beans().getBeansOfType(Subscription.Definition.class).values().stream().filter(each -> each.id().equals("policy_note_on_ticket_1")).findFirst().orElseThrow());
                    return until(20_000, () -> cursor().load("policy_note_on_ticket_1") instanceof Long at && at >= last);""");
            List<String> sent = store.requests.stream().filter(request -> request.path().equals("/api/v2/data/write-events"))
                    .map(StandIn.Request::body).filter(body -> body.contains("ticket-noted")).toList();
            assertThat(sent).hasSize(5).allSatisfy(body -> assertThat((List<?>) Vectors.object(Family.JSON.readValue(body, Object.class)).get("events")).hasSize(1));
            assertThat(sent.stream().filter(body -> body.contains("/board/b1")).map(body -> body.replaceAll("(?s).*text (\\d).*", "$1"))).containsExactly("1", "3", "5");
            assertThat(sent.stream().filter(body -> body.contains("/board/b2")).map(body -> body.replaceAll("(?s).*text (\\d).*", "$1"))).containsExactly("2", "4");
        }
    }
}
