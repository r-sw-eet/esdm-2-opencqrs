package io.github.rsweet.esdm2opencqrs.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.model.Wiring;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class MockSystemsTest {

    private static HttpResponse<String> call(int port, String method, String path) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .method(method, HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    // blueprint-test: C4.mock-fails-the-first-call
    @Test
    void theFirstCallFailsAndTheCallsAreCounted() throws Exception {
        Wiring wiring = Wiring.load(Path.of("examples/external-systems/external-systems"));
        var system = wiring.outbound().entrySet().iterator().next();
        Wiring.Call capability = system.getValue().calls().values().iterator().next();
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        MockSystems mock = MockSystems.start(port, wiring);
        try {
            String route = "/" + system.getKey() + capability.path();
            assertThat(call(port, capability.method(), route).statusCode()).isEqualTo(500);
            assertThat(call(port, capability.method(), route).statusCode()).isEqualTo(200);
            assertThat(call(port, capability.method(), "/" + system.getKey() + "/no-such-route").statusCode()).isEqualTo(404);
            assertThat(call(port, "GET", "/mock/" + system.getKey() + "/calls").body())
                    .isEqualTo("{\"attempts\":2,\"capability\":\"" + capability.capability() + "\"}");
        } finally {
            mock.stop();
        }
    }
}
