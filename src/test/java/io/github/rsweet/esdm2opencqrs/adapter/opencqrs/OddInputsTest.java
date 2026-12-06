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

/** Odd inputs the conformance level 2 probe sends: none of them may answer 5xx. */
class OddInputsTest {

    private static final String HUGE = "99999999999999999999";

    /** The upstream exception shape the emitted check reads, reduced to what it touches. */
    private static final String FAILURES = """
            package app.todo.support;
            import com.opencqrs.esdb.client.ClientException;
            public final class Failures {
                public static RuntimeException store(int status, String body) {
                    return new RuntimeException("http client error",
                            new ClientException.HttpException.HttpClientException("HTTP client request error: " + body, status));
                }
            }
            """;

    private static Map<String, String> files;
    private static InMemoryJava app;

    @BeforeAll
    static void compileTodo() {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/todo/model")));
        files = new OpenCqrsAdapter().generate(model, new LinkedHashMap<>(Map.of())).files();
        String controller = files.get("src/main/java/app/todo/read/tasks/tasks/TasksQueryController.java");

        StringBuilder probe = new StringBuilder("package app.todo.support;\npublic final class Probe {\n");
        Matcher spec = Pattern.compile("private static final QueryEngine\\.Spec (\\w+) = (new QueryEngine\\.Spec\\(.*?\\));\\n",
                Pattern.DOTALL).matcher(controller);
        while (spec.find()) {
            probe.append("    public static QueryEngine.Spec ").append(spec.group(1)).append("() { return ")
                    .append(spec.group(2)).append("; }\n");
        }
        probe.append("}\n");
        Map<String, String> sources = new LinkedHashMap<>();
        // The refusal also asks the app's store, so the store and what it reaches compile with it.
        for (String name : List.of("QueryEngine", "Text", "Dyn", "MalformedSubject", "Store", "Subscription", "Registry",
                "Cursor", "Failure", "Errors", "Write", "Reaction", "Roles", "Worker", "DomainRuleException", "IllegalTransitionException",
                "GuardViolationException", "Telemetry", "SubscriptionIds")) {
            String file = files.get("src/main/java/app/todo/support/" + name + ".java");
            if (file != null) {
                sources.put("app.todo.support." + name, file);
            }
        }
        sources.put("app.todo.support.Probe", probe.toString());
        sources.put("app.todo.support.Failures", FAILURES);
        sources.put("com.opencqrs.esdb.client.ClientException", RuntimeHarness.CLIENT_EXCEPTION);
        sources.put("com.opencqrs.esdb.client.eventql.EventQuery", RuntimeHarness.EVENT_QUERY);
        sources.put("com.opencqrs.esdb.client.Precondition", RuntimeHarness.PRECONDITION);
        sources.put("com.opencqrs.framework.client.ConcurrencyException", RuntimeHarness.CONCURRENCY);
        sources.put("com.opencqrs.framework.command.Command", RuntimeHarness.COMMAND);
        sources.put("com.opencqrs.framework.command.CommandSubjectAlreadyExistsException", RuntimeHarness.ALREADY_EXISTS);
        sources.put("org.slf4j.Logger", RuntimeHarness.SLF4J_LOGGER);
        sources.put("org.slf4j.LoggerFactory", RuntimeHarness.SLF4J_FACTORY);
        app = InMemoryJava.compile(sources);
    }

    private record Answer(int status, Map<String, Object> body) {}

    @SuppressWarnings("unchecked")
    private static Answer list(String parameter, String value, int rows) {
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (int i = 1; i <= rows; i++) {
            tasks.add(new LinkedHashMap<>(Map.of("id", "t" + i, "title", "Task " + i)));
        }
        Object result = app.call("app.todo.support.QueryEngine", "run",
                app.call("app.todo.support.Probe", "LIST_TASKS"), Map.of(parameter, List.of(value)), tasks);
        try {
            return new Answer((int) result.getClass().getMethod("status").invoke(result),
                    (Map<String, Object>) result.getClass().getMethod("body").invoke(result));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** Catches {@code Long.parseLong} on a page past the long range (a 500): nimbus answers no rows. */
    @Test
    void aPageBeyondTheLongRangeAnswersAnEmptyPage() {
        Answer answer = list("page", HUGE, 3);
        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body().get("items")).isEqualTo(List.of());
        assertThat(answer.body().get("total")).isEqualTo(3L);
    }

    /** Catches {@code (page - 1) * size} in long arithmetic: it wraps negative and the slice throws. */
    @Test
    void theLargestLongPageDoesNotOverflowTheSlice() {
        Answer answer = list("page", String.valueOf(Long.MAX_VALUE), 3);
        assertThat(answer.status()).isEqualTo(200);
        assertThat(answer.body().get("items")).isEqualTo(List.of());
    }

    /** Catches a pageSize past the long range that crashes instead of being refused above its maximum. */
    @Test
    void aPageSizeBeyondTheLongRangeIsRefusedAboveItsMaximum() {
        Answer answer = list("pageSize", HUGE, 3);
        assertThat(answer.status()).isEqualTo(400);
        assertThat(String.valueOf(answer.body())).contains("pageSize must be at most 200");
    }

    private static boolean refused(int status, String body) {
        return (boolean) app.call("app.todo.support.MalformedSubject", "refused",
                app.call("app.todo.support.Failures", "store", status, body));
    }

    /** Catches a mapping of every store 400, or of every store failure, onto the unknown-id answer. */
    @Test
    void onlyTheStoresMalformedSubjectRefusalCounts() {
        assertThat(refused(400, "subject is malformed: expected a slash-separated path such as '/books/42'")).isTrue();
        assertThat(refused(400, "source is malformed: expected a URI")).isFalse();
        assertThat(refused(500, "subject is malformed")).isFalse();
        assertThat(refused(409, "precondition failed")).isFalse();
    }

    /** Catches a controller that lets the refusal through (a 500) or swallows every other failure. */
    @Test
    void aCommandOnARefusedSubjectAnswersLikeAnUnknownId() {
        String controller = files.get("src/main/java/app/todo/write/tasks/task/TaskController.java");
        assertThat(controller).as("the task command controller").isNotNull();
        assertThat(controller)
                .contains("if (MalformedSubject.refused(failure)) {")
                .contains("throw new IllegalTransitionException(\"rename-task\", \"undefined\");")
                .contains("throw new IllegalTransitionException(\"add-task\", \"undefined\");")
                .contains("throw failure;");
    }
}
