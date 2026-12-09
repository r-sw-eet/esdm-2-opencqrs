package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.checkAll;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.inputs;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.load;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.object;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The shared vectors of the write side: failures, errors, payloads, boundaries, state machines and the stored event. */
class WriteVectorsTest {

    private static Vectors.Suite part(Vectors.Suite suite, java.util.function.Predicate<Vectors.Case> wanted) {
        List<Vectors.Case> cases = suite.cases().stream().filter(wanted).toList();
        assertThat(cases).isNotEmpty();
        return new Vectors.Suite(suite.name(), suite.data(), cases);
    }

    // blueprint-test: V.store-time
    @Test
    void storeTime() {
        Vectors.Suite suite = load("store-time");
        checkAll(suite, GeneratedApp.of("library", false).ask(Map.of(), Map.of("cases", inputs(suite)), """
                List<Object> out = new ArrayList<>();
                for (Object one : (List<?>) input.get("cases")) {
                    out.add(map("value", Times.text(Store.event(map("id", "1", "type", "t", "subject", "/a/1", "time", ((Map<?, ?>) one).get("time"),
                            "data", Map.of())).time())));
                }
                return out;"""));
        try (Stores stores = Stores.fresh(true)) {
            // PostgreSQL keeps six digits of a second, so that is what it writes.
            checkAll(suite, GeneratedApp.of("library", true).ask(stores.env(), Map.of("cases", inputs(suite)), """
                    store();
                    List<Object> out = new ArrayList<>();
                    int n = 0;
                    for (Object one : (List<?>) input.get("cases")) {
                        String time = ((String) ((Map<?, ?>) one).get("time")).replaceAll("([.][0-9]{6})[0-9]+", "$1");
                        try (var insert = sql().prepareStatement("INSERT INTO eventstore (source, subject, type, data, playhead, recorded_on)"
                                + " VALUES ('s', ?, 't', '{}', 1, ?::timestamptz)")) {
                            insert.setString(1, "/a/" + ++n);
                            insert.setString(2, time);
                            insert.execute();
                        }
                        out.add(map("value", Times.text(store().load("/a/" + n).getFirst().time())));
                    }
                    return out;"""));
        }
    }

    private static final String FAILURES = """
            class Build {
                Throwable of(Map<?, ?> i) throws Exception {
                    int status = i.get("status") instanceof Number n ? n.intValue() : 0;
                    return switch ((String) i.get("source")) {
                        case "mongodb" -> {
                            var failure = new com.mongodb.MongoCommandException(new org.bson.BsonDocument("ok", new org.bson.BsonInt32(0))
                                    .append("code", new org.bson.BsonInt32(((Number) i.get("code")).intValue()))
                                    .append("errmsg", new org.bson.BsonString("connection refused")), new com.mongodb.ServerAddress());
                            ((List<?>) i.get("labels")).forEach(label -> failure.addLabel((String) label));
                            yield failure;
                        }
                        case "pool" -> i.get("store").equals("mongodb")
                                ? new com.mongodb.MongoTimeoutException("Timed out waiting for a connection from the pool") : pool();
                        case "eventsourcingdb", "postgresql" -> store(i, status);
                        case "transport" -> transport((String) i.get("failure"));
                        case "app" -> app((String) i.get("errorCode"));
                        case "handler" -> new RuntimeException((String) i.get("message"));
                        case "wrapped" -> {
                            Map<?, ?> root = (Map<?, ?>) i.get("root");
                            Throwable inner = of(root);
                            inner = root.get("source").equals("transport") ? inner.getCause() : inner;
                            for (int link = 0; link < ((Number) i.get("links")).intValue(); link++) {
                                inner = new RuntimeException("link " + link, inner);
                            }
                            yield inner;
                        }
                        default -> throw new IllegalArgumentException("unknown source " + i);
                    };
                }

                Throwable app(String code) {
                    return switch (code) {
                        case "ILLEGAL_TRANSITION" -> Errors.illegalTransition("c", "s");
                        case "GUARD_VIOLATION" -> Errors.guardViolation("c", "g");
                        case "INVARIANT_VIOLATION" -> Boundaries.refuse("c", "b", "i");
                        case "SUBJECT_NOT_PRISTINE" -> Errors.subjectNotPristine(() -> "/a/1");
                        case "INVALID_ID" -> Errors.invalidId();
                        case "INVALID_INPUT" -> Errors.invalidInput("m");
                        case "SCHEMA_MISMATCH" -> new EventSchemas.Mismatch("t", new EventSchemas.Issue(List.of("a"), "m"));
                        case "CONCURRENCY_CONFLICT" -> Errors.concurrencyConflict("c", null);
                        case "CONCURRENT_WRITE" -> Errors.concurrentWrite("c", "b", null);
                        default -> throw new IllegalArgumentException(code);
                    };
                }

                Throwable transport(String failure) {
                    Exception cause = switch (failure) {
                        case "connection-refused" -> new java.net.ConnectException("Connection refused");
                        case "connection-reset" -> new java.net.SocketException("Connection reset");
                        case "broken-pipe" -> new java.io.IOException("Broken pipe");
                        case "closed-by-peer" -> new java.io.IOException("HTTP/1.1 header parser received no bytes", new java.io.EOFException("EOF reached while reading"));
                        case "body-ends-early" -> new java.io.IOException("chunked transfer encoding, state: READING_LENGTH", new java.io.EOFException("EOF reached while reading"));
                        case "timeout" -> new java.net.http.HttpTimeoutException("request timed out");
                        case "tls-closed-by-peer" -> new javax.net.ssl.SSLException("closing inbound before receiving peer's close_notify");
                        case "malformed-http" -> new java.net.ProtocolException("Invalid status line: \\"SSH-2.0\\"");
                        case "tls-handshake" -> new javax.net.ssl.SSLHandshakeException("Remote host terminated the handshake");
                        case "tls-certificate" -> new javax.net.ssl.SSLHandshakeException("PKIX path building failed");
                        case "tls-version" -> new javax.net.ssl.SSLHandshakeException("Received fatal alert: protocol_version");
                        default -> throw new IllegalArgumentException(failure);
                    };
                    return wrap(cause);
                }
            STORE
            }
            List<Object> out = new ArrayList<>();
            for (Object one : (List<?>) input.get("cases")) {
                Throwable failure = new Build().of((Map<?, ?>) one);
                Failure.Kind kind = Failure.classify(failure);
                out.add(map("value", kind == Failure.Kind.TRANSIENT ? "transient" : kind == Failure.Kind.REFUSAL ? "final"
                        : Failure.misconfigured(failure) ? "misconfigured" : "counted"));
            }
            return out;""";

    private static final String ESDB_FAILURES = """
                Throwable pool() { throw new IllegalArgumentException("no such pool here"); }
                Throwable store(Map<?, ?> i, int status) {
                    if (i.get("code") == null) {
                        return new Store.Rejected(status, (String) i.get("body"));
                    }
                    try {
                        new Store.Items().take(("{\\"type\\":\\"error\\",\\"data\\":{\\"code\\":\\"https://docs.eventsourcingdb.io/errors/" + i.get("code")
                                + "\\",\\"description\\":\\"no\\"}}\\n{\\"type\\":\\"end\\",\\"data\\":{}}\\n").getBytes());
                    } catch (Exception refused) {
                        return refused;
                    }
                    throw new AssertionError("not refused: " + i);
                }
                Throwable wrap(Exception cause) { return new com.opencqrs.esdb.client.ClientException.TransportException("failed", cause); }
            """;
    private static final String POSTGRES_FAILURES = """
                Throwable pool() {
                    return new IllegalStateException("read", new java.sql.SQLTransientConnectionException("commands - Connection is not available, request timed out after 10000ms"));
                }
                Throwable store(Map<?, ?> i, int status) {
                    return new IllegalStateException("read", new org.postgresql.util.PSQLException("connection refused",
                            java.util.Arrays.stream(org.postgresql.util.PSQLState.values()).filter(s -> s.getState().equals(i.get("sqlstate"))).findFirst().orElse(null)) {
                        @Override public String getSQLState() { return (String) i.get("sqlstate"); }
                    });
                }
                Throwable wrap(Exception cause) {
                    return new org.postgresql.util.PSQLException("The connection attempt failed.", org.postgresql.util.PSQLState.CONNECTION_FAILURE, cause);
                }
            """;

    private static boolean ofTarget(Map<String, Object> input, boolean postgres) {
        Map<String, Object> asked = input.containsKey("root") ? object(input.get("root")) : input;
        String store = asked.get("source").equals("pool") ? (String) asked.get("store") : (String) asked.get("source");
        return !store.equals(postgres ? "eventsourcingdb" : "postgresql");
    }

    // blueprint-test: V.classify
    @Test
    void classify() {
        Vectors.Suite suite = load("classify");
        for (boolean postgres : VectorsTest.TARGETS) {
            Vectors.Suite mine = part(suite, one -> ofTarget(one.input(), postgres));
            checkAll(mine, GeneratedApp.of("library", postgres).ask(Map.of(), Map.of("cases", inputs(mine)),
                    FAILURES.replace("STORE", postgres ? POSTGRES_FAILURES : ESDB_FAILURES)));
        }
    }

    // blueprint-test: V.error-envelope
    @Test
    void errorEnvelope() {
        Vectors.Suite suite = load("error-envelope");
        for (boolean postgres : VectorsTest.TARGETS) {
            checkAll(suite, GeneratedApp.of("library", postgres).ask(Map.of(), Map.of("cases", inputs(suite)), """
                    List<Object> advice = List.of(new app.library.config.ApiExceptionHandler());
                    List<Object> out = new ArrayList<>();
                    for (Object one : (List<?>) input.get("cases")) {
                        Map<?, ?> i = (Map<?, ?>) one;
                        String command = (String) i.get("command");
                        String code = String.valueOf(i.get("errorCode"));
                        org.springframework.http.ResponseEntity<?> answer = null;
                        if (code.equals("UNAUTHORIZED")) {
                            var nothing = new jakarta.servlet.ServletInputStream() {
                                public int read() {
                                    return -1;
                                }

                                public boolean isFinished() {
                                    return true;
                                }

                                public boolean isReady() {
                                    return true;
                                }

                                public void setReadListener(jakarta.servlet.ReadListener listener) {}
                            };
                            var unsigned = (jakarta.servlet.http.HttpServletRequest) java.lang.reflect.Proxy.newProxyInstance(Errors.class.getClassLoader(),
                                    new Class<?>[] {jakarta.servlet.http.HttpServletRequest.class}, (self, method, arguments) -> switch (method.getName()) {
                                        case "getInputStream" -> nothing;
                                        case "getContentLengthLong" -> 0L;
                                        default -> null;
                                    });
                            answer = new app.library.external.WebhookController(null, null).paymentsReceiveFeePaid(unsigned, null);
                        } else {
                            Exception failure = switch (code) {
                                case "ILLEGAL_TRANSITION" -> Errors.illegalTransition(command, i.get("state") == null ? "undefined" : (String) i.get("state"));
                                case "GUARD_VIOLATION" -> Errors.guardViolation(command, (String) i.get("guard"));
                                case "INVARIANT_VIOLATION" -> i.get("boundary") == null ? Errors.invariantViolation(command, (String) i.get("invariant"))
                                        : Boundaries.refuse(command, (String) i.get("boundary"), (String) i.get("invariant"));
                                case "SUBJECT_NOT_PRISTINE" -> Errors.subjectNotPristine(() -> (String) i.get("subject"));
                                case "CONCURRENCY_CONFLICT" -> Errors.concurrencyConflict(command, null);
                                case "CONCURRENT_WRITE" -> Errors.concurrentWrite(command, (String) i.get("boundary"), null);
                                case "INVALID_ID" -> i.get("limit") == null ? Errors.invalidId() : Errors.invalidId(((Number) i.get("limit")).intValue());
                                case "BODY_TOO_LARGE" -> i.get("limit") == null ? Errors.eventTooLarge(null) : new Body.TooLarge();
                                case "NOT_FOUND" -> new org.springframework.web.servlet.resource.NoResourceFoundException(org.springframework.http.HttpMethod.GET, "/x", "x");
                                case "null" -> new RuntimeException((String) i.get("message"),
                                        i.get("cause") == null ? null : new RuntimeException((String) i.get("cause")));
                                default -> throw new IllegalArgumentException("unknown code " + one);
                            };
                            for (Object handler : advice) {
                                var method = new org.springframework.web.method.annotation.ExceptionHandlerMethodResolver(handler.getClass()).resolveMethod(failure);
                                if (method != null && answer == null) {
                                    answer = (org.springframework.http.ResponseEntity<?>) (method.getParameterCount() == 1 ? method.invoke(handler, failure)
                                            : method.invoke(handler, failure, null));
                                }
                            }
                        }
                        out.add(map("value", map("status", answer.getStatusCode().value(), "body", answer.getBody())));
                    }
                    return out;"""));
        }
    }

    // blueprint-test: V.check-payload
    @Test
    void checkPayload() {
        Vectors.Suite suite = load("check-payload");
        String event = "apiVersion: schema.esdm.io/core/v1\nkind: event\nname: task-checked\nscope:\n  domain: todo\n  boundedContext: tasks\n"
                + "  aggregate: task\ndata: " + Family.JSON.writeValueAsString(suite.data().get("schema")) + "\n---\n";
        String anchor = "apiVersion: schema.esdm.io/core/v1\nkind: event\nname: task-renamed\n";
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("todo", postgres, new GeneratedApp.Edit("model/todo.esdm.yaml", anchor, event + anchor));
            checkAll(suite, app.ask(Map.of(), Map.of("cases", inputs(suite)), """
                    List<Object> out = new ArrayList<>();
                    for (Object one : (List<?>) input.get("cases")) {
                        Object payload = ((Map<?, ?>) one).get("payload");
                        String before = JSON.writeValueAsString(payload);
                        try {
                            EventSchemas.check("todo.task.task-checked", payload);
                            out.add(map("value", before.equals(JSON.writeValueAsString(payload)) ? "accepted" : "changed"));
                        } catch (EventSchemas.Mismatch refused) {
                            out.add(map("error", "SCHEMA_MISMATCH", "path", refused.path()));
                        }
                    }
                    return out;"""));
        }
    }

    private static final String BOUNDARY = """
            class Log {
                Boundaries.Item item(Map<?, ?> event) {
                    return Boundaries.stored(new Subscription.Event("1", (String) event.get("type"), "/a/1", null, Map.of("payload", event.get("data"))));
                }

                List<Map<String, Object>> judged(List<Boundaries.Item> stored, Boundaries.Item appended, Object bound, Object allowed) {
                    List<Boundaries.Item> events = appended == null ? List.of() : List.of(appended);
                    Boundaries.Instance own = bound instanceof Map<?, ?> given
                            ? new Boundaries.Instance((String) given.get("boundary"), new LinkedHashMap<>((Map<String, Object>) given.get("keys"))) : null;
                    List<String> passes = allowed instanceof List<?> names ? (List<String>) names : List.of();
                    List<Map<String, Object>> out = new ArrayList<>();
                    for (Boundaries.Instance instance : Boundaries.plan(events, own)) {
                        out.add(map("boundary", instance.boundary(), "keys", instance.keys(), "breaks", Boundaries.judge(instance, stored, events, passes)));
                    }
                    out.sort(Comparator.comparing((Map<String, Object> one) -> (String) one.get("boundary")).thenComparing(one -> JSON.writeValueAsString(one.get("keys"))));
                    return out;
                }
            }
            List<Object> out = new ArrayList<>();
            """;

    private static void byModel(Vectors.Suite suite, String body) {
        Map<String, Object> models = object(suite.data().get("models"));
        for (boolean postgres : VectorsTest.TARGETS) {
            for (String model : models.keySet()) {
                Vectors.Suite part = part(suite, one -> model.equals(one.input().get("model")));
                checkAll(part, GeneratedApp.of(object(models.get(model)), postgres)
                        .ask(Map.of(), Map.of("cases", inputs(part), "data", suite.data()), body));
            }
        }
    }

    // blueprint-test: V.boundary-check
    @Test
    void boundaryCheck() {
        byModel(load("boundary-check"), BOUNDARY + """
                for (Object one : (List<?>) input.get("cases")) {
                    Map<?, ?> i = (Map<?, ?>) one;
                    List<Boundaries.Item> stored = new ArrayList<>();
                    ((List<?>) i.get("stored")).stream().map(event -> new Log().item((Map<?, ?>) event)).filter(Objects::nonNull).forEach(stored::add);
                    out.add(map("value", new Log().judged(stored, new Log().item((Map<?, ?>) i.get("append")), i.get("bound"), i.get("allowed"))));
                }
                return out;""");
    }

    private static final String BOUNDARY_LOG = BOUNDARY + """
            Map<?, ?> events = (Map<?, ?>) ((Map<?, ?>) input.get("data")).get("events");
            for (Object one : (List<?>) input.get("cases")) {
                List<Boundaries.Item> stored = new ArrayList<>();
                List<Object> answers = new ArrayList<>();
                for (Object name : (List<?>) ((Map<?, ?>) one).get("appends")) {
                    Boundaries.Item appended = new Log().item((Map<?, ?>) events.get(name));
                    List<Object> broken = new ArrayList<>();
                    for (Map<String, Object> judged : new Log().judged(stored, appended, null, null)) {
                        if (judged.get("breaks") != null) {
                            broken.addAll(((Map<?, ?>) judged.get("keys")).values());
                        }
                    }
                    if (broken.isEmpty()) {
                        stored.add(appended);
                    }
                    answers.add(broken);
                }
                out.add(map("value", answers));
            }
            return out;""";

    // blueprint-test: V.boundary-log
    @Tag("full")
    @Test
    void boundaryLog() {
        byModel(load("boundary-log"), BOUNDARY_LOG);
    }

    // blueprint-test: V.boundary-log-sample
    @Test
    void boundaryLogSample() {
        Vectors.Suite suite = load("boundary-log");
        List<?> sample = (List<?>) suite.data().get("sample");
        Vectors.Suite part = part(suite, one -> sample.contains(one.id()));
        assertThat(part.cases()).hasSameSizeAs(sample);
        byModel(part, BOUNDARY_LOG);
    }

    // blueprint-test: V.hash-chain
    @Test
    void hashChain() {
        Vectors.Suite suite = load("hash-chain");
        try (Stores stores = Stores.fresh(true)) {
            GeneratedApp app = GeneratedApp.of("library", true);
            checkAll(suite, app.ask(stores.env(), Map.of("cases", inputs(suite)), """
                    store();
                    List<Object> out = new ArrayList<>();
                    Map<String, Integer> playheads = new HashMap<>();
                    for (Object one : (List<?>) input.get("cases")) {
                        Map<?, ?> i = (Map<?, ?>) one;
                        Map<String, Object> meta = map("correlationid", i.get("correlation"), "causation", i.get("causation"));
                        meta.values().removeIf(Objects::isNull);
                        try (var insert = sql().prepareStatement("INSERT INTO eventstore (id, source, subject, type, data, playhead, recorded_on)"
                                + " OVERRIDING SYSTEM VALUE VALUES (?, ?, ?, ?, ?::jsonb, ?, ?::timestamptz) RETURNING predecessor_hash, hash")) {
                            insert.setLong(1, ((Number) i.get("id")).longValue());
                            insert.setString(2, (String) i.get("source"));
                            insert.setString(3, (String) i.get("subject"));
                            insert.setString(4, (String) i.get("type"));
                            insert.setString(5, JSON.writeValueAsString(map("payload", Numbers.plain(i.get("data")), Write.META, meta)));
                            insert.setInt(6, playheads.merge((String) i.get("subject"), 1, Integer::sum));
                            insert.setString(7, (String) i.get("time"));
                            try (var row = insert.executeQuery()) {
                                row.next();
                                out.add(map("value", map("predecessorHash", row.getString(1), "hash", row.getString(2))));
                            }
                        }
                    }
                    return out;"""));
            RunningApp.Ended verified = app.ops(stores.env(), "verify");
            assertThat(verified.code()).isZero();
            assertThat(verified.json()).isEqualTo(Family.JSON.readValue(
                    "{\"intact\":true,\"checked\":" + suite.cases().size() + ",\"unchecked\":0,\"brokenAt\":null}", Object.class));
        }
    }

    // blueprint-test: V.state-machine
    @Test
    void stateMachine() {
        Vectors.Suite suite = load("state-machine");
        Map<String, Object> models = object(suite.data().get("models"));
        for (boolean postgres : VectorsTest.TARGETS) {
            for (String model : models.keySet()) {
                Vectors.Suite part = part(suite, one -> model.equals(one.input().get("model")));
                String names = model.equals("library-open") ? "library" : model;
                List<Object> cases = new ArrayList<>(inputs(part));
                try (Stores stores = Stores.fresh(postgres)) {
                    checkAll(part, GeneratedApp.of(object(models.get(model)), postgres).ask(stores.env(), Map.of("cases", cases,
                            "events", object(suite.data().get("events")).get(names), "commands", object(suite.data().get("commands")).get(names)), """
                            Map<String, Object> handlers = new HashMap<>();
                            beans().getBeansOfType(Object.class).values().forEach(bean -> handlers.put(
                                    org.springframework.util.ClassUtils.getUserClass(bean).getSimpleName(), bean));
                            class Names {
                                String type(String kebab) {
                                    StringBuilder out = new StringBuilder();
                                    for (String part : kebab.split("-")) {
                                        out.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
                                    }
                                    return out.toString();
                                }
                            }
                            List<Object> out = new ArrayList<>();
                            int n = 0;
                            for (Object one : (List<?>) input.get("cases")) {
                                Map<?, ?> i = (Map<?, ?>) one;
                                String aggregate = new Names().type((String) i.get("aggregate"));
                                // Every case has an instance of its own, and the values its boundaries look for are its own too.
                                String id = "i1-" + ++n;
                                java.util.function.Function<Object, Map<String, Object>> own = data -> JSON.readValue(
                                        JSON.writeValueAsString(data).replace("\\"i1\\"", "\\"" + id + "\\"").replace("@x", "@x" + id), Map.class);
                                Object commands = handlers.get(aggregate + "Commands");
                                String subject = null;
                                for (Object name : (List<?>) i.get("history")) {
                                    Map<?, ?> event = (Map<?, ?>) ((Map<?, ?>) input.get("events")).get(name);
                                    subject = "/" + i.get("aggregate") + "/" + id;
                                    append(subject, (String) event.get("type"), own.apply(event.get("data")));
                                }
                                Map<?, ?> command = (Map<?, ?>) ((Map<?, ?>) input.get("commands")).get(i.get("command"));
                                try {
                                    commands.getClass().getMethod("run" + new Names().type((String) i.get("command")), Object.class, Map.class)
                                            .invoke(commands, own.apply(command.get("data")), Write.requested());
                                } catch (java.lang.reflect.InvocationTargetException refused) {
                                    Throwable cause = refused.getCause();
                                    out.add(map("error", cause instanceof IllegalTransitionException ? "ILLEGAL_TRANSITION"
                                            : cause instanceof GuardViolationException ? "GUARD_VIOLATION" : String.valueOf(cause), "message", cause.getMessage()));
                                    continue;
                                }
                                Object state = null;
                                Object handler = handlers.get(aggregate + "Handlers");
                                List<Subscription.Event> stored = store().load(subject);
                                for (Subscription.Event event : stored) {
                                    for (var method : handler.getClass().getMethods()) {
                                        if (!method.getName().equals("evolve") || !event.type().endsWith("." + kebab(method.getParameterTypes()[0].getSimpleName()))) {
                                            continue;
                                        }
                                        state = method.invoke(handler, bean(Subscription.Decoder.class).decode(event, method.getParameterTypes()[0]), state);
                                    }
                                }
                                Object status = null;
                                for (var component : state == null ? new java.lang.reflect.RecordComponent[0] : state.getClass().getRecordComponents()) {
                                    if (component.getName().equals("status")) {
                                        status = component.getAccessor().invoke(state);
                                    }
                                }
                                out.add(map("value", map("event", stored.getLast().type(), "state", status)));
                            }
                            return out;
                            }

                            static String kebab(String type) {
                                return type.replaceAll("Event$", "").replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT);"""));
                }
            }
        }
    }
}
