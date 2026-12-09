package io.github.rsweet.esdm2opencqrs.conformance;

import com.sun.net.httpserver.HttpServer;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The outbound side of the external-systems scenario (proposal 0010 section 5): an HTTP server that
 * stands in for every wired system, answers the first call of each capability with 500 and every
 * later one with 200, and counts the attempts. No real provider is ever contacted.
 */
final class MockSystems {

    static final String SECRET = "c4-webhook-secret";

    private final HttpServer server;
    private final Wiring wiring;
    private final Map<String, Map<String, Integer>> attempts = new LinkedHashMap<>();

    private MockSystems(HttpServer server, Wiring wiring) {
        this.server = server;
        this.wiring = wiring;
    }

    static MockSystems start(int port, Wiring wiring) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        MockSystems mock = new MockSystems(server, wiring);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().getPath();
            boolean counts = path.startsWith("/mock/");
            int status = counts ? 200 : mock.answer(exchange.getRequestMethod(), path);
            Object answer = counts ? mock.calls(path.substring("/mock/".length())) : Map.of("status", status);
            byte[] body = Observations.canonical(answer).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        System.out.println("  mock   outbound systems on port " + port);
        return mock;
    }

    void stop() {
        server.stop(0);
    }

    private synchronized int answer(String method, String path) {
        String[] parts = path.split("/", 3);
        String system = parts.length > 1 ? parts[1] : "";
        String rest = "/" + (parts.length > 2 ? parts[2] : "");
        Wiring.Outbound outbound = wiring.outbound().get(system);
        if (outbound == null) {
            return 404;
        }
        for (Wiring.Call call : outbound.calls().values()) {
            if (call.method().equalsIgnoreCase(method) && rest.equals(call.path())) {
                int count = attempts.computeIfAbsent(system, k -> new LinkedHashMap<>()).merge(call.capability(), 1, Integer::sum);
                return count == 1 ? 500 : 200;
            }
        }
        return 404;
    }

    /** {@code postbox/calls}: one {@code { capability, attempts }} per called capability. */
    synchronized Object calls(String path) {
        String system = path.split("/")[0];
        List<Object> out = new ArrayList<>();
        attempts.getOrDefault(system, Map.of()).forEach((capability, count) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("capability", capability);
            entry.put("attempts", (long) count);
            out.add(entry);
        });
        return out.size() == 1 ? out.get(0) : out;
    }

    /** Lower-case hex HMAC-SHA256 of the raw body: the signature the emitted route checks. */
    static String sign(String body, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
