package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** An HTTP server of the test that writes every request down: it answers itself, or it passes them on to a real server. */
final class StandIn implements AutoCloseable {

    record Request(String method, String path, Map<String, List<String>> headers, String body, long at, int port) {

        String header(String name) {
            return headers.entrySet().stream().filter(each -> each.getKey().equalsIgnoreCase(name)).map(each -> each.getValue().getFirst()).findFirst().orElse(null);
        }
    }

    /** The last item of every finite answer of EventSourcingDB. */
    static final String END = "{\"type\":\"end\",\"data\":{}}\n";

    /** How EventSourcingDB refuses a request it understood: 200, the item with the code, and the end. */
    static Reply refusal(String code) {
        return Reply.of(200, "{\"type\":\"error\",\"data\":{\"code\":\"https://docs.eventsourcingdb.io/errors/" + code
                + "\",\"description\":\"/events/0: no\",\"details\":{}}}\n" + END);
    }

    private enum How { WHOLE, STALLS, CUT_OFF, DRIPS, PIECES }

    record Reply(int status, String body, Map<String, String> headers, How how) {

        static Reply of(int status, String body) {
            return new Reply(status, body, Map.of(), How.WHOLE);
        }

        Reply with(String header, String value) {
            return new Reply(status, body, Map.of(header, value), how);
        }

        /** The connection ends in the middle of the body. */
        Reply cutOff() {
            return new Reply(status, body, headers, How.CUT_OFF);
        }

        /** Every seven bytes are a chunk of their own. */
        Reply inPieces() {
            return new Reply(status, body, headers, How.PIECES);
        }

        /** The headers, then one heartbeat every second, without end. */
        static Reply dripping(int status) {
            return new Reply(status, null, Map.of(), How.DRIPS);
        }

        /** The connection ends without an answer. */
        static Reply closed() {
            return of(0, "");
        }

        /** The headers arrive, the body never does. */
        static Reply stalling(int status) {
            return new Reply(status, null, Map.of(), How.STALLS);
        }
    }

    interface Script {
        Reply answer(Request request) throws IOException;
    }

    final List<Request> requests = new CopyOnWriteArrayList<>();
    /** Answers in place of the real server unless it gives null. */
    volatile java.util.function.Function<Request, Reply> instead = request -> null;
    /** The real server gets such a request, and its answer is dropped with the connection. */
    volatile java.util.function.Predicate<Request> answerLost = request -> false;
    /** Runs before a request is passed on. */
    volatile java.util.function.Consumer<Request> first = request -> {};
    private final HttpServer server;
    private final ExecutorService threads = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory());

    private interface Handler {
        void handle(HttpExchange exchange, Request request) throws IOException;
    }

    private StandIn(int port, Handler handler) {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 100);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(threads);
        server.createContext("/", exchange -> {
            Request request = new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(), exchange.getRequestHeaders(),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), System.nanoTime(), exchange.getRemoteAddress().getPort());
            requests.add(request);
            try (exchange) {
                handler.handle(exchange, request);
            }
        });
        server.start();
    }

    static StandIn answering(Script script) {
        return answering(0, script);
    }

    static StandIn answering(int port, Script script) {
        return new StandIn(port, (exchange, request) -> send(exchange, script.answer(request)));
    }

    private static void send(HttpExchange exchange, Reply reply) throws IOException {
        if (reply.status() == 0) {
            return;
        }
        reply.headers().forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
        if (reply.how() == How.STALLS || reply.how() == How.DRIPS) {
            exchange.sendResponseHeaders(reply.status(), 0);
            exchange.getResponseBody().flush();
            for (int second = 0; second < 30; second++) {
                Wait.pause(1_000);
                if (reply.how() == How.DRIPS) {
                    exchange.getResponseBody().write("{\"type\":\"heartbeat\",\"data\":{}}\n".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                }
            }
            return;
        }
        byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
        if (reply.how() == How.PIECES) {
            exchange.sendResponseHeaders(reply.status(), 0);
            for (int at = 0; at < body.length; at += 7) {
                exchange.getResponseBody().write(body, at, Math.min(7, body.length - at));
                exchange.getResponseBody().flush();
            }
            return;
        }
        exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length + (reply.how() == How.CUT_OFF ? 100 : 0));
        exchange.getResponseBody().write(body);
    }

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    static StandIn before(String url) {
        StandIn[] self = new StandIn[1];
        self[0] = new StandIn(0, (exchange, request) -> {
            self[0].first.accept(request);
            Reply scripted = self[0].instead.apply(request);
            if (scripted != null) {
                send(exchange, scripted);
                return;
            }
            HttpRequest.Builder onwards = HttpRequest.newBuilder(URI.create(url.replaceAll("/$", "") + request.path()))
                    .method(request.method(), HttpRequest.BodyPublishers.ofString(request.body()));
            for (String header : List.of("Authorization", "Content-Type")) {
                if (exchange.getRequestHeaders().containsKey(header)) {
                    onwards.setHeader(header, exchange.getRequestHeaders().getFirst(header));
                }
            }
            try {
                HttpResponse<InputStream> answer = HTTP.send(onwards.build(), HttpResponse.BodyHandlers.ofInputStream());
                if (self[0].answerLost.test(request)) {
                    answer.body().readAllBytes();
                    return;
                }
                for (String header : List.of("Server", "Content-Type")) {
                    answer.headers().firstValue(header).ifPresent(value -> exchange.getResponseHeaders().set(header, value));
                }
                exchange.sendResponseHeaders(answer.statusCode(), 0);
                try (InputStream in = answer.body(); OutputStream out = exchange.getResponseBody()) {
                    byte[] buffer = new byte[8_192];
                    for (int read; (read = in.read(buffer)) >= 0;) {
                        out.write(buffer, 0, read);
                        out.flush();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        return self[0];
    }

    List<String> paths() {
        return requests.stream().map(Request::path).toList();
    }

    int port() {
        return server.getAddress().getPort();
    }

    String url() {
        return "http://127.0.0.1:" + port();
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }
}
