package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.bson.Document;
import org.junit.jupiter.api.Test;

/** Calls to and from external systems on the running app. */
class ExternalSystemsTest {

    private static final String MAIL = "handler_send_welcome_mail_1";

    /** The running app with a mail receiver. */
    private static final class Mailing implements AutoCloseable {

        final Stores stores;
        final Map<String, String> env;
        final GeneratedApp app;
        final RunningApp running;

        Mailing(GeneratedApp app, String receiver) {
            this(app, receiver, Map.of());
        }

        Mailing(GeneratedApp app, String receiver, Map<String, String> more) {
            this.app = app;
            stores = Stores.fresh(app.postgres);
            env = stores.env();
            env.put("APP_ROLE", "all");
            env.put("PSP_WEBHOOK_SECRET", "s3");
            env.put("DEV_CONSOLE", "true");
            env.put("POSTBOX_API_KEY", "top-secret");
            env.put("POSTBOX_BASE_URL", receiver);
            env.put("PSP_BASE_URL", "http://127.0.0.1:1");
            env.putAll(more);
            running = app.start(env).ready();
        }

        void list(String id) {
            list(id, "Firma", id + "@example.org");
        }

        void list(String id, String name, String email) {
            assertThat(running.post("/listing/list-company", Map.of("id", id, "name", name, "email", email)).status()).isEqualTo(200);
        }

        /** Waits until the handler has passed every stored event. */
        void passed() {
            Wait.until(60, () -> status() + "\n" + running.output(), () -> "running".equals(status().getString("state"))
                    && status().get("position") instanceof Number at && at.longValue() >= newest());
        }

        private long newest() {
            return ((Number) app.ask(stores.env(), Map.of(), "return store().head();")).longValue();
        }

        Document status() {
            return Objects.requireNonNullElse(stores.database.getCollection("subscriptions").find(new Document("_id", MAIL)).first(), new Document());
        }

        void await(int seconds, String state) {
            Wait.until(seconds, () -> status() + "\n" + running.output(), () -> state.equals(status().getString("state")));
        }

        Document halted(int seconds) {
            await(seconds, "halted");
            return status();
        }

        @Override
        public void close() {
            running.close();
            stores.close();
        }
    }

    private static List<GeneratedApp> apps() {
        return java.util.stream.Stream.of(false, true).map(postgres -> GeneratedApp.of("external-systems", postgres)).toList();
    }

    private static List<String> keys(StandIn receiver) {
        return receiver.requests.stream().map(request -> request.header("Idempotency-Key")).distinct().toList();
    }

    // blueprint-test: R4-4.cut-off-answer-retries-one-key-and-halts
    @Test
    void cutOffAnswerRetriesOneKeyAndHalts() {
        for (GeneratedApp app : apps()) {
            boolean[] well = {false};
            try (StandIn receiver = StandIn.answering(request -> well[0] ? StandIn.Reply.of(201, "{}") : StandIn.Reply.of(201, "{\"trunca").cutOff());
                    Mailing mailing = new Mailing(app, receiver.url())) {
                mailing.list("a");
                Document halt = mailing.halted(30);
                String event = halt.getString("event_id");
                assertThat(halt.get("attempts")).isEqualTo(3);
                assertThat(halt.getString("error")).endsWith("POST /smtp/email: broken-answer");
                assertThat(keys(receiver)).containsExactly(MAIL + ":" + event + ":0");
                well[0] = true;
                assertThat(app.ops(mailing.env, "skip", MAIL, event).code()).isZero();
                mailing.await(20, "running");
                mailing.list("b");
                Wait.until(20, () -> keys(receiver).toString(), () -> keys(receiver).size() == 2);
                Wait.pause(1_500);
                assertThat(receiver.requests.stream().filter(request -> request.header("Idempotency-Key").equals(keys(receiver).getLast()))).hasSize(1);
                assertThat(mailing.status().getString("state")).isEqualTo("running");
            }
        }
    }

    // blueprint-test: R4-4.cut-off-error-answer-counts
    @Test
    void cutOffErrorAnswerCounts() {
        for (GeneratedApp app : apps()) {
            try (StandIn receiver = StandIn.answering(request -> StandIn.Reply.of(500, "{\"trunca").cutOff()); Mailing mailing = new Mailing(app, receiver.url())) {
                mailing.list("a");
                assertThat(mailing.halted(30).get("attempts")).isEqualTo(3);
                assertThat(receiver.requests).as("three runs of two rounds").hasSize(6);
            }
        }
    }

    // blueprint-test: R4-4.no-answer-is-transient
    @Test
    void noAnswerIsTransient() {
        for (GeneratedApp app : apps()) {
            int port = Containers.freePort();
            try (Mailing mailing = new Mailing(app, "http://127.0.0.1:" + port)) {
                mailing.list("a");
                mailing.await(30, "retrying");
                // Longer than three counted failures with their pauses take.
                for (long until = System.nanoTime() + 12_000_000_000L; System.nanoTime() < until; Wait.pause(50)) {
                    assertThat(mailing.status().getString("state")).isEqualTo("retrying");
                    assertThat(mailing.status().get("attempts", 0)).isZero();
                }
                try (StandIn receiver = StandIn.answering(port, request -> StandIn.Reply.of(201, "{}"))) {
                    mailing.await(90, "running");
                    assertThat(receiver.requests).hasSize(1);
                }
            }
        }
    }

    // blueprint-test: P0010.slow-answer-ends-after-10-seconds
    @Test
    void slowAnswerEndsAfter10Seconds() {
        for (GeneratedApp app : apps()) {
            try (StandIn receiver = StandIn.answering(request -> StandIn.Reply.dripping(201)); Mailing mailing = new Mailing(app, receiver.url())) {
                mailing.list("a");
                Wait.until(60, () -> mailing.status() + mailing.running.output(), () -> mailing.status().get("attempts", 0) == 1);
                assertThat(receiver.requests).hasSize(2);
                // The second round begins one second after the first attempt ended.
                assertThat((receiver.requests.get(1).at() - receiver.requests.get(0).at()) / 1_000_000 - 1_000).isBetween(9_900L, 19_000L);
                assertThat(mailing.status().getString("error")).endsWith("POST /smtp/email: broken-answer");
            }
        }
    }

    // blueprint-test: P0010.answer-after-6-seconds-is-one-call
    @Test
    void answerAfter6SecondsIsOneCall() {
        for (GeneratedApp app : apps()) {
            java.util.concurrent.atomic.AtomicInteger answered = new java.util.concurrent.atomic.AtomicInteger();
            try (StandIn receiver = StandIn.answering(request -> {
                Wait.pause(6_000);
                answered.incrementAndGet();
                return StandIn.Reply.of(201, "{}");
            }); Mailing mailing = new Mailing(app, receiver.url())) {
                mailing.list("a");
                Wait.until(30, mailing.running::output, () -> answered.get() == 1);
                Wait.pause(8_000);
                assertThat(receiver.requests).hasSize(1);
                assertThat(mailing.status().getString("state")).isEqualTo("running");
            }
        }
    }

    // blueprint-test: P1002-16.at-most-once-follows-the-rule
    @Test
    void atMostOnceFollowsTheRule() {
        for (String guarantee : List.of("at-most-once", "at-least-once")) {
            for (boolean postgres : VectorsTest.TARGETS) {
                GeneratedApp app = guarantee.equals("at-most-once") ? GeneratedApp.of("external-systems", postgres) : GeneratedApp.of("external-systems", postgres,
                        new GeneratedApp.Edit("model/storefront.esdm.yaml", "deliveryGuarantee: at-most-once", "deliveryGuarantee: " + guarantee));
                int status = guarantee.equals("at-most-once") ? 500 : 404;
                try (StandIn receiver = StandIn.answering(request -> StandIn.Reply.of(status, "broken")); Mailing mailing = new Mailing(app, receiver.url())) {
                    mailing.list("a");
                    Document halt = mailing.halted(30);
                    assertThat(List.of(halt.get("attempts"), receiver.requests.size())).as(guarantee).containsExactly(3, 6);
                    assertThat(halt.getString("error")).contains("HTTP " + status);
                }
            }
        }
    }

    private static GeneratedApp unwired(boolean postgres) {
        Path folder = GeneratedApp.copyOf("external-systems");
        try {
            Files.delete(folder.resolve("external-systems/outbound/postbox.yaml"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return GeneratedApp.from("external-systems", folder, postgres);
    }

    // blueprint-test: P0010.unwired-capability-fails-by-name
    @Test
    void unwiredCapabilityFailsByName() {
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.answers(unwired(postgres), Map.of(), Map.of(), "[true, true, true]", """
                    String said = "nothing";
                    try {
                        app.externalsystems.external.ExternalCalls.postboxSendTransactionalTemplate(map(), map(), "k");
                    } catch (RuntimeException refused) {
                        said = refused.getMessage();
                    }
                    return List.of(said.contains("not wired"), said.contains("postbox"), said.contains("send-transactional-template"));""");
        }
    }

    // blueprint-test: R7-11.unwired-handler-halts
    @Test
    void unwiredHandlerHalts() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Mailing mailing = new Mailing(unwired(postgres), "http://127.0.0.1:1")) {
                mailing.list("a");
                Document halt = mailing.halted(30);
                assertThat(halt.get("attempts")).isEqualTo(3);
                assertThat(halt.getString("error")).contains("postbox").contains("send-transactional-template");
                assertThat(halt.get("position") == null || ((Number) halt.get("position")).longValue() < Long.parseLong(halt.getString("event_id"))).isTrue();
                RunningApp.Answer health = mailing.running.get("/health");
                assertThat(health.status()).isEqualTo(200);
                assertThat(Vectors.object(health.object().get("status"))).containsEntry("subscriptions", "HALTED");
                assertThat(String.valueOf(health.object().get("haltedSubscriptions"))).contains(MAIL);
            }
        }
    }

    // blueprint-test: R7-11.inbound-mutate-answers-the-id
    @Test
    void inboundMutateAnswersTheId() {
        String create = "its stream.\nmetadata:\n  annotations:\n    esdm-extensions.io/lifecycle: create";
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("external-systems", postgres, new GeneratedApp.Edit("model/storefront.esdm.yaml", create, create.replace("create", "mutate")));
            try (Mailing mailing = new Mailing(app, "http://127.0.0.1:1")) {
                mailing.stores.append("/payment/p1", "storefront.payment.settled", Map.of("id", "p1", "amount", 1));
                String body = "{\"paymentId\":\"p1\",\"amount\":5}";
                RunningApp.Answer answer = mailing.running.postText("/hooks/psp/payment-settled", body, "X-Signature", CommandTest.signature("s3", body));
                assertThat(answer.status()).as(answer + mailing.running.output()).isEqualTo(200);
                assertThat(answer.body()).isEqualTo(Map.of("id", "p1"));
                Drivers.answers(app, mailing.stores.env(), Map.of(), "[1, 5]", "return store().load(\"/payment/p1\").stream().map(event -> event.payload().get(\"amount\")).toList();");
            }
        }
    }

    // blueprint-test: P1003.external-systems-have-one-shape
    @Test
    void externalSystemsHaveOneShape() {
        String want = """
                [{'name': 'psp', 'direction': 'bidirectional', 'category': 'payment', 'capabilities': [
                  {'name': 'create-charge', 'wired': 'call', 'method': 'POST', 'path': '/charges'},
                  {'name': 'receive-payment-settled', 'wired': 'route', 'method': 'POST', 'path': '/hooks/psp/payment-settled'}],
                  'routes': [{'capability': 'receive-payment-settled', 'path': '/hooks/psp/payment-settled', 'command': 'settle-payment'}]},
                 {'name': 'postbox', 'direction': 'outbound', 'category': 'mail', 'capabilities': [
                  {'name': 'send-transactional-template', 'wired': 'call', 'method': 'POST', 'path': '/smtp/email'}], 'routes': []}]""";
        for (GeneratedApp app : apps()) {
            try (Mailing mailing = new Mailing(app, "http://127.0.0.1:1")) {
                assertThat(Vectors.canonical(mailing.running.get("/_dev/catalog").object().get("externalSystems"))).isEqualTo(Drivers.json(want));
            }
        }
    }

    private static final String POSTBOX = "external-systems/outbound/postbox.yaml";

    /** The path of the mail call has a hole that the name of the company fills. */
    private static GeneratedApp hole(boolean postgres) {
        return GeneratedApp.of("external-systems", postgres, new GeneratedApp.Edit(POSTBOX, "path: /smtp/email", "path: /smtp/{list}/mails"),
                new GeneratedApp.Edit(POSTBOX, "    body:\n", "    params:\n      list: { type: string, from: event.name }\n    body:\n"));
    }

    // blueprint-test: R9-4.handler-constraint-stops-the-call
    @Test
    void handlerConstraintStopsTheCall() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("external-systems", postgres, new GeneratedApp.Edit("model/storefront.esdm.yaml", "sideEffects:\n",
                    "metadata: { annotations: { esdm-extensions.io/lang: feel } }\nconstraints: [{ name: reachable, rule: email != \"\" }]\nsideEffects:\n"));
            try (StandIn receiver = StandIn.answering(request -> StandIn.Reply.of(201, "{}")); Mailing mailing = new Mailing(app, receiver.url())) {
                mailing.list("a", "Firma", "");
                mailing.list("b");
                mailing.passed();
                assertThat(receiver.requests).hasSize(1);
                assertThat(receiver.requests.getFirst().body()).contains("b@example.org");
                assertThat(mailing.running.output().lines().filter(line -> line.contains("reachable") && line.contains("INFO")).count()).isEqualTo(1);
                assertThat(mailing.status().getString("state")).isEqualTo("running");
            }
        }
    }

    // blueprint-test: R9-9.path-value-is-one-segment
    @Test
    void pathValueIsOneSegment() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (StandIn receiver = StandIn.answering(request -> StandIn.Reply.of(201, "{}")); Mailing mailing = new Mailing(hole(postgres), receiver.url())) {
                mailing.list("a", "a/b?c=1#d ü%", "a@example.org");
                Wait.until(30, mailing.running::output, () -> !receiver.requests.isEmpty());
                assertThat(receiver.paths()).containsExactly("/smtp/a%2Fb%3Fc%3D1%23d%20%C3%BC%25/mails");
            }
        }
    }

    // blueprint-test: R9-9.path-value-that-leaves-the-path-counts
    @Test
    void pathValueThatLeavesThePathCounts() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (StandIn receiver = StandIn.answering(request -> StandIn.Reply.of(201, "{}")); Mailing mailing = new Mailing(hole(postgres), receiver.url())) {
                int n = 0;
                for (String name : List.of("", ".", "..")) {
                    mailing.list("c" + n++, name, "a@example.org");
                    Document halt = mailing.halted(30);
                    assertThat(halt.get("attempts")).as(name).isEqualTo(3);
                    assertThat(receiver.requests).as(name).isEmpty();
                    assertThat(mailing.app.ops(mailing.env, "skip", MAIL, halt.getString("event_id")).code()).isZero();
                    mailing.await(20, "running");
                }
            }
        }
    }

    private static final String ANSWER = "{\"note\":\"" + "x".repeat(5_000) + "\"}";

    private static String logOfOneCall(GeneratedApp app) {
        try (StandIn receiver = StandIn.answering(request -> StandIn.Reply.of(201, ANSWER)); Mailing mailing = new Mailing(app, receiver.url())) {
            mailing.list("a", "Firma", "geheim@example.org");
            mailing.passed();
            String output = mailing.running.output();
            assertThat(receiver.requests).hasSize(1);
            assertThat(output).contains("201").doesNotContain("top-secret", "geheim@example.org");
            return output;
        }
    }

    // blueprint-test: R9-20.answer-is-not-logged
    @Test
    void answerIsNotLogged() {
        for (GeneratedApp app : apps()) {
            assertThat(logOfOneCall(app)).doesNotContain("xxx");
        }
    }

    // blueprint-test: R9-20.logged-answer-is-cut
    @Test
    void loggedAnswerIsCut() {
        for (boolean postgres : VectorsTest.TARGETS) {
            String output = logOfOneCall(GeneratedApp.of("external-systems", postgres, new GeneratedApp.Edit(POSTBOX, "    body:\n", "    response: { log: true }\n    body:\n")));
            var logged = java.util.regex.Pattern.compile("x{3,}").matcher(output);
            assertThat(logged.find()).as(output).isTrue();
            assertThat(logged.group().length()).isEqualTo(2_000 - "{\"note\":\"".length());
        }
    }

    /** One call of the driver to a URL: the error it fails with and whether that is transient. */
    private static final String CALL = """
            java.util.function.BiFunction<String, Integer, Object> call = (url, times) -> {
                try {
                    return External.send(new External.Call("shop", "call", "POST", "/x/{id}", url + "/x/Geheim", "SHOP_BASE_URL", null, times, 0, false), map("a", 1), "k");
                } catch (External.CallFailed failed) {
                    return List.of(failed.getMessage(), failed.kind().name());
                }
            };
            """;

    private static String told(String word, boolean outage) {
        return "['shop.call POST /x/{id}: " + word + "', '" + (outage ? "TRANSIENT" : "FATAL") + "']";
    }

    // blueprint-test: R10-5.redirect-is-not-followed
    @Test
    void redirectIsNotFollowed() {
        for (GeneratedApp app : apps()) {
            java.util.concurrent.atomic.AtomicInteger status = new java.util.concurrent.atomic.AtomicInteger();
            try (StandIn second = StandIn.answering(request -> StandIn.Reply.of(201, "{}"));
                    StandIn receiver = StandIn.answering(request -> StandIn.Reply.of(status.get(), "").with("Location", second.url() + "/taken"))) {
                List<Integer> statuses = List.of(301, 302, 303, 307, 308);
                Drivers.answers(app, Map.of(), Map.of("url", receiver.url(), "status", (java.util.function.IntConsumer) status::set),
                        statuses.stream().map(each -> told("HTTP " + each, false)).toList().toString(), CALL + """
                        List<Object> out = new ArrayList<>();
                        for (int status : List.of(301, 302, 303, 307, 308)) {
                            ((java.util.function.IntConsumer) input.get("status")).accept(status);
                            out.add(call.apply((String) input.get("url"), 1));
                        }
                        return out;""");
                try (Mailing mailing = new Mailing(app, receiver.url())) {
                    mailing.list("a");
                    assertThat(mailing.halted(30).get("attempts")).isEqualTo(3);
                }
                assertThat(second.requests).isEmpty();
            }
        }
    }

    // blueprint-test: R10-6.failed-call-names-one-word
    @Test
    void failedCallNamesOneWord() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = hole(postgres);
            Drivers.answers(app, Map.of(), Map.of("closed", "http://127.0.0.1:" + Containers.freePort()), List.of(told("refused", true), told("dns", true), told("tls", true),
                    told("reset", true), told("broken-answer", false), told("HTTP 500", false)).toString(), CALL + """
                    java.util.function.BiFunction<String, Boolean, String> server = (answer, reset) -> {
                        try {
                            var socket = closing(new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress()));
                            Thread.startVirtualThread(() -> {
                                while (!socket.isClosed()) {
                                    try (var client = socket.accept()) {
                                        client.getInputStream().read(new byte[8_192]);
                                        client.getOutputStream().write(answer.getBytes());
                                        client.getOutputStream().flush();
                                        if (reset) {
                                            Thread.sleep(answer.isEmpty() ? 0 : 100);
                                            client.setSoLinger(true, 0);
                                        }
                                    } catch (Exception gone) {
                                        // the client hung up
                                    }
                                }
                            });
                            return "http://127.0.0.1:" + socket.getLocalPort();
                        } catch (java.io.IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    };
                    List<Object> out = new ArrayList<>();
                    for (String url : List.of((String) input.get("closed"), "http://no-such-host.invalid", server.apply("HTTP/1.1 400 Bad\\r\\n\\r\\n", false).replace("http:", "https:"),
                            server.apply("", true), server.apply("HTTP/1.1 201 Created\\r\\ncontent-length: 40\\r\\n\\r\\n{\\"trunca", true),
                            server.apply("HTTP/1.1 500 X\\r\\ncontent-length: 0\\r\\nconnection: close\\r\\n\\r\\n", false))) {
                        out.add(call.apply(url, 1));
                    }
                    return out;""");
            try (StandIn receiver = StandIn.answering(request -> StandIn.Reply.of(500, "broken")); Mailing mailing = new Mailing(app, receiver.url())) {
                mailing.list("a", "Streng", "geheim@example.org");
                Document halt = mailing.halted(30);
                assertThat(halt.get("attempts")).isEqualTo(3);
                assertThat(halt.getString("error")).endsWith("postbox.send-transactional-template POST /smtp/{list}/mails: HTTP 500");
                assertThat(receiver.paths()).allMatch(path -> path.equals("/smtp/Streng/mails"));
                assertThat(halt.getString("error") + mailing.running.output()).doesNotContain("Streng", "top-secret", "geheim@example.org");
            }
        }
    }

    // blueprint-test: R10-8.webhook-repeat-is-known-to-the-event-store
    @Test
    void webhookRepeatIsKnownToTheEventStore() throws Exception {
        for (GeneratedApp app : apps()) {
            Drivers.answers(app, Map.of(), Map.of(), "['id', 'id', 'refused', 'refused']", """
                    com.opencqrs.framework.command.Command command = () -> "/payment/p1";
                    Map<String, Object> meta = Map.of(Write.CAUSATION, "inbound:1");
                    List<Object> out = new ArrayList<>();
                    for (Map<String, Object> sent : List.of(meta, Map.<String, Object>of())) {
                        for (boolean creates : new boolean[] {false, true}) {
                            boolean[] written = {false};
                            Write.SubjectEvents events = (subject, data) -> {
                                if (written[0]) {
                                    data.accept(Map.of(Write.META, meta));
                                }
                            };
                            java.util.function.Supplier<Object> refusedByItsTwin = () -> {
                                written[0] = true;
                                throw new IllegalArgumentException("refused");
                            };
                            try {
                                out.add(creates ? Write.create(events, command, sent, "id", refusedByItsTwin) : Write.mutate("settle", events, command, sent, "id", refusedByItsTwin));
                            } catch (IllegalArgumentException refused) {
                                out.add(refused.getMessage());
                            }
                        }
                    }
                    return out;""");
        }
        String create = "its stream.\nmetadata:\n  annotations:\n    esdm-extensions.io/lifecycle: create";
        for (boolean mutates : new boolean[] {false, true}) {
            for (boolean postgres : VectorsTest.TARGETS) {
                GeneratedApp app = !mutates ? GeneratedApp.of("external-systems", postgres)
                        : GeneratedApp.of("external-systems", postgres, new GeneratedApp.Edit("model/storefront.esdm.yaml", create, create.replace("create", "mutate")));
                try (Mailing mailing = new Mailing(app, "http://127.0.0.1:1"); var clients = java.util.concurrent.Executors.newFixedThreadPool(8)) {
                    if (mutates) {
                        mailing.stores.append("/payment/p1", "storefront.payment.settled", Map.of("id", "p1", "amount", 1, "status", "settled"));
                    }
                    int before = mailing.stores.sources().size();
                    String body = "{\"paymentId\":\"p1\",\"amount\":5}";
                    java.util.concurrent.Callable<Integer> settle = () -> mailing.running.postText("/hooks/psp/payment-settled", body, "X-Signature", CommandTest.signature("s3", body)).status();
                    for (var answer : clients.invokeAll(java.util.Collections.nCopies(8, settle))) {
                        assertThat(answer.get()).as(mailing.running.output()).isEqualTo(200);
                    }
                    assertThat(mailing.stores.sources().size() - before).as("at once").isEqualTo(1);
                    for (String name : mailing.stores.database.listCollectionNames()) {
                        if (name.contains("inbound")) {
                            mailing.stores.database.getCollection(name).deleteMany(new Document());
                        }
                    }
                    assertThat(settle.call()).as(mailing.running.output()).isEqualTo(200);
                    assertThat(mailing.stores.sources().size() - before).as("after the notes were lost").isEqualTo(1);
                }
            }
        }
    }

    // blueprint-test: R11-7.overloaded-receiver-is-transient
    @Test
    void overloadedReceiverIsTransient() {
        for (GeneratedApp app : apps()) {
            java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
            List<Integer> statuses = List.of(429, 502, 503, 504);
            try (StandIn receiver = StandIn.answering(request -> {
                int n = calls.getAndIncrement();
                StandIn.Reply reply = n < 12 ? StandIn.Reply.of(statuses.get(n % 4), "<html") : StandIn.Reply.of(201, "{}");
                return reply.status() == 503 ? reply.cutOff() : reply;
            }); Mailing mailing = new Mailing(app, receiver.url())) {
                mailing.list("a");
                java.util.Set<String> states = new java.util.TreeSet<>();
                Wait.until(150, () -> mailing.status() + "\n" + mailing.running.output(), () -> {
                    Document status = mailing.status();
                    states.add(status.getString("state") + " " + status.get("attempts", 0));
                    return calls.get() > 12 && "running".equals(status.getString("state"));
                });
                assertThat(states).containsExactlyInAnyOrder("retrying 0", "running 0");
                assertThat(receiver.requests).hasSize(13);
                assertThat(keys(receiver)).hasSize(1);
            }
        }
    }

    // blueprint-test: R11-7.counting-answer-makes-the-call-count
    @Test
    void countingAnswerMakesTheCallCount() {
        for (GeneratedApp app : apps()) {
            java.util.Queue<Integer> statuses = new java.util.concurrent.ConcurrentLinkedQueue<>();
            try (StandIn receiver = StandIn.answering(request -> StandIn.Reply.of(statuses.remove(), "{}"))) {
                Drivers.answers(app, Map.of(), Map.of("url", receiver.url(), "next", statuses),
                        "[" + told("HTTP 503", false) + ", " + told("HTTP 301", false) + ", " + told("HTTP 504", true) + ", 200]", CALL + """
                        List<Object> out = new ArrayList<>();
                        for (List<Integer> next : List.of(List.of(500, 503, 503), List.of(503, 503, 301), List.of(429, 502, 504), List.of(503, 503, 200))) {
                            ((Queue<Integer>) input.get("next")).addAll(next);
                            out.add(call.apply((String) input.get("url"), 3));
                        }
                        return out;""");
            }
        }
    }

    // blueprint-test: R11-24.call-without-its-key-is-not-sent
    @Test
    void callWithoutItsKeyIsNotSent() {
        String mail = "postbox.send-transactional-template POST /smtp/email: POSTBOX_API_KEY is not set";
        for (GeneratedApp app : apps()) {
            try (StandIn receiver = StandIn.answering(request -> StandIn.Reply.of(201, "{}"))) {
                Drivers.answers(app, Map.of(), Map.of("url", receiver.url()),
                        "[['%1$s', 'FATAL'], ['%1$s', 'FATAL'], ['psp.create-charge POST /charges: PSP_BASE_URL is not set', 'FATAL']]".formatted(mail), """
                        Map<String, String> set = new HashMap<>(Map.of("POSTBOX_BASE_URL", (String) input.get("url"), "PSP_BASE_URL", (String) input.get("url"), "PSP_API_KEY", "k"));
                        External.variables = set::get;
                        java.util.function.Function<Callable<?>, Object> told = call -> {
                            try {
                                return call.call();
                            } catch (External.CallFailed failed) {
                                return List.of(failed.getMessage(), failed.kind().name());
                            } catch (Exception other) {
                                return other.toString();
                            }
                        };
                        List<Object> out = new ArrayList<>();
                        Callable<?> mail = () -> app.externalsystems.external.ExternalCalls.postboxSendTransactionalTemplate(map("email", "a@example.org"), map(), "k");
                        out.add(told.apply(mail));
                        set.put("POSTBOX_API_KEY", "");
                        out.add(told.apply(mail));
                        set.remove("PSP_BASE_URL");
                        out.add(told.apply(() -> app.externalsystems.external.ExternalCalls.pspCreateCharge(map(), map("amount", 1, "currency", "EUR"), "k")));
                        return out;""");
                try (Mailing mailing = new Mailing(app, receiver.url(), Map.of("POSTBOX_API_KEY", ""))) {
                    mailing.list("a");
                    Document halt = mailing.halted(30);
                    assertThat(halt.get("attempts")).isEqualTo(3);
                    assertThat(halt.getString("error")).endsWith(mail);
                    assertThat(receiver.requests).isEmpty();
                    mailing.running.kill();
                    mailing.env.put("POSTBOX_API_KEY", "top-secret");
                    assertThat(app.ops(mailing.env, "retry", MAIL).code()).isZero();
                    try (RunningApp again = app.start(mailing.env).ready()) {
                        Wait.until(30, again::output, () -> !receiver.requests.isEmpty() && "running".equals(mailing.status().getString("state")));
                        Wait.pause(1_000);
                        assertThat(receiver.requests).hasSize(1);
                    }
                }
            }
        }
    }
}
