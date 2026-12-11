package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What holds for the code of this generator beyond the shared catalog. */
class EmittedAppTest {

    /** Catches Java the IDE marks: a missing serialVersionUID, a redundant cast in a compiled FEEL rule. */
    @Test
    void theEmittedJavaCompilesWithoutAWarning() {
        for (boolean postgres : VectorsTest.TARGETS) {
            for (String example : List.of("library", "directory", "search", "users", "trials", "external-systems", "todo")) {
                assertThat(GeneratedApp.of(example, postgres).warnings()).as(example).isEmpty();
            }
        }
    }

    /** Catches a handler on the framework's own event processing: its retry and cursor would bypass the failure rule. */
    @Test
    void noEmittedCodeRunsOnTheFrameworkEventProcessing() {
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            Generated.library(adapter).forEach((path, code) -> assertThat(code).as(path)
                    .doesNotContain("@EventHandling", "com.opencqrs.framework.eventhandler", "opencqrs.event-handling"));
        }
    }

    /** Catches an app that boots without the settings of the wiring, so the base URL could never point anywhere else. */
    @Test
    void theComposeFilePassesTheWiringEnvThrough() {
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            assertThat(Generated.generate(adapter, "external-systems").get("compose.yaml"))
                    .contains("      POSTBOX_BASE_URL: \"${POSTBOX_BASE_URL:-}\"").contains("      PSP_WEBHOOK_SECRET: \"${PSP_WEBHOOK_SECRET:-}\"");
        }
    }

    /** Catches facets that score every row again: a row is scored once, whatever the number of facets. */
    @Test
    void facetsDoNotScoreAgain() {
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.answers(GeneratedApp.of("library", postgres), Map.of(), Map.of(), "[['genre', 'branch'], 10, 30]", """
                    AtomicInteger reads = new AtomicInteger();
                    List<Map<String, Object>> rows = new ArrayList<>();
                    for (int n = 0; n < 20; n++) {
                        // The authors are read by the scorer only: they are no sort key, no facet and no filter.
                        rows.add(new LinkedHashMap<>(map("id", "c" + n, "title", "Faust", "authors", "Anna Berg", "subjects", List.of("play"), "genre", "g" + n % 3, "branch", "Olda", "lat", 51.0,
                                "lng", 7.0, "inventoryNumber", "" + n, "shelfMark", "A", "status", "available")) {
                            @Override
                            public Object get(Object key) {
                                if ("authors".equals(key)) {
                                    reads.incrementAndGet();
                                }
                                return super.get(key);
                            }
                        });
                    }
                    var store = new QueryEngine.Store() {
                        @Override
                        public List<Map<String, Object>> find(List<List<QueryEngine.Term>> filter) {
                            return rows;
                        }

                        @Override
                        public Set<String> distinct(String field) {
                            return new TreeSet<>(Set.of("anna", "berg", "faust", "play"));
                        }
                    };
                    var request = QueryEngine.parameters("q=anna&pageSize=10");
                    Map<String, Object> body = (Map<String, Object>) JSON.readValue(JSON.writeValueAsString(
                            QueryEngine.run(app.library.read.circulation.catalog.CatalogQueryController.SEARCH_CATALOG, request, store).body()), Object.class);
                    return List.of(((Map<?, ?>) body.get("facets")).keySet(), ((List<?>) body.get("items")).size(), reads.get());""");
        }
    }

    /** Catches a reference app that is not what the generator writes for the todo example. */
    @Test
    void theReferenceAppIsTheGeneratedTodoApp(@TempDir Path out) throws IOException {
        assertThat(new picocli.CommandLine(new io.github.rsweet.esdm2opencqrs.Main())
                .execute("generate", "examples/todo", "--skip-lint", "--target", "opencqrs-eventsourcingdb", "--out", out.toString())).isZero();
        Path generated = out.resolve("opencqrs-esdb");
        Path reference = Path.of("reference/todo");
        Set<String> emitted = files(generated);
        assertThat(files(reference)).isEqualTo(emitted);
        for (String path : emitted) {
            assertThat(Files.readString(reference.resolve(path))).as(path).isEqualTo(Files.readString(generated.resolve(path)));
        }
    }

    private static Set<String> files(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            Set<String> paths = new TreeSet<>();
            walk.filter(Files::isRegularFile).map(path -> root.relativize(path).toString()).filter(path -> !path.startsWith("target/")).forEach(paths::add);
            return paths;
        }
    }
}
