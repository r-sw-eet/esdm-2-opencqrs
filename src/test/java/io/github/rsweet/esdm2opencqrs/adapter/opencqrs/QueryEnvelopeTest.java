package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 0008 section 5 on a model without the annotation: the emitted specs, run through the emitted engine. */
class QueryEnvelopeTest {

    private static InMemoryJava app;

    @BeforeAll
    static void compileTodoQueries() {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/todo/model")));
        Map<String, String> files = new OpenCqrsAdapter().generate(model, new LinkedHashMap<>(Map.of())).files();
        String controller = files.get("src/main/java/app/todo/read/tasks/tasks/TasksQueryController.java");
        assertThat(controller).as("the tasks query controller").isNotNull();

        StringBuilder probe = new StringBuilder("package app.todo.support;\npublic final class Probe {\n");
        Matcher spec = Pattern.compile("private static final QueryEngine\\.Spec (\\w+) = (new QueryEngine\\.Spec\\(.*?\\));\\n",
                Pattern.DOTALL).matcher(controller);
        while (spec.find()) {
            probe.append("    public static QueryEngine.Spec ").append(spec.group(1)).append("() { return ")
                    .append(spec.group(2)).append("; }\n");
        }
        probe.append("}\n");
        app = InMemoryJava.compile(Map.of(
                "app.todo.support.Probe", probe.toString(),
                "app.todo.support.QueryEngine", files.get("src/main/java/app/todo/support/QueryEngine.java"),
                "app.todo.support.Text", files.get("src/main/java/app/todo/support/Text.java"),
                "app.todo.support.Dyn", files.get("src/main/java/app/todo/support/Dyn.java")));
    }

    private static Map<String, Object> run(String query, Map<String, List<String>> request, List<Map<String, Object>> rows) {
        Object spec = app.call("app.todo.support.Probe", query);
        Object result = app.call("app.todo.support.QueryEngine", "run", spec, request, rows);
        try {
            int status = (int) result.getClass().getMethod("status").invoke(result);
            assertThat(status).as(query + " status").isEqualTo(200);
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) result.getClass().getMethod("body").invoke(result);
            return body;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static List<Map<String, Object>> tasks(int count) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = count; i >= 1; i--) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", String.format("t%03d", i));
            row.put("title", "Task " + i);
            rows.add(row);
        }
        return rows;
    }

    /** Catches the old bare-array answer and an unpaged list: 60 rows answer 50 items and total 60, in key order. */
    @Test
    void anUnannotatedListAnswersTheEnvelopeAndPagesAtFifty() {
        Map<String, Object> body = run("LIST_TASKS", Map.of(), tasks(60));
        assertThat(body).containsOnlyKeys("items", "total");
        assertThat(body.get("total")).isEqualTo(60L);
        List<?> items = (List<?>) body.get("items");
        assertThat(items).hasSize(50);
        assertThat(((Map<?, ?>) items.get(0)).get("id")).isEqualTo("t001");
    }

    /** Catches a lookup that ignores its key (answering the first row) or answers 404 on a miss. */
    @Test
    void anUnannotatedGetIsAKeyLookupInTheEnvelope() {
        Map<String, Object> hit = run("GET_TASK", Map.of("id", List.of("t007")), tasks(10));
        assertThat(hit.get("total")).isEqualTo(1L);
        assertThat(((Map<?, ?>) ((List<?>) hit.get("items")).get(0)).get("id")).isEqualTo("t007");

        Map<String, Object> miss = run("GET_TASK", Map.of("id", List.of("nope")), tasks(10));
        assertThat(miss.get("items")).isEqualTo(List.of());
        assertThat(miss.get("total")).isEqualTo(0L);
    }

    /** Blueprint R3-7, 0008: a refused parameter answers 400 INVALID_INPUT naming INVALID_PARAMETER or UNKNOWN_PARAMETER. */
    @Test
    @SuppressWarnings("unchecked")
    void aRefusedQueryParameterNamesItsCodeQueryAndParameter() throws Exception {
        Map<String, Map<String, List<String>>> asked = new LinkedHashMap<>();
        asked.put("INVALID_PARAMETER", Map.of("page", List.of("two")));
        asked.put("UNKNOWN_PARAMETER", Map.of("district", List.of("ML")));
        for (Map.Entry<String, Map<String, List<String>>> refusal : asked.entrySet()) {
            Object result = app.call("app.todo.support.QueryEngine", "run", app.call("app.todo.support.Probe", "LIST_TASKS"),
                    refusal.getValue(), tasks(3));
            assertThat(result.getClass().getMethod("status").invoke(result)).isEqualTo(400);
            Map<String, Object> body = (Map<String, Object>) result.getClass().getMethod("body").invoke(result);
            assertThat(body.get("error")).isEqualTo("INVALID_INPUT");
            assertThat(body.get("details")).isEqualTo(Map.of("errorCode", refusal.getKey(), "query", "list-tasks",
                    "parameter", refusal.getValue().keySet().iterator().next()));
        }
    }
}
