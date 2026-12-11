package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.object;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.cli.GenerateCommand;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The generate command: what it refuses, what it says and what it writes. */
class GenerateTest {

    private static final List<String> TARGETS = List.of("opencqrs-eventsourcingdb", "opencqrs-postgres");
    private static final String MODEL = "model/courses.esdm.yaml";

    /** What a run of the command said and how it ended. */
    private record Run(int exit, List<String> lines) {

        /** The findings without white space before them. */
        List<String> findings() {
            return lines.stream().map(String::trim).filter(line -> line.startsWith("error ") || line.startsWith("warning ")).toList();
        }
    }

    private static Run generate(Path app, String target, String... more) {
        StringWriter said = new StringWriter();
        PrintWriter out = new PrintWriter(said, true);
        List<String> args = new ArrayList<>(List.of(app.toString(), "--target", target, "--skip-lint"));
        args.addAll(List.of(more));
        int exit = new picocli.CommandLine(new GenerateCommand()).setOut(out).setErr(out).execute(args.toArray(String[]::new));
        return new Run(exit, said.toString().lines().toList());
    }

    /** A text is replaced where it stands once; without one the file is new, and without both it goes. */
    private static void edit(Path app, String file, String from, String to) throws IOException {
        Path path = app.resolve(file);
        if (to == null) {
            Files.delete(path);
        } else if (from == null) {
            assertThat(path).doesNotExist();
            Files.writeString(path, to);
        } else {
            GeneratedApp.edit(path, from, to);
        }
    }

    private static void remove(Path folder) throws IOException {
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    private static Object judged(Vectors.Case one) throws IOException {
        Path app = GeneratedApp.copyOf((String) one.input().get("example"));
        try {
            for (Object each : (List<?>) one.input().get("edits")) {
                Map<String, Object> edit = object(each);
                edit(app, (String) edit.get("file"), (String) edit.get("from"), (String) edit.get("to"));
            }
            if (one.input().containsKey("options")) {
                Files.writeString(app.resolve("esdmgen.yaml"), Family.JSON.writeValueAsString(Map.of("options", one.input().get("options"))));
            }
            Run run = generate(app, TARGETS.getLast(), Boolean.TRUE.equals(one.input().get("strict")) ? new String[] {"--strict"} : new String[0]);
            boolean refused = one.expect().containsKey("error");
            boolean written = Files.exists(app.resolve("generated"));
            String head = refused ? "error " + one.expect().get("error") + ": " : "warning " + one.expect().get("warning") + ": ";
            List<?> names = one.expect().get("names") instanceof List<?> texts ? texts : List.of();
            boolean told = !refused && !one.expect().containsKey("warning")
                    || run.findings().stream().anyMatch(line -> line.startsWith(head) && names.stream().allMatch(name -> line.contains((String) name)));
            return run.exit() == (refused ? 1 : 0) && written == !refused && told
                    ? one.expect()
                    : Map.of("exit", run.exit(), "written", written, "lines", run.findings().isEmpty() ? unexpected(run.lines()) : run.findings());
        } finally {
            remove(app);
        }
    }

    private static List<String> unexpected(List<String> lines) {
        return lines.stream().filter(line -> line.contains("ERROR") || line.contains("Exception") || line.contains("Caused by")).limit(3).toList();
    }

    // blueprint-test: V.model-gates
    @Test
    void aBrokenModelIsRefusedByItsRule() {
        Vectors.check(Vectors.load("model-gates"), GenerateTest::judged);
    }

    // blueprint-test: R9-14.every-finding-is-printed
    @Test
    void everyFindingIsPrinted() throws IOException {
        Path app = GeneratedApp.copyOf("courses");
        edit(app, MODEL, "readModel: notices", "readModel: notes");
        edit(app, MODEL, "rule: seats >= 1", "rule: places >= 1");
        edit(app, MODEL, "rule: price > 0", "rule: price");
        edit(app, "model/course.statemachine.yaml", "minimum-changed, ", "");

        Run run = generate(app, TARGETS.getFirst());

        Pattern head = Pattern.compile("^(error|warning) (core|\\d{4} [EW]\\d+)(?=: )");
        assertThat(run.findings().stream().flatMap(line -> head.matcher(line).results().map(found -> found.group())).sorted())
                .containsExactly("error 0002 E2", "error 0002 E4", "error core", "warning 0001 W1");
        assertThat(run.exit()).isEqualTo(1);
        assertThat(app.resolve("generated")).doesNotExist();
    }

    /** A create has no state before it: a final one under admits is no mistake there, an undeclared one is. */
    @Test
    void aCreateMayStandUnderAdmits() throws IOException {
        for (var expected : Map.of("paid", List.of(), "nowhere", List.of("error 0001 E4")).entrySet()) {
            Path app = GeneratedApp.copyOf("library");
            edit(app, "model/fine.statemachine.yaml", "admits:\n", "admits:\n  - { command: charge-fine, from: [" + expected.getKey() + "] }\n");

            Run run = generate(app, TARGETS.getFirst());

            assertThat(run.findings().stream().filter(line -> line.startsWith("error ")).map(line -> line.split(":")[0])).isEqualTo(expected.getValue());
            assertThat(run.exit()).isEqualTo(expected.getValue().isEmpty() ? 0 : 1);
        }
    }

    // blueprint-test: R10-19.files-of-the-last-generation-go
    @Test
    void filesOfTheLastGenerationGo(@TempDir Path base) throws IOException {
        for (String target : TARGETS) {
            Path out = base.resolve(target);
            Path app = GeneratedApp.copyOf("courses");
            assertThat(generate(app, target, "--out", out.toString()).exit()).isZero();
            Path written = out.resolve(target.equals("opencqrs-postgres") ? target : "opencqrs-esdb");
            Path list = written.resolve(".generated-files");
            List<String> first = Files.readAllLines(list);
            List<String> gone = first.stream().filter(path -> path.contains("BillAndTell")).toList();
            assertThat(gone).isNotEmpty();

            Files.writeString(out.resolve("keep"), "mine");
            Files.writeString(written.resolve("src/mine.txt"), "mine");
            Files.writeString(list, String.join("\n", first) + "\n../keep\n");
            String model = Files.readString(app.resolve(MODEL));
            int policy = model.indexOf("kind: policy\nname: bill-and-tell");
            int start = model.lastIndexOf("---\n", policy);
            int end = model.indexOf("\n---\n", policy);
            assertThat(policy).isPositive();
            Files.writeString(app.resolve(MODEL), model.substring(0, start) + (end < 0 ? "" : model.substring(end + 1)));
            assertThat(generate(app, target, "--out", out.toString()).exit()).isZero();

            List<String> second = Files.readAllLines(list);
            assertThat(second).isEqualTo(first.stream().filter(path -> !gone.contains(path)).toList());
            assertThat(gone).allSatisfy(path -> assertThat(written.resolve(path)).doesNotExist());
            assertThat(second).allSatisfy(path -> assertThat(written.resolve(path)).exists());
            assertThat(out.resolve("keep")).exists();
            assertThat(written.resolve("src/mine.txt")).exists();
        }
    }
}
