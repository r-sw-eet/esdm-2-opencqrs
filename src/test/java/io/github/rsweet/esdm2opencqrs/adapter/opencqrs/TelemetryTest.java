package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** The spans and metrics of the contract, read from exporters in memory. */
class TelemetryTest {

    private static final String CALLS = """
            web();
            positions();
            record();
            Map<String, Object> company = map("id", "c1", "slug", "c1", "name", "Firma", "district", "ML", "branchCodes", List.of(), "listedOn", "2026-01-01");
            Map<String, Object> other = new LinkedHashMap<>(company);
            other.put("id", "c2");
            Map<String, Object> wrong = new LinkedHashMap<>(company);
            wrong.put("name", 7);
            """;
    private static final String ALL = CALLS + """
            List<Object> statuses = new ArrayList<>();
            for (Object body : List.of(company, other, wrong, "not json")) {
                statuses.add(post("/listing/list-company", body).status());
            }
            for (String query : List.of("page=two", "district=ML")) {
                statuses.add(get("/listing/find-companies?" + query).status());
            }
            """;

    private static void directory(String expected, String body) {
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.fresh(GeneratedApp.of("directory", postgres), expected.replace("<store>", postgres ? "postgresql" : "eventsourcingdb"), body, "Spans");
        }
    }

    private static String http(String method, String path, int status) {
        return "['HTTP " + method + " " + path + "', 'SERVER', " + (status >= 400) + ", {'correlation_id': true, 'http.method': '" + method + "', 'http.status_code': " + status
                + ", 'http.target': '" + path + "', 'url.path': '" + path + "'}]";
    }

    private static String routed(String router, String destination, boolean error) {
        return "['router.route', 'INTERNAL', " + error + ", {'correlation_id': true, 'messaging.destination': '" + destination + "', 'messaging.operation': 'route', "
                + "'messaging.router_name': '" + router + "', 'messaging.system': 'nimbusRouter'}]";
    }

    // blueprint-test: R3-5.spans-are-the-contract
    @Test
    void spansAreTheContract() {
        String list = "/listing/list-company";
        String find = "/listing/find-companies";
        String command = "directory.company.list-company";
        String query = "directory.listing.find-companies";
        String write = "['<store>.writeEvents', 'CLIENT', false, {'db.operation': 'writeEvents', 'db.system': '<store>'}]";
        directory("[[200, 200, 400, 400, 400, 400], ['HTTP GET " + find + "', 'HTTP POST " + list + "', '<store>.writeEvents', 'router.route'], ["
                + http("POST", list, 200) + "," + http("POST", list, 200) + "," + http("POST", list, 400) + "," + http("POST", list, 400) + ","
                + http("GET", find, 400) + "," + http("GET", find, 400) + "], ["
                + routed("commandRouter", command, false) + "," + routed("commandRouter", command, false) + "," + routed("commandRouter", command, true) + ","
                + routed("queryRouter", query, true) + "," + routed("queryRouter", query, true) + "], [" + write + "," + write + "]]", ALL + """
                until(5_000, () -> spans("HTTP").size() == 6);
                String store = (env.containsKey("POSTGRES_URL") ? "postgresql" : "eventsourcingdb") + ".writeEvents";
                return List.of(statuses, sorted(new ArrayList<>(names())), spans("HTTP"), spans("router.route"), spans(store));""");
    }

    // blueprint-test: R3-5.metrics-are-the-contract
    @Test
    void metricsAreTheContract() {
        String command = "message_type=directory.company.list-company";
        String query = "message_type=directory.listing.find-companies";
        directory("{'router_messages_routed_total': ['', ['{" + command + ", router_name=commandRouter, status=error} 1', '{" + command
                + ", router_name=commandRouter, status=success} 2', '{" + query + ", router_name=queryRouter, status=error} 2']],"
                + " 'router_routing_duration_seconds': ['s', ['{" + command + ", router_name=commandRouter} 3', '{" + query + ", router_name=queryRouter} 2']],"
                + " '<store>_operation_total': ['', ['{operation=writeEvents, status=success} 2']],"
                + " '<store>_operation_duration_seconds': ['s', ['{operation=writeEvents} 2']], '<store>_event_size_bytes': ['By', ['{} 2']]}", ALL + "return metrics();");
    }

    // blueprint-test: R3-5.failed-append-is-an-error-span
    @Test
    void failedAppendIsAnErrorSpan() {
        for (boolean postgres : VectorsTest.TARGETS) {
            String store = postgres ? "postgresql" : "eventsourcingdb";
            Drivers.fresh(GeneratedApp.of("external-systems", postgres),
                    "[200, 409, 'SUBJECT_NOT_PRISTINE', [false, true], ['{operation=writeEvents, status=error} 1', '{operation=writeEvents, status=success} 1']]", """
                    web();
                    positions();
                    record();
                    Map<String, Object> company = map("id", "c-1", "name", "Firma", "email", "f@example.org");
                    int first = post("/listing/list-company", company).status();
                    Answered second = post("/listing/list-company", company);
                    return List.of(first, second.status(), second.code(), spans("%s.writeEvents").stream().map(span -> ((List<?>) span).get(2)).toList(),
                            ((List<?>) metrics().get("%s_operation_total")).get(1));""".formatted(store, store), "Spans");
        }
    }

    // blueprint-test: R3-6.refused-field-is-a-router-error
    @Test
    void refusedFieldIsARouterError() {
        directory("[400, 'INVALID_INPUT', [" + routed("commandRouter", "directory.company.list-company", true)
                + "], ['{message_type=directory.company.list-company, router_name=commandRouter, status=error} 1']]", CALLS + """
                Answered answer = post("/listing/list-company", wrong);
                return List.of(answer.status(), answer.code(), spans("router.route"), ((List<?>) metrics().get("router_messages_routed_total")).get(1));""");
    }

    // blueprint-test: R3-6.not-json-never-reaches-the-router
    @Test
    void notJsonNeverReachesTheRouter() {
        directory("[400, 'INVALID_BODY', [" + http("POST", "/listing/list-company", 400) + "], [], false]", CALLS + """
                Answered answer = post("/listing/list-company", "not json");
                return List.of(answer.status(), answer.code(), spans("HTTP"), spans("router.route"), metrics().containsKey("router_messages_routed_total"));""");
    }

    // blueprint-test: R3-5.no-endpoint-no-telemetry
    @Test
    void noEndpointNoTelemetry() {
        for (boolean postgres : VectorsTest.TARGETS) {
            for (boolean endpoint : new boolean[] {false, true}) {
                try (Stores stores = Stores.fresh(postgres); StandIn collector = StandIn.answering(request -> StandIn.Reply.of(200, ""))) {
                    Map<String, String> env = stores.env();
                    env.put("APP_ROLE", "all");
                    env.put("OTEL_EXPORTER_OTLP_ENDPOINT", endpoint ? collector.url() : "");
                    env.put("OTEL_BSP_SCHEDULE_DELAY", "200");
                    try (RunningApp app = GeneratedApp.of("directory", postgres).start(env).ready()) {
                        assertThat(app.get("/listing/find-companies").status()).isEqualTo(200);
                        if (endpoint) {
                            Wait.until(30, app::output, () -> collector.paths().contains("/v1/traces"));
                        } else {
                            Wait.pause(6_000);
                            assertThat(collector.requests).isEmpty();
                            assertThat(app.output()).doesNotContainIgnoringCase("otlp").doesNotContainIgnoringCase("exporter");
                        }
                    }
                }
            }
        }
    }
}
