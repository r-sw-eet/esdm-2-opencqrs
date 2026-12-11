package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import io.github.rsweet.esdm2opencqrs.model.Yamls;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The generator as a program: its commands, its refusals and the files around the code. */
class GeneratorTest {

    record Ran(int exit, String output, Map<String, String> files) {}

    private static String target(boolean postgres) {
        return postgres ? "opencqrs-postgres" : "opencqrs-eventsourcingdb";
    }

    private static Ran run(Path out, List<String> command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new Ran(process.waitFor(), output, out == null ? Map.of() : files(out));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Every file with a digest of its bytes. */
    private static Map<String, String> files(Path folder) throws IOException {
        Map<String, String> files = new TreeMap<>();
        if (Files.exists(folder)) {
            try (Stream<Path> found = Files.walk(folder)) {
                for (Path file : found.filter(Files::isRegularFile).toList()) {
                    try {
                        files.put(folder.relativize(file).toString(),
                                HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
                    } catch (java.security.NoSuchAlgorithmException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        }
        return files;
    }

    private static List<String> generator(String... arguments) {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"),
                "io.github.rsweet.esdm2opencqrs.Main"));
        command.addAll(Arrays.asList(arguments));
        return command;
    }

    /** One run of {@code generate} in a process of its own. */
    static Ran generate(Path app, boolean postgres, String... more) {
        try {
            Path out = Files.createTempDirectory("opencqrs-out-");
            Files.delete(out);
            List<String> arguments = new ArrayList<>(List.of("generate", app.toString(), "--target", target(postgres), "--out", out.toString()));
            arguments.addAll(List.of(more));
            try {
                return run(out, generator(arguments.toArray(String[]::new)));
            } finally {
                if (Files.exists(out)) {
                    try (Stream<Path> files = Files.walk(out)) {
                        files.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<Path> examples() {
        try (Stream<Path> found = Files.list(Path.of("examples"))) {
            List<Path> examples = found.filter(folder -> Files.isDirectory(folder.resolve("model"))).sorted().toList();
            assertThat(examples).hasSizeGreaterThan(8);
            return examples;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // blueprint-test: P1001-5.generation-is-deterministic
    @Test
    void generationIsDeterministic() {
        for (Path example : examples()) {
            for (boolean postgres : VectorsTest.TARGETS) {
                Ran first = generate(example, postgres, "--skip-lint");
                assertThat(first.exit()).as(first.output()).isZero();
                assertThat(first.files().keySet()).as(example.toString()).anyMatch(name -> name.endsWith("modules.json"));
                assertThat(generate(example, postgres, "--skip-lint").files()).as(example.toString()).isEqualTo(first.files());
            }
        }
    }

    // blueprint-test: P1001-5.modules-json-passes-the-check
    @Test
    void modulesJsonPassesTheCheck() throws IOException {
        for (Path example : examples()) {
            for (boolean postgres : VectorsTest.TARGETS) {
                Path folder = Files.createTempDirectory("opencqrs-modules-");
                OpenCqrsAdapter adapter = postgres ? new OpenCqrsPostgresAdapter() : new OpenCqrsAdapter();
                for (Map.Entry<String, String> file : Generated.generate(adapter, example.getFileName().toString()).entrySet()) {
                    Files.createDirectories(folder.resolve(file.getKey()).getParent());
                    Files.writeString(folder.resolve(file.getKey()), file.getValue());
                }
                Ran ran = run(null, List.of("python3", Family.HOME.resolve("conformance/modules.py").toString(), "check", folder.toString(), "--mode", "enforce",
                        "--model", example.resolve("model").toAbsolutePath().toString()));
                try (Stream<Path> files = Files.walk(folder)) {
                    files.sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
                }
                assertThat(ran.exit()).as(example + " " + target(postgres) + "\n" + ran.output()).isZero();
            }
        }
    }

    // blueprint-test: R6-5.modules-json-names-versions
    @Test
    void modulesJsonNamesVersions() throws IOException {
        Matcher manifest = Pattern.compile("(?m)^version = \"(\\d+\\.\\d+)\\.\\d+\"$").matcher(Files.readString(Path.of("build.gradle.kts")));
        assertThat(manifest.find()).isTrue();
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            Map<String, Object> modules = Vectors.object(Family.JSON.readValue(Generated.generate(adapter, "todo").get("modules.json"), Object.class));
            assertThat("version = \"" + modules.get("generatorVersion") + "\"").isEqualTo(manifest.group());
            assertThat(modules.get("blueprint").toString()).matches(Pattern.quote(manifest.group(1)) + "\\.\\d+");
        }
    }

    // blueprint-test: P1001-5.model-scenarios-hold
    @Test
    void modelScenariosHold() throws IOException {
        for (boolean postgres : VectorsTest.TARGETS) {
            for (String example : List.of("orders", "todo", "manufacturing")) {
                List<String> scenarios = new ArrayList<>();
                for (Map<String, Object> document : DocumentLoader.loadDirectory(Path.of("examples", example, "model"))) {
                    if ("feature".equals(document.get("kind"))) {
                        ((List<?>) document.get("scenarios")).forEach(scenario -> scenarios.add(Naming.memberName(String.valueOf(Vectors.object(scenario).get("name")))));
                    }
                }
                GeneratedApp.Tested tested = GeneratedApp.of(example, postgres).tests();
                assertThat(tested.failed()).as(tested.output()).isEmpty();
                assertThat(tested.passed()).as(tested.output()).isNotEmpty().containsExactlyInAnyOrderElementsOf(scenarios);
            }
        }
    }

    private static Path edited(String example, String file, String from, String to) {
        Path folder = GeneratedApp.copyOf(example);
        try {
            GeneratedApp.edit(folder.resolve(file), from, to);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return folder;
    }

    // blueprint-test: S3-generator.external-lint-refusal-writes-nothing
    @Test
    void externalLintRefusalWritesNothing() {
        Path app = edited("todo", "model/todo.esdm.yaml", "kind: bounded-context", "kind: bounded-contexts");
        for (boolean postgres : VectorsTest.TARGETS) {
            Ran ran = generate(app, postgres);
            assertThat(ran.exit()).as(ran.output()).isEqualTo(1);
            assertThat(ran.output()).contains("value must be one of").contains("todo.esdm.yaml");
            assertThat(ran.files()).isEmpty();
        }
    }

    // blueprint-test: R7-1.unknown-lifecycle-is-refused
    @Test
    void unknownLifecycleIsRefused() {
        Path app = edited("todo", "model/todo.esdm.yaml", "name: add-task\n", "name: add-task\nmetadata:\n  annotations:\n    esdm-extensions.io/lifecycle: explode\n");
        for (boolean postgres : VectorsTest.TARGETS) {
            Ran ran = generate(app, postgres, "--skip-lint");
            assertThat(ran.exit()).as(ran.output()).isEqualTo(1);
            assertThat(ran.output()).contains("explode").containsPattern("add-task|todo\\.esdm\\.yaml");
            assertThat(ran.files()).isEmpty();
        }
    }

    @SafeVarargs
    private static Map<String, String> lifecycles(Map<String, Object>... documents) {
        Aggregate aggregate = ModelFactory.create(DocumentLoader.loadDirectory(Models.folder(documents).resolve("model"))).boundedContexts().getFirst().aggregates().getFirst();
        Map<String, String> out = new TreeMap<>();
        aggregate.commands().forEach(command -> out.put(command.name(), command.lifecycle().name().toLowerCase(java.util.Locale.ROOT)));
        aggregate.events().forEach(event -> out.put(event.name(), event.lifecycle().name().toLowerCase(java.util.Locale.ROOT)));
        return out;
    }

    // blueprint-test: R7-1.event-has-the-lifecycle-of-its-command
    @Test
    void eventHasTheLifecycleOfItsCommand() {
        Map<String, String> want = new TreeMap<>(Map.of("add-task", "create", "rename-task", "mutate", "delete-task", "delete", "task-added", "create", "task-renamed", "mutate",
                "task-deleted", "delete"));
        for (Map<String, String> annotated : List.of(Map.<String, String>of(), Map.of("lifecycle", "delete"))) {
            if (!annotated.isEmpty()) {
                want.put("task-renamed", "delete");
            }
            assertThat(lifecycles(Models.aggregate("task", Map.of()), Models.event("task", "task-added", Map.of()), Models.event("task", "task-renamed", Map.of(), annotated),
                    Models.event("task", "task-deleted", Map.of()), Models.command("task", "add-task", "task-added", Map.of()),
                    Models.command("task", "rename-task", "task-renamed", Map.of()), Models.command("task", "delete-task", "task-deleted", Map.of()))).isEqualTo(want);
        }
    }

    // blueprint-test: R7-13.targets-json-has-three-keys
    @Test
    void targetsJsonHasThreeKeys() {
        Ran ran = run(null, generator("targets", "--json"));
        assertThat(ran.exit()).isZero();
        List<?> targets = (List<?>) Family.JSON.readValue(ran.output(), Object.class);
        assertThat(targets.stream().map(each -> Vectors.object(each).get("name"))).containsExactlyInAnyOrder("opencqrs-eventsourcingdb", "opencqrs-postgres");
        for (Object each : targets) {
            Map<String, Object> target = Vectors.object(each);
            assertThat(target).containsOnlyKeys("name", "description", "slug");
            assertThat(target.values()).allSatisfy(value -> assertThat(value).asString().isNotBlank());
            assertThat(generate(Path.of("examples/todo"), target.get("name").equals("opencqrs-postgres"), "--skip-lint").exit()).isZero();
        }
    }

    // blueprint-test: R7-19.slug-names-the-store
    @Test
    void slugNamesTheStore(@TempDir Path base) throws IOException {
        Ran ran = run(null, generator("targets", "--json"));
        assertThat(ran.exit()).isZero();
        Map<String, String> shortNames = Map.of("eventsourcingdb", "esdb", "postgresql", "postgres");
        List<String> slugs = new ArrayList<>();
        for (Object each : (List<?>) Family.JSON.readValue(ran.output(), Object.class)) {
            Map<String, Object> target = Vectors.object(each);
            String slug = String.valueOf(target.get("slug"));
            Path out = base.resolve(slug);
            assertThat(run(out, generator("generate", "examples/todo", "--skip-lint", "--target", slug, "--out", out.toString())).exit()).isZero();
            try (Stream<Path> written = Files.list(out)) {
                assertThat(written.map(folder -> folder.getFileName().toString())).containsExactly(slug);
            }
            Map<String, Object> modules = Vectors.object(Family.JSON.readValue(Files.readString(out.resolve(slug).resolve("modules.json")), Object.class));
            assertThat(slug).isEqualTo("opencqrs-" + shortNames.get(String.valueOf(modules.get("eventStore"))));
            slugs.add(slug);
        }
        assertThat(slugs).containsExactlyInAnyOrder("opencqrs-esdb", "opencqrs-postgres").doesNotHaveDuplicates();
    }

    // ---- the compose file -----------------------------------------------------------------------------------

    private static Map<String, Object> compose(boolean postgres) {
        return Yamls.newYaml().load(Generated.library(postgres ? new OpenCqrsPostgresAdapter() : new OpenCqrsAdapter()).get("compose.yaml"));
    }

    private static Map<String, Map<String, Object>> stores(Map<String, Object> compose) {
        Map<String, Map<String, Object>> stores = new TreeMap<>();
        Vectors.object(compose.get("services")).forEach((name, service) -> {
            if (!Vectors.object(service).containsKey("build")) {
                stores.put(name, Vectors.object(service));
            }
        });
        assertThat(stores).hasSize(2);
        return stores;
    }

    private static List<String> check(Map<String, Object> service) {
        return ((List<?>) Vectors.object(service.get("healthcheck")).get("test")).stream().map(String::valueOf).toList();
    }

    // blueprint-test: R7-12.app-starts-after-healthy-stores
    @Test
    void appStartsAfterHealthyStores() {
        for (boolean postgres : VectorsTest.TARGETS) {
            Map<String, Object> compose = compose(postgres);
            stores(compose).forEach((name, store) -> assertThat(check(store)).as(name).isNotEmpty());
            for (String role : List.of("api", "worker")) {
                Map<String, Object> after = Vectors.object(Vectors.object(Vectors.object(compose.get("services")).get(role)).get("depends_on"));
                stores(compose).keySet().forEach(name -> assertThat(Vectors.object(after.get(name))).as(role + " after " + name).containsEntry("condition", "service_healthy"));
            }
        }
    }

    // blueprint-test: R7-12.postgresql-is-healthy-on-tcp
    @Test
    void postgresqlIsHealthyOnTcp() {
        Map<String, Object> store = stores(compose(true)).values().stream().filter(each -> String.valueOf(each.get("image")).startsWith("postgres")).findFirst().orElseThrow();
        assertThat(String.join(" ", check(store))).contains("pg_isready").contains("-h 127.0.0.1");
    }

    // blueprint-test: R7-12.store-data-is-on-named-volumes
    @Test
    void storeDataIsOnNamedVolumes() {
        Map<String, String> folders = Map.of("postgres", "/var/lib/postgresql/data", "mongo", "/data/db", "thenativeweb/eventsourcingdb", "/var/lib/esdb");
        for (boolean postgres : VectorsTest.TARGETS) {
            Map<String, Object> compose = compose(postgres);
            stores(compose).forEach((name, store) -> {
                String folder = folders.get(String.valueOf(store.get("image")).split(":")[0]);
                String[] mount = String.valueOf(((List<?>) store.get("volumes")).getFirst()).split(":");
                assertThat(Vectors.object(compose.get("volumes"))).as(name).containsKey(mount[0]);
                if (String.valueOf(store.get("image")).contains("eventsourcingdb")) {
                    assertThat(String.valueOf(store.get("command"))).contains("--data-directory=" + mount[1]).doesNotContain("temporary");
                } else {
                    assertThat(mount[1]).as(name).isEqualTo(folder);
                }
            });
        }
    }
}
