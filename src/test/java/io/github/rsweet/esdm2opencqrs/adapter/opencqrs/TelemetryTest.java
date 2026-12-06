package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

/**
 * Blueprint R3-5 to R3-8 on the emitted directory app (the real controllers, error mapping and filter on Spring MVC,
 * appends into a real EventSourcingDB): the exact span and metric set, a refused 400 inside router.route, the query
 * refusal codes and UUIDv7 ids.
 */
class TelemetryTest {

    private static final String NAME = "w3-opencqrs-t-esdb-telemetry";
    private static final int PORT = Containers.freePort();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String UUID_V7 = "[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}";

    // The framework's router, stood in: each command appends one event through the store port, as a handler would.
    private static final String ROUTER = """
            package com.opencqrs.framework.command;
            public class CommandRouter {
                public static volatile java.util.function.BiFunction<Command, java.util.Map<String, ?>, Object> handler =
                        (command, meta) -> null;
                @SuppressWarnings("unchecked")
                public <R> R send(Command command, java.util.Map<String, ?> metaData) {
                    return (R) handler.apply(command, metaData);
                }
            }
            """;

    private static final String DRIVE = """
            package t.drive;
            import java.util.*;
            public final class Drive {
                public static Object[] controllers(String url, String token) {
                    t.support.Store store = new t.support.Store(java.net.URI.create(url), token,
                            tools.jackson.databind.json.JsonMapper.builder().build());
                    com.opencqrs.framework.command.CommandRouter.handler = (command, meta) -> {
                        Map<String, Object> data = new LinkedHashMap<>();
                        data.put("payload", Map.of("subject", command.getSubject()));
                        data.put("nimbusMeta", new LinkedHashMap<>(meta));
                        store.append(List.of(Map.of("source", "https://t.io", "subject", command.getSubject(), "type", "io.t.listed",
                                "data", data)), List.of());
                        return command.getSubject().substring(command.getSubject().lastIndexOf('/') + 1);
                    };
                    var mongo = new org.springframework.data.mongodb.core.MongoTemplate(
                            com.mongodb.client.MongoClients.create("mongodb://127.0.0.1:1/?serverSelectionTimeoutMS=500"), "unused");
                    return new Object[] {
                        new t.write.listing.company.CompanyController(
                                new t.write.listing.company.CompanyCommands(new com.opencqrs.framework.command.CommandRouter())),
                        new t.read.listing.companies.CompaniesQueryController(mongo)};
                }
            }
            """;

    private static String url;
    private static InMemoryJava app;

    @BeforeAll
    static void start() {
        url = Containers.esdb(NAME, PORT);
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("basePackage", "t");
        Map<String, String> files = new OpenCqrsAdapter()
                .generate(ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/directory/model"))), options).files();
        Map<String, String> extra = new LinkedHashMap<>();
        files.forEach((path, code) -> {
            if (!path.startsWith("src/main/java/t/") || !path.endsWith(".java")) {
                return;
            }
            String name = path.substring("src/main/java/".length(), path.length() - ".java".length());
            boolean wanted = name.startsWith("t/write/listing/company/commands/")
                    || name.matches("t/write/listing/company/Company(Controller|Commands)")
                    || name.matches("t/read/listing/companies/Companies(QueryController|Row|SortCopies)")
                    || name.matches("t/support/(EventSchemas|QueryEngine|MongoStore|Text|Dyn|Telemetry|TelemetryFilter|ApiError|Vocabulary|"
                            + "Write|Store|Errors|GuardViolationException|IllegalTransitionException|MalformedSubject)")
                    || name.equals("t/config/ApiExceptionHandler");
            if (wanted) {
                extra.put(name.replace('/', '.'), code);
            }
        });
        extra.put("t.support.Failure", Runtime.failure("t", files));
        extra.put("com.opencqrs.framework.command.CommandRouter", ROUTER);
        extra.put("t.drive.Drive", DRIVE);
        app = RuntimeHarness.compile(false, extra);
    }

    @AfterAll
    static void stop() {
        Containers.remove(NAME);
    }

    private static Map<String, Object> call(MockMvc mvc, MockHttpServletRequestBuilder request) throws Exception {
        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        @SuppressWarnings("unchecked")
        Map<String, Object> body = JSON.readValue(response.getContentAsString(), Map.class);
        Map<String, Object> shown = new LinkedHashMap<>();
        shown.put("status", response.getStatus());
        if (body.get("id") != null) {
            shown.put("id", body.get("id"));
        }
        if (body.get("error") != null) {
            shown.put("error", body.get("error"));
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) body.get("details");
            shown.put("errorCode", details.get("errorCode"));
            if (details.get("parameter") != null) {
                shown.put("parameter", details.get("parameter"));
            }
        }
        return shown;
    }

    private static MockHttpServletRequestBuilder company(String slug, Object name) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("slug", slug);
        body.put("name", name);
        body.put("district", "ML");
        body.put("branchCodes", List.of());
        body.put("listedOn", "2026-01-01");
        return MockMvcRequestBuilders.post("/listing/list-company").contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(body));
    }

    @Test
    @SuppressWarnings("unchecked")
    void spanAndMetricNamesARefused400InsideRouterRouteQueryCodesAndUuidV7Ids() throws Exception {
        Object[] controllers = (Object[]) app.call("t.drive.Drive", "controllers", url, Containers.ESDB_TOKEN);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controllers)
                .setControllerAdvice(app.type("t.config.ApiExceptionHandler").getConstructor().newInstance())
                .addFilters((jakarta.servlet.Filter) app.type("t.support.TelemetryFilter").getConstructor().newInstance())
                .build();
        try (TelemetryCapture capture = new TelemetryCapture(app, "t.support.Telemetry")) {
            Map<String, Object> first = call(mvc, company("a", "Firma"));
            Thread.sleep(3);
            Map<String, Object> second = call(mvc, company("b", "Firma"));
            Map<String, Object> answers = new LinkedHashMap<>();
            answers.put("badField", call(mvc, company("c", 7)));
            answers.put("notJson", call(mvc, MockMvcRequestBuilders.post("/listing/list-company")
                    .contentType(MediaType.APPLICATION_JSON).content("not json")));
            answers.put("badParameter", call(mvc, MockMvcRequestBuilders.get("/listing/find-companies?page=two")));
            answers.put("unknownParameter", call(mvc, MockMvcRequestBuilders.get("/listing/find-companies?district=ML")));

            String one = (String) first.get("id");
            String two = (String) second.get("id");
            assertThat(one).matches(UUID_V7);
            assertThat(two).matches(UUID_V7).as("a later minted id sorts later").isGreaterThan(one);
            assertThat(answers).isEqualTo(Map.of(
                    "badField", Map.of("status", 400, "error", "INVALID_INPUT", "errorCode", "INVALID_INPUT"),
                    "notJson", Map.of("status", 400, "error", "INVALID_INPUT", "errorCode", "INVALID_BODY"),
                    "badParameter", Map.of("status", 400, "error", "INVALID_INPUT", "errorCode", "INVALID_PARAMETER", "parameter", "page"),
                    "unknownParameter", Map.of("status", 400, "error", "INVALID_INPUT", "errorCode", "UNKNOWN_PARAMETER",
                            "parameter", "district")));

            TreeSet<String> names = new TreeSet<>();
            capture.finished().forEach(span -> names.add(span.getName()));
            assertThat(names).containsExactly("HTTP GET /listing/find-companies", "HTTP POST /listing/list-company",
                    "eventsourcingdb.writeEvents", "router.route");

            List<Map<String, Object>> server = capture.spans("HTTP POST /listing/list-company");
            assertThat(server).hasSize(4);
            List<Object> statuses = server.stream().map(span -> ((Map<String, Object>) span.get("attributes")).get("http.status_code")).toList();
            assertThat(statuses).containsExactly(200L, 200L, 400L, 400L);
            assertThat(server).allSatisfy(span -> {
                assertThat(span.get("kind")).isEqualTo("SERVER");
                Map<String, Object> attributes = (Map<String, Object>) span.get("attributes");
                assertThat(attributes).containsKeys("http.method", "url.path", "http.target", "correlation_id", "http.status_code");
                assertThat(attributes.get("url.path")).isEqualTo("/listing/list-company");
                assertThat(span.get("status")).isEqualTo((Long) attributes.get("http.status_code") >= 400 ? "ERROR" : "UNSET");
            });

            String command = "directory.company.list-company";
            String query = "directory.listing.find-companies";
            List<Map<String, Object>> routed = capture.spans("router.route");
            assertThat(routed.stream().map(span -> {
                Map<String, Object> attributes = new LinkedHashMap<>((Map<String, Object>) span.get("attributes"));
                assertThat(attributes.remove("correlation_id")).isInstanceOf(String.class);
                return span.get("kind") + " " + span.get("status") + " " + attributes;
            }).toList()).as("the body that is not JSON never reaches the router; every other refusal is a failed route").containsExactly(
                    "INTERNAL UNSET " + routedAttributes("commandRouter", command),
                    "INTERNAL UNSET " + routedAttributes("commandRouter", command),
                    "INTERNAL ERROR " + routedAttributes("commandRouter", command),
                    "INTERNAL ERROR " + routedAttributes("queryRouter", query),
                    "INTERNAL ERROR " + routedAttributes("queryRouter", query));

            Map<String, Object> write = Map.of("kind", "CLIENT", "status", "UNSET",
                    "attributes", new java.util.TreeMap<>(Map.of("db.system", "eventsourcingdb", "db.operation", "writeEvents")));
            assertThat(capture.spans("eventsourcingdb.writeEvents")).containsExactly(write, write);

            assertThat(capture.metrics()).isEqualTo(Map.of(
                    "eventsourcingdb_event_size_bytes", metric("By", point(Map.of(), "n=2")),
                    "eventsourcingdb_operation_duration_seconds", metric("s", point(Map.of("operation", "writeEvents"), "n=2")),
                    "eventsourcingdb_operation_total", metric("", point(Map.of("operation", "writeEvents", "status", "success"), 2L)),
                    "router_messages_routed_total", metric("",
                            point(Map.of("message_type", command, "router_name", "commandRouter", "status", "error"), 1L),
                            point(Map.of("message_type", command, "router_name", "commandRouter", "status", "success"), 2L),
                            point(Map.of("message_type", query, "router_name", "queryRouter", "status", "error"), 2L)),
                    "router_routing_duration_seconds", metric("s",
                            point(Map.of("message_type", command, "router_name", "commandRouter"), "n=3"),
                            point(Map.of("message_type", query, "router_name", "queryRouter"), "n=2"))));
        }
    }

    private static String routedAttributes(String router, String type) {
        return new java.util.TreeMap<>(Map.of("messaging.system", "nimbusRouter", "messaging.router_name", router,
                "messaging.operation", "route", "messaging.destination", type)).toString();
    }

    private static Map<String, Object> point(Map<String, Object> labels, Object value) {
        Map<String, Object> point = new LinkedHashMap<>();
        point.put("labels", new java.util.TreeMap<>(labels));
        point.put("value", value);
        return point;
    }

    @SafeVarargs
    private static Map<String, Object> metric(String unit, Map<String, Object>... points) {
        Map<String, Object> metric = new LinkedHashMap<>();
        metric.put("unit", unit);
        metric.put("points", java.util.Arrays.stream(points).sorted(java.util.Comparator.comparing(Object::toString)).toList());
        return metric;
    }
}
