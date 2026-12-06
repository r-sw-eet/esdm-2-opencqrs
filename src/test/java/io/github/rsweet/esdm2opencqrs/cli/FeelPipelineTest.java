package io.github.rsweet.esdm2opencqrs.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Blueprint FEEL pipeline (0002): every rule of the model is bound and type-checked before a file is written. */
class FeelPipelineTest {

    private record Run(int exit, String output, boolean wrote) {}

    private static Run generate(Path app, String... flags) throws IOException {
        Path out = app.resolve("out");
        PrintStream saved = System.out;
        PrintStream savedErr = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream both = new PrintStream(captured, true, StandardCharsets.UTF_8);
        int exit;
        System.setOut(both);
        System.setErr(both);
        try {
            String[] args = Stream.concat(Stream.of(app.toString(), "--target", "opencqrs-eventsourcingdb", "--out", out.toString()),
                    Stream.of(flags)).toArray(String[]::new);
            exit = new picocli.CommandLine(new GenerateCommand()).execute(args);
        } finally {
            System.setOut(saved);
            System.setErr(savedErr);
        }
        return new Run(exit, captured.toString(StandardCharsets.UTF_8), Files.exists(out));
    }

    private static Path copy(String example, Path into, String file, String from, String to) throws IOException {
        Path source = Path.of("examples", example, "model");
        Path model = into.resolve("model");
        Files.createDirectories(model);
        try (Stream<Path> files = Files.list(source)) {
            for (Path path : files.toList()) {
                Files.copy(path, model.resolve(path.getFileName()));
            }
        }
        Path changed = model.resolve(file);
        String text = Files.readString(changed);
        assertThat(text).contains(from);
        Files.writeString(changed, text.replace(from, to));
        return into;
    }

    /** Catches a boundary invariant naming nothing the boundary has: the app compiled a rule that can never hold. */
    @Test
    void anInvariantNamingAMissingRootAbortsGeneration(@TempDir Path dir) throws IOException {
        Run run = generate(copy("library", dir, "circulation.esdm.yaml",
                "rule: count(events[type = \"loan-renewed\"]) <= 2", "rule: count(event[type = \"loan-renewed\"]) <= limit"));

        assertThat(run.exit()).as(run.output()).isEqualTo(1);
        assertThat(run.wrote()).isFalse();
        assertThat(run.output()).contains("FEEL validation").contains("two-renewals").contains("limit");
    }

    /** Catches an endsWhen reading a state property the process manager does not hold. */
    @Test
    void anEndsWhenNamingAMissingStatePropertyAbortsGeneration(@TempDir Path dir) throws IOException {
        Run run = generate(copy("trials", dir, "trials.esdm.yaml",
                "condition: state.outcome != null", "condition: state.verdict != null"));

        assertThat(run.exit()).as(run.output()).isEqualTo(1);
        assertThat(run.wrote()).isFalse();
        assertThat(run.output()).contains("FEEL validation").contains("decided").contains("verdict");
    }

    /** Catches a type mismatch in a rule (text compared with a number) left to fail at run time. */
    @Test
    void anEndsWhenComparingTextWithANumberAbortsGeneration(@TempDir Path dir) throws IOException {
        Run run = generate(copy("trials", dir, "trials.esdm.yaml",
                "condition: state.paid = false", "condition: state.paid + 1 > 2"));

        assertThat(run.exit()).as(run.output()).isEqualTo(1);
        assertThat(run.wrote()).isFalse();
        assertThat(run.output()).contains("FEEL validation").contains("free-trial");
    }

    /** Catches an emit value whose else branch reads a missing state property: the if/then/else of an emit is a site of its own. */
    @Test
    void anEmitValueWhoseElseBranchReadsAMissingPropertyAbortsGeneration(@TempDir Path dir) throws IOException {
        Run run = generate(copy("trials", dir, "trials.esdm.yaml",
                "emit: { \"move-to-free-plan\": { id: state.id } }",
                "emit: { \"move-to-free-plan\": { id: if state.paid then state.id else state.owner } }"));

        assertThat(run.exit()).as(run.output()).isEqualTo(1);
        assertThat(run.wrote()).isFalse();
        assertThat(run.output()).contains("FEEL validation").contains("timer trial-end").contains("owner");
    }

    /** Catches a timer that reads a state property which is not a date-time string. */
    @Test
    void aTimerAtReadingANonDateTimePropertyAbortsGeneration(@TempDir Path dir) throws IOException {
        Run run = generate(copy("trials", dir, "trials.esdm.yaml",
                "after: { value: 3, unit: seconds }", "at: outcome"));

        assertThat(run.exit()).as(run.output()).isEqualTo(1);
        assertThat(run.output()).contains("timer trial-end reads \"outcome\", not a date-time string");
    }

    /** The examples pass the gate unchanged. */
    @Test
    void theExampleRulesPassTheGate(@TempDir Path dir) throws IOException {
        Run run = generate(copy("trials", dir, "trials.esdm.yaml", "condition: state.paid = false", "condition: state.paid = false"));

        assertThat(run.exit()).as(run.output()).isZero();
    }

    @Test
    void generateAbortsWhenEndsWhenArithmeticHitsABooleanStateField(@TempDir Path dir) throws IOException {
        Run run = generate(copy("library", dir, "circulation.esdm.yaml",
                "condition: state.returned = true", "condition: state.returned + 1 > 0"));

        assertThat(run.exit()).as(run.output()).isEqualTo(1);
        assertThat(run.output()).contains("boolean");
    }

    // A key's type comes from the consulted event field it is compared with and the commands the boundary guards,
    // never from a command whose aggregate shares the boundary's name: a boundary is named for itself.
    @Test
    void generateAbortsWhenABoundaryInvariantDoesArithmeticOnAStringKey(@TempDir Path dir) throws IOException {
        Run run = generate(copy("library", dir, "circulation.esdm.yaml",
                "rule: count(events[type = \"loan-renewed\"]) <= 2", "rule: count(events[type = \"loan-renewed\"]) + loan <= 2"));

        assertThat(run.exit()).as(run.output()).isEqualTo(1);
        assertThat(run.output()).contains("arithmetic on the string field \"loan\"");
    }

    @Test
    void generateAbortsWhenAProcessManagerReactionDoesArithmeticOnAStringEventField(@TempDir Path dir) throws IOException {
        Run run = generate(copy("library", dir, "circulation.esdm.yaml",
                "rule: \"{ set: { reminder: event.remindAt, deadline: event.dueAt } }\"",
                "rule: \"{ set: { reminder: event.remindAt + 1, deadline: event.dueAt } }\""));

        assertThat(run.exit()).as(run.output()).isEqualTo(1);
        assertThat(run.output()).contains("arithmetic on the string field \"event.remindAt\"");
    }

    @Test
    void generateAbortsWhenAPolicyMappingDoesArithmeticOnAStringEventField(@TempDir Path dir) throws IOException {
        Run run = generate(copy("library", dir, "members.esdm.yaml",
                "'{ id: readerId, reason: \"unpaid fee\" }'", "'{ id: readerId, reason: readerId + 1 }'"));

        assertThat(run.exit()).as(run.output()).isEqualTo(1);
        assertThat(run.output()).contains("arithmetic on the string field \"readerId\"");
    }

    @Test
    void aBoundaryCriteriaThatIsNoEqualityAbortsGeneration(@TempDir Path dir) throws IOException {
        Run run = generate(copy("library", dir, "circulation.esdm.yaml", "criteria: event.id = loan", "criteria: event.id > loan"));

        assertThat(run.exit()).as(run.output()).isEqualTo(1);
        assertThat(run.wrote()).isFalse();
        assertThat(run.output()).contains("E1: boundary \"at-most-two-renewals\": criteria of \"loan-renewed\": only \"=\" comparisons are allowed");
    }

    // --skip-lint skips only the external esdm lint; the generator's own gates always run.
    @Test
    void generateWithSkipLintStillRunsTheOwnGates(@TempDir Path dir) throws IOException {
        String[][] broken = {
            {"circulation.esdm.yaml", "condition: state.returned = true", "condition: state.returned + 1 > 0"},
            {"circulation.esdm.yaml", "rule: count(events[type = \"loan-renewed\"]) <= 2",
                "rule: count(events[type = \"loan-renewed\"]) + loan <= 2"},
            {"members.esdm.yaml", "'{ id: readerId, reason: \"unpaid fee\" }'", "'{ id: readerId, reason: readerId + 1 }'"},
        };
        for (int i = 0; i < broken.length; i++) {
            Path app = Files.createDirectories(dir.resolve("app" + i));
            Run run = generate(copy("library", app, broken[i][0], broken[i][1], broken[i][2]), "--skip-lint");

            assertThat(run.exit()).as("--skip-lint let \"" + broken[i][2] + "\" through:\n" + run.output()).isEqualTo(1);
            assertThat(run.output()).as("the external lint must be skipped").doesNotContain("Linting model");
        }
    }
}
