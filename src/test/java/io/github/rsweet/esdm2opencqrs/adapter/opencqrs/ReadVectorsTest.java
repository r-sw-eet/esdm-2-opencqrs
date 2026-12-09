package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.checkAll;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.inputs;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.load;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.object;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.model.Schema;
import io.github.rsweet.esdm2opencqrs.plan.QueryPlan;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The shared vectors of the read side, asked of the query controllers of the generated apps over a real MongoDB. */
class ReadVectorsTest {

    /** Reads for a driver: rows as the projections store them, requests decoded as the server of the app decodes them. */
    static final String READS = """
            class Reads {
                final Map<String, Object> controllers = new HashMap<>();
                final Map<String, java.lang.reflect.Method> methods = new HashMap<>();

                void find() {
                    beans().getBeansWithAnnotation(org.springframework.web.bind.annotation.RestController.class).values().forEach(bean -> {
                        for (var method : bean.getClass().getMethods()) {
                            var get = method.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class);
                            if (get != null && method.getParameterCount() == 1 && get.value().length == 1) {
                                controllers.put(get.value()[0].substring(1), bean);
                                methods.put(get.value()[0].substring(1), method);
                            }
                        }
                    });
                }

                void store(Object rows) {
                    for (ReadModel model : ReadModels.ALL) {
                        new Upgrade(database()).ensureIndexes(List.of(model));
                        database().getCollection(model.collection()).deleteMany(new Document());
                        database().getCollection(model.deleted()).deleteMany(new Document());
                        database().getCollection(model.collection() + Vocabulary.SUFFIX).deleteMany(new Document());
                        Rows into = new Rows(database(), model);
                        long position = 0;
                        for (Object each : (List<?>) rows) {
                            Map<String, Object> row = new LinkedHashMap<>((Map<String, Object>) each);
                            into.upsert(row.get("id"), row, ++position);
                        }
                    }
                }

                jakarta.servlet.http.HttpServletRequest request(String raw) {
                    return (jakarta.servlet.http.HttpServletRequest) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class<?>[] {jakarta.servlet.http.HttpServletRequest.class}, (proxy, method, arguments) -> raw);
                }

                Object ask(String query, String request) throws Exception {
                    if (methods.isEmpty()) {
                        find();
                    }
                    var answer = (org.springframework.http.ResponseEntity<?>) methods.get(query).invoke(controllers.get(query), request(request));
                    return JSON.readValue(JSON.writeValueAsString(answer.getBody()), Object.class);
                }

                Object refused(Object body) {
                    Map<?, ?> error = (Map<?, ?>) body;
                    Map<?, ?> details = (Map<?, ?>) error.get("details");
                    return map("error", error.get("error"), "errorCode", details.get("errorCode"), "query", details.get("query"),
                            "parameter", details.get("parameter"));
                }

                Object answer(String query, String request) throws Exception {
                    Object body = ask(query, request);
                    if (!(body instanceof Map<?, ?> answer)) {
                        return map("value", body);
                    }
                    if (answer.containsKey("error")) {
                        return refused(body);
                    }
                    if (!answer.containsKey("items")) {
                        return map("value", answer.get("id"));
                    }
                    Map<String, Object> value = new LinkedHashMap<>((Map<String, Object>) answer);
                    value.put("ids", ((List<?>) value.remove("items")).stream().map(row -> ((Map<?, ?>) row).get("id")).toList());
                    return map("value", value);
                }
            }
            Reads reads = new Reads();
            List<Object> out = new ArrayList<>();
            """;

    // blueprint-test: V.parse-params
    @Test
    void parseParams() {
        Vectors.Suite suite = load("parse-params");
        String declared = suite.cases().stream().map(one -> "declared.add(List.of(" + Schema.fromRaw(object(one.input().get("parameters"))).fields().stream()
                .map(field -> QueryEmitter.param(QueryPlan.param(field))).collect(Collectors.joining(", ")) + "));\n").collect(Collectors.joining());
        for (boolean postgres : VectorsTest.TARGETS) {
            checkAll(suite, GeneratedApp.of("directory", postgres).ask(Map.of(), Map.of("cases", inputs(suite)), READS
                    + "List<List<QueryEngine.Param>> declared = new ArrayList<>();\n" + declared + """
                    for (Object one : (List<?>) input.get("cases")) {
                        Map<?, ?> i = (Map<?, ?>) one;
                        var spec = new QueryEngine.Spec((String) i.get("query"), true, "id", declared.get(out.size()), List.of(), Map.of(), null, List.of());
                        var decoded = QueryEngine.parameters((String) i.get("raw"));
                        try {
                            out.add(map("value", QueryEngine.parseParams(spec, decoded)));
                        } catch (RuntimeException refusal) {
                            out.add(reads.refused(JSON.readValue(JSON.writeValueAsString(
                                    QueryEngine.run(spec, decoded, null).body()), Object.class)));
                        }
                    }
                    return out;"""));
        }
    }

    private static void byRows(String name, String example) {
        Vectors.Suite suite = load(name);
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                checkAll(suite, GeneratedApp.of(example, postgres).ask(stores.env(), Map.of("cases", inputs(suite), "data", suite.data()), READS + """
                        Object stored = null;
                        Map<Integer, Object> answers = new TreeMap<>();
                        List<?> cases = (List<?>) input.get("cases");
                        for (Object rows : ((Map<?, ?>) input.get("data")).keySet()) {
                            reads.store(((Map<?, ?>) input.get("data")).get(rows));
                            for (int n = 0; n < cases.size(); n++) {
                                Map<?, ?> i = (Map<?, ?>) cases.get(n);
                                if (rows.equals(i.get("rows"))) {
                                    answers.put(n, reads.answer((String) i.get("query"), (String) i.get("request")));
                                }
                            }
                        }
                        return new ArrayList<>(answers.values());"""));
            }
        }
    }

    // blueprint-test: V.list
    @Test
    void list() {
        byRows("list", "directory");
    }

    // blueprint-test: V.search-cases
    @Test
    void searchCases() {
        byRows("search-cases", "search");
    }

    /** One request of a product suite and the answer its case gives for it. */
    private record Asked(String where, String query, String request, Map<String, Object> want) {}

    private static String text(Object list, int place) {
        return (String) ((List<?>) list).get(place);
    }

    private static String joined(String... parts) {
        return String.join("&", java.util.Arrays.stream(parts).filter(part -> part != null && !part.isEmpty()).toList());
    }

    private static String parameter(String request, String name) {
        for (String part : request.split("&")) {
            if (part.startsWith(name + "=")) {
                return part.substring(name.length() + 1);
            }
        }
        return null;
    }

    private static List<Object> page(List<?> whole, String request, int size) {
        int page = parameter(request, "page") == null ? 1 : Integer.parseInt(parameter(request, "page"));
        int rows = parameter(request, "pageSize") == null ? size : Integer.parseInt(parameter(request, "pageSize"));
        return new ArrayList<>(whole.subList(Math.min((page - 1) * rows, whole.size()), Math.min(page * rows, whole.size())));
    }

    private static List<int[]> places(Vectors.Suite suite, Vectors.Case one, int orders, int pages, boolean full) {
        List<int[]> out = new ArrayList<>();
        if (full) {
            for (int order = 0; order < orders; order++) {
                for (int page = 0; page < pages; page++) {
                    out.add(new int[] {order, page});
                }
            }
            return out;
        }
        ((List<?>) suite.data().get("sample")).stream().map(Vectors::object).filter(each -> one.id().equals(each.get("case")))
                .forEach(each -> out.add(new int[] {((Number) each.get("order")).intValue(), ((Number) each.get("page")).intValue()}));
        return out;
    }

    private static void ask(Vectors.Suite suite, List<Asked> asked, java.util.function.Function<Boolean, GeneratedApp> app) {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                List<?> got = (List<?>) app.apply(postgres).ask(stores.env(), Map.of("rows", suite.data().get("rows"),
                        "asked", asked.stream().map(each -> List.of(each.query(), each.request())).toList()), READS + """
                        reads.store(input.get("rows"));
                        for (Object each : (List<?>) input.get("asked")) {
                            out.add(reads.answer((String) ((List<?>) each).get(0), (String) ((List<?>) each).get(1)));
                        }
                        return out;""");
                List<String> failures = new ArrayList<>();
                for (int n = 0; n < asked.size(); n++) {
                    Vectors.differs(failures, asked.get(n).where(), got.get(n), Map.of("value", asked.get(n).want()));
                }
                Vectors.report(suite.name(), failures, asked.size());
            }
        }
    }

    private static void listProduct(boolean full) {
        Vectors.Suite suite = load("list-product");
        List<?> orders = (List<?>) suite.data().get("orders");
        List<?> pages = (List<?>) suite.data().get("pages");
        List<Asked> asked = new ArrayList<>();
        for (Vectors.Case one : suite.cases()) {
            Map<String, Object> value = object(one.expect().get("value"));
            for (int[] place : places(suite, one, orders.size(), pages.size(), full)) {
                String request = joined((String) one.input().get("filter"), text(orders, place[0]), text(pages, place[1]));
                asked.add(new Asked(one.id() + " " + request, (String) one.input().get("query"), request, Map.of("total", value.get("total"),
                        "ids", page((List<?>) ((List<?>) value.get("ids")).get(place[0]), request, 10))));
            }
        }
        assertThat(asked).hasSize(full ? suite.cases().size() * orders.size() * pages.size() : ((List<?>) suite.data().get("sample")).size());
        ask(suite, asked, postgres -> GeneratedApp.of(object(object(suite.data().get("models")).get("directory")), postgres));
    }

    // blueprint-test: V.list-product-sample
    @Test
    void listProductSample() {
        listProduct(false);
    }

    // blueprint-test: V.list-product
    @Tag("full")
    @Test
    void listProductInFull() {
        listProduct(true);
    }

    private static void search(boolean full) {
        Vectors.Suite suite = load("search");
        List<Asked> asked = new ArrayList<>();
        for (Vectors.Case one : suite.cases()) {
            String query = (String) one.input().get("query");
            List<?> orders = (List<?>) object(suite.data().get("orders")).get(query);
            List<?> pages = (List<?>) object(suite.data().get("pages")).get(query);
            Map<String, Object> value = object(one.expect().get("value"));
            for (int[] place : places(suite, one, orders.size(), pages.size(), full)) {
                String words = (String) one.input().get("words");
                String request = joined(words, (String) one.input().get("filter"), text(orders, place[0]), text(pages, place[1]));
                List<Object> ids = page((List<?>) ((List<?>) value.get("ids")).get(place[0]), request, 15);
                Map<String, Object> want = new LinkedHashMap<>();
                want.put("ids", ids);
                want.put("total", value.get("total"));
                if (value.containsKey("facets")) {
                    want.put("facets", value.get("facets"));
                }
                String near = parameter(request, "near");
                String asking = parameter(request, "q");
                if (near != null || asking != null && java.net.URLDecoder.decode(asking, java.nio.charset.StandardCharsets.UTF_8).matches("(?s).*[\\p{L}\\p{Nd}].*")) {
                    want.put("hits", ids.stream().map(id -> {
                        Map<String, Object> hit = new LinkedHashMap<>();
                        hit.put("matchedIn", object(value.getOrDefault("matchedIn", Map.of())).getOrDefault(String.valueOf(id), List.of()));
                        if (near != null) {
                            hit.put("distance", object(object(suite.data().get("distances")).get(near)).get(String.valueOf(id)));
                        }
                        return hit;
                    }).toList());
                }
                asked.add(new Asked(one.id() + " " + request, query, request, want));
            }
        }
        assertThat(asked).hasSize(full ? 2752 : ((List<?>) suite.data().get("sample")).size());
        ask(suite, asked, postgres -> GeneratedApp.of("search", postgres));
    }

    // blueprint-test: V.search-sample
    @Test
    void searchSample() {
        search(false);
    }

    // blueprint-test: V.search
    @Tag("full")
    @Test
    void searchInFull() {
        search(true);
    }
}
