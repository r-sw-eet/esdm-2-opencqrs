package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** What the HTTP side takes, refuses and tells before a command or a query runs. */
class HttpEdgeTest {

    private static final String TOO_LARGE = "{'error': 'BODY_TOO_LARGE', 'message': 'The request body has more than 1048576 bytes', 'details': {'errorCode': 'BODY_TOO_LARGE'}}";
    private static final String NO_JSON = "[400, 'The request body is not valid JSON', 'INVALID_BODY']";
    private static final String NOWHERE = "{'error': 'NOT_FOUND', 'message': 'There is nothing at this path', 'details': {'errorCode': 'NOT_FOUND'}}";
    private static final String UNAVAILABLE = "{'error': 'SERVICE_UNAVAILABLE', 'message': 'A store gave no answer in time', 'details': {'errorCode': 'STORE_UNAVAILABLE'}}";

    /** Asks an app on fresh stores and returns how many events it stored. */
    private static int stored(GeneratedApp app, Map<String, ?> input, String expected, String body, String... kits) {
        try (Stores stores = Stores.fresh(app.postgres)) {
            Drivers.answers(app, stores.env(), input, expected, body, kits);
            return stores.sources().size();
        }
    }

    // blueprint-test: R11-20.body-above-the-limit-is-413
    @Test
    void bodyAboveTheLimitIs413() {
        for (boolean postgres : VectorsTest.TARGETS) {
            int stored = stored(GeneratedApp.of("external-systems", postgres), Map.of(),
                    "[200, 200, [413, %1$s], [413, %1$s], [413, %1$s], [413, %1$s], 200]".formatted(TOO_LARGE), """
                    web();
                    positions();
                    int limit = 1_048_576;
                    java.util.function.BiFunction<String, Integer, byte[]> body = (id, size) -> {
                        byte[] text = ("{\\"id\\":\\"" + id + "\\",\\"name\\":\\"Firma\\",\\"email\\":\\"a@example.org\\"}").getBytes();
                        byte[] filled = Arrays.copyOf(text, size);
                        Arrays.fill(filled, text.length, size, (byte) ' ');
                        return filled;
                    };
                    java.util.function.Function<byte[], Object> streamed = java.io.ByteArrayInputStream::new;
                    String path = "/listing/list-company";
                    List<Object> out = new ArrayList<>();
                    out.add(post(path, body.apply("a", limit)).status());
                    out.add(post(path, streamed.apply(body.apply("b", limit))).status());
                    for (Object large : List.of(body.apply("c", limit + 1), streamed.apply(body.apply("d", limit + 1)), body.apply("e", 17 * limit))) {
                        Answered answer = post(path, large);
                        out.add(List.of(answer.status(), answer.body()));
                    }
                    Answered hook = post("/hooks/psp/payment-settled", body.apply("f", limit + 1));
                    out.add(List.of(hook.status(), hook.body()));
                    out.add(get("/health").status());
                    return out;""");
            assertThat(stored).isEqualTo(2);
        }
    }

    // blueprint-test: R11-20.event-above-the-limit-of-the-store-is-413
    @Test
    void eventAboveTheLimitOfTheStoreIs413() {
        String large = TOO_LARGE.replace("The request body has more than 1048576 bytes", "An event of this command is larger than the event store accepts");
        assertThat(stored(GeneratedApp.of("external-systems", false), Map.of(), "[[413, " + large + "], 200]", """
                web();
                positions();
                Answered answer = post("/listing/list-company", map("id", "a", "name", "x".repeat(100_000), "email", "a@example.org"));
                return List.of(List.of(answer.status(), answer.body()), post("/listing/list-company", map("id", "a", "name", "x", "email", "a@example.org")).status());"""))
                .isEqualTo(1);
        assertThat(stored(GeneratedApp.of("courses", false), Map.of(), "[[413, " + large + "], 200]", """
                web();
                positions();
                Object course = post("/enrolment/open-course", map("title", "Yoga", "seats", 5)).body().get("id");
                Answered answer = post("/enrolment/book-seat", map("course", course, "student", "x".repeat(100_000), "price", 1));
                return List.of(List.of(answer.status(), answer.body()), post("/enrolment/book-seat", map("course", course, "student", "x", "price", 1)).status());"""))
                .isEqualTo(2);
    }

    /** Catches a 500 for the key of a boundary that fits the query that reads it, but not the precondition of the write. */
    @Test
    void preconditionAboveTheLimitOfTheStoreIs413() {
        String large = TOO_LARGE.replace("The request body has more than 1048576 bytes", "An event of this command is larger than the event store accepts");
        try (Stores stores = Stores.fresh(false); StandIn store = StandIn.before(stores.env().get("ESDB_URL"))) {
            store.instead = request -> request.path().equals("/api/v2/data/write-events") ? StandIn.refusal("query-too-long") : null;
            Map<String, String> env = stores.env();
            env.put("ESDB_URL", store.url());
            Drivers.answers(GeneratedApp.of("external-systems", false), env, Map.of(), "[413, " + large + "]", """
                    web();
                    positions();
                    Answered answer = post("/listing/list-company", map("id", "a", "name", "x", "email", "a@example.org"));
                    return List.of(answer.status(), answer.body());""");
        }
    }

    // blueprint-test: R11-20.too-large-event-of-a-reaction-counts
    @Test
    void tooLargeEventOfAReactionCounts() {
        Drivers.fresh(GeneratedApp.of("library", false), "[true, ['halted', 2, 3], true, 0, true, [1, 3]]", """
                feed3();
                shortPauses();
                follow(new Numbered(n -> {
                    if (n == 2) {
                        append("/row/large", "test.row.b", map("text", "x".repeat(100_000)));
                    }
                }));
                boolean halted = state("halted");
                List<Object> status = status();
                boolean named = stored().getString("error").contains("event is too large");
                Object code = repair("skip", idOf(2)).get("code");
                return List.of(halted, status, named, code, quiet(3), handled.stream().distinct().sorted().toList());""", "Feeds");
    }

    // blueprint-test: R11-36.body-that-is-no-utf-8-is-400
    @Test
    void bodyThatIsNoUtf8Is400() {
        for (boolean postgres : VectorsTest.TARGETS) {
            int stored = stored(GeneratedApp.of("external-systems", postgres), Map.of(),
                    "[%1$s, %1$s, %1$s, %1$s, %1$s, 200, ['ä']]".formatted(NO_JSON), """
                    web();
                    positions();
                    List<Object> out = new ArrayList<>();
                    for (String name : List.of("ff", "c3", "c0af", "eda080", "f4908080", "c3a4")) {
                        var body = new java.io.ByteArrayOutputStream();
                        body.write("{\\"id\\":\\"a\\",\\"name\\":\\"".getBytes());
                        body.write(HexFormat.of().parseHex(name));
                        body.write("\\",\\"email\\":\\"a@example.org\\"}".getBytes());
                        Answered answer = post("/listing/list-company", body.toByteArray());
                        out.add(answer.status() == 200 ? 200 : List.of(answer.status(), answer.body().get("message"), answer.code()));
                    }
                    out.add(store().load("/company/a").stream().map(event -> event.payload().get("name")).toList());
                    return out;""");
            assertThat(stored).isEqualTo(1);
        }
    }

    // blueprint-test: R11-36.marked-or-encoded-body-is-400
    @Test
    void markedOrEncodedBodyIs400() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("external-systems", postgres);
            try (Stores stores = Stores.fresh(postgres)) {
                Drivers.answers(app, stores.env(), Map.of(), "true", "beans(); positions(); return true;");
                Map<String, String> env = stores.env();
                env.putAll(Map.of("APP_ROLE", "api", "PSP_WEBHOOK_SECRET", "s3"));
                try (RunningApp api = app.start(env).ready()) {
                    byte[] company = "{\"id\":\"a\",\"name\":\"Firma\",\"email\":\"a@example.org\"}".getBytes();
                    byte[] payment = "{\"paymentId\":\"p1\",\"amount\":5}".getBytes();
                    String list = "/listing/list-company";
                    String hook = "/hooks/psp/payment-settled";
                    String[] gzip = {"Content-Encoding", "gzip"};
                    List<RunningApp.Answer> refused = List.of(api.postBytes(list, marked(company)), api.postBytes(list, packed(company), gzip), api.postBytes(list, company, gzip),
                            api.postBytes(list, packed(new byte[0], 50 * 1_048_576), gzip),
                            api.postBytes(hook, marked(payment), "X-Signature", CommandTest.signature("s3", marked(payment))),
                            api.postBytes(hook, packed(payment), "Content-Encoding", "gzip", "X-Signature", CommandTest.signature("s3", packed(payment))));
                    for (RunningApp.Answer answer : refused) {
                        assertThat(answer.status()).as(answer.toString()).isEqualTo(400);
                        assertThat(answer.errorCode()).isEqualTo("INVALID_BODY");
                    }
                    assertThat(stores.sources()).isEmpty();
                    assertThat(api.postBytes(list, company, "Content-Encoding", "identity").status()).isEqualTo(200);
                    assertThat(stores.sources()).hasSize(1);
                }
            }
        }
    }

    private static byte[] marked(byte[] body) {
        byte[] out = new byte[body.length + 3];
        System.arraycopy(new byte[] {(byte) 0xef, (byte) 0xbb, (byte) 0xbf}, 0, out, 0, 3);
        System.arraycopy(body, 0, out, 3, body.length);
        return out;
    }

    private static byte[] packed(byte[] body) {
        return packed(body, 0);
    }

    /** The body and then blanks, packed with gzip. */
    private static byte[] packed(byte[] body, int blanks) {
        var out = new java.io.ByteArrayOutputStream();
        try (var gzip = new java.util.zip.GZIPOutputStream(out)) {
            gzip.write(body);
            byte[] blank = new byte[blanks];
            java.util.Arrays.fill(blank, (byte) ' ');
            gzip.write(blank);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    // blueprint-test: R11-37.correlation-header-counts-when-it-is-plain
    @Test
    void correlationHeaderCountsWhenItIsPlain() {
        Drivers.fresh("external-systems", "['%s', 'ulid', 'second', 'third', 'ulid', 'ulid']".formatted("x".repeat(200)), """
                web();
                positions();
                int port = Integer.parseInt(beans().getEnvironment().getProperty("local.server.port"));
                List<Object> out = new ArrayList<>();
                int n = 0;
                for (List<String> headers : List.of(List.of("x-correlation-id: " + "x".repeat(200)), List.of("x-correlation-id: " + "x".repeat(201)),
                        List.of("x-correlation-id: ", "x-request-id: second"), List.of("x-correlation-id: two words", "request-id: third"),
                        List.of("x-correlation-id: caf\\u00e9"), List.<String>of())) {
                    String id = "c" + n++;
                    String body = "{\\"id\\":\\"" + id + "\\",\\"name\\":\\"Firma\\",\\"email\\":\\"a@example.org\\"}";
                    StringBuilder head = new StringBuilder("POST /listing/list-company HTTP/1.1\\r\\nhost: it\\r\\nconnection: close\\r\\ncontent-type: application/json\\r\\ncontent-length: "
                            + body.length() + "\\r\\n");
                    headers.forEach(header -> head.append(header).append("\\r\\n"));
                    String answer;
                    try (var socket = new java.net.Socket("127.0.0.1", port)) {
                        socket.getOutputStream().write((head + "\\r\\n" + body).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        answer = new String(socket.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    }
                    String given = answer.lines().filter(line -> line.toLowerCase().startsWith("x-correlation-id:")).map(line -> line.substring(17).strip()).findFirst().orElse("none");
                    String kept = String.valueOf(((Map<?, ?>) store().load("/company/" + id).getFirst().data().get(Write.META)).get("correlationid"));
                    out.add(!answer.startsWith("HTTP/1.1 200") ? answer : !given.equals(kept) ? given + " but stored " + kept : given.matches("[0-9A-HJKMNP-TV-Z]{26}") ? "ulid" : given);
                }
                return out;""");
    }

    // blueprint-test: R9-13.half-a-character-is-refused
    @Test
    void halfACharacterIsRefused() {
        Drivers.fresh("courses", "['400 refused', '400 refused', '400 refused', 200, ['😀']]", """
                web();
                positions();
                List<Object> out = new ArrayList<>();
                Object id = null;
                for (String body : List.of("{'title':'a\\\\ud83d','seats':5}", "{'title':'a','seats':5,'details':{'list':[{'note':'\\\\ude00'}]}}",
                        "{'title':'a','seats':5,'details':{'\\\\ud83d':1}}", "{'title':'\\\\ud83d\\\\ude00','seats':5}")) {
                    Answered answer = post("/enrolment/open-course", body.replace('\\'', '"'));
                    id = answer.body().get("id");
                    out.add(answer.status() == 400 && List.of("INVALID_INPUT", "INVALID_BODY").contains(answer.code()) ? "400 refused" : answer.status());
                }
                out.add(store().recent(10).size() == 1 ? store().load("/course/" + id).stream().map(event -> event.payload().get("title")).toList() : store().recent(10).size());
                return out;""");
    }

    // blueprint-test: R9-7.console-routes-need-the-switch
    @Test
    void consoleRoutesNeedTheSwitch() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                for (String value : new String[] {null, "", "1", "TRUE", "true ", "true"}) {
                    Map<String, String> env = stores.env();
                    if (value != null) {
                        env.put("DEV_CONSOLE", value);
                    }
                    boolean open = "true".equals(value);
                    Drivers.answers(GeneratedApp.of("courses", postgres), env, Map.of(), open ? "[200, 200, 200, 200, '*']" : "[404, 404, 404, 200, 'none']", """
                            web();
                            positions();
                            List<Object> out = new ArrayList<>();
                            for (String path : List.of("/_dev/catalog", "/_dev/events", "/_dev/bpmn", "/enrolment/list-courses")) {
                                Answered answer = get(path, "Origin", "http://localhost:5173");
                                out.add(answer.status());
                                if (path.startsWith("/enrolment")) {
                                    out.add(answer.headers().firstValue("access-control-allow-origin").orElse("none"));
                                }
                            }
                            return out;""");
                }
            }
        }
    }

    // blueprint-test: R9-8.ready-once-the-worker-has-started
    @Test
    void readyOnceTheWorkerHasStarted() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("courses", postgres);
            try (Stores stores = Stores.fresh(postgres)) {
                Map<String, String> env = stores.env();
                env.put("APP_ROLE", "api");
                try (RunningApp api = app.start(env).serving()) {
                    for (String step : new String[] {"", "new Upgrade(store0()).run(ReadModels.ALL); return 1;"}) {
                        if (!step.isEmpty()) {
                            app.ask(stores.env(), Map.of(), step);
                        }
                        RunningApp.Answer early = api.get("/health/ready");
                        assertThat(early.status()).as(early.toString()).isEqualTo(503);
                        assertThat(early.errorCode()).isEqualTo("STARTING");
                        assertThat(early.raw().headers().firstValue("Retry-After")).contains("1");
                    }
                    app.ask(stores.env(), Map.of(), "beans(); positions(); return 1;");
                    RunningApp.Answer ready = api.get("/health/ready");
                    assertThat(ready.status()).as(ready.toString()).isEqualTo(200);
                    assertThat(ready.body()).isEqualTo(Map.of("ready", true));
                }
            }
        }
    }

    // blueprint-test: R10-16.unknown-path-has-the-envelope
    @Test
    void unknownPathHasTheEnvelope() {
        String answer = "[404, true, " + NOWHERE + "]";
        Drivers.fresh("courses", "[" + (answer + ", ").repeat(5) + answer + "]", """
                web();
                positions();
                List<Object> out = new ArrayList<>();
                for (String path : List.of("/", "/no/such/path", "/_dev/catalog", "/_dev/events", "/enrolment/open-course", "POST /enrolment/no-such-command")) {
                    Answered answer = path.startsWith("POST ") ? post(path.substring(5), map()) : get(path);
                    out.add(List.of(answer.status(), answer.headers().firstValue("Content-Type").orElse("").startsWith("application/json"), answer.body()));
                }
                return out;""");
    }

    // blueprint-test: R11-31.lost-read-store-answers-503-in-5-s
    // blueprint-test: R11-33.answers-name-no-host
    @Test
    void lostReadStoreAnswers503In5S() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres); BrokenWire wire = BrokenWire.relay(stores.env().get("MONGO_URL"))) {
                Map<String, String> env = stores.env();
                env.put("MONGO_URL", "mongodb://127.0.0.1:" + wire.port() + "/");
                Drivers.answers(GeneratedApp.of("search", postgres), env, Map.of("sever", (Runnable) wire::close, "host", "127.0.0.1:" + wire.port()),
                        "[200, 503, %1$s, true, 503, %1$s, 200, true]".formatted(UNAVAILABLE), """
                        web();
                        positions();
                        List<Object> out = new ArrayList<>();
                        out.add(get("/listing/find-companies").status());
                        List<String> lines = logged(null);
                        ((Runnable) input.get("sever")).run();
                        get("/listing/find-companies");
                        long start = System.nanoTime();
                        Answered query = get("/listing/find-companies");
                        long millis = (System.nanoTime() - start) / 1_000_000;
                        out.addAll(List.of(query.status(), query.body(), millis >= 4_000 && millis < 20_000 ? (Object) true : millis));
                        Answered subscriptions = get("/health/subscriptions");
                        out.addAll(List.of(subscriptions.status(), subscriptions.body(), get("/health").status()));
                        out.add(lines.stream().anyMatch(line -> line.contains((String) input.get("host"))));
                        return out;""");
            }
        }
    }

    // blueprint-test: R11-32.span-has-no-query
    @Test
    void spanHasNoQuery() {
        Drivers.fresh("search", "[[200, 404], [['/listing/find-companies', '/listing/find-companies'], ['/nothing', '/nothing']], false]", """
                web();
                positions();
                record();
                List<Object> statuses = List.of(get("/listing/find-companies?q=geheim&districts=Hamm").status(), get("/nothing?card=4711").status());
                until(5_000, () -> spans("HTTP").size() == 2);
                List<Object> paths = new ArrayList<>();
                for (Object span : spans("HTTP")) {
                    Map<?, ?> attributes = (Map<?, ?>) ((List<?>) span).get(3);
                    paths.add(List.of(attributes.get("http.target"), attributes.get("url.path")));
                }
                String all = String.valueOf(spans(""));
                return List.of(statuses, paths, all.contains("geheim") || all.contains("Hamm") || all.contains("4711"));""", "Spans");
    }
}
