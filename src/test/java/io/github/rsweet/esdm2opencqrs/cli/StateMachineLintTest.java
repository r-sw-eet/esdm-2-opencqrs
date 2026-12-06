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

/** Blueprint 0001 lint rules as a generator gate, run on the resolved model with the core lint on (no --skip-lint). */
class StateMachineLintTest {

    private record Run(int exit, String output, boolean wrote) {}

    private static Run generate(Path app, String... extra) throws IOException {
        Path out = app.resolve("out");
        PrintStream saved = System.out;
        PrintStream savedErr = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        PrintStream both = new PrintStream(captured, true, StandardCharsets.UTF_8);
        String[] args = Stream.concat(Stream.of(app.toString(), "--target", "opencqrs-eventsourcingdb", "--out", out.toString()),
                Stream.of(extra)).toArray(String[]::new);
        int exit;
        System.setOut(both);
        System.setErr(both);
        try {
            exit = new picocli.CommandLine(new GenerateCommand()).execute(args);
        } finally {
            System.setOut(saved);
            System.setErr(savedErr);
        }
        return new Run(exit, captured.toString(StandardCharsets.UTF_8), Files.exists(out));
    }

    private static Path trials(Path into, String from, String to) throws IOException {
        Path model = into.resolve("model");
        Files.createDirectories(model);
        try (Stream<Path> files = Files.list(Path.of("examples", "trials", "model"))) {
            for (Path path : files.toList()) {
                Files.copy(path, model.resolve(path.getFileName()));
            }
        }
        Path machine = model.resolve("account.statemachine.yaml");
        String text = Files.readString(machine);
        assertThat(text).contains(from);
        Files.writeString(machine, text.replace(from, to));
        return into;
    }

    private static String machine() throws IOException {
        return Files.readString(Path.of("examples", "trials", "model", "account.statemachine.yaml"));
    }

    private static void refused(Run run, String message) {
        assertThat(run.exit()).as(run.output()).isEqualTo(1);
        assertThat(run.wrote()).isFalse();
        assertThat(run.output()).contains("Aggregate state machine validation").contains(message);
    }

    /** Catches a state no transition reaches: its admits can never fire. */
    @Test
    void anUnreachableStateAbortsGeneration(@TempDir Path dir) throws IOException {
        String states = "states:\n";
        assertThat(machine()).contains(states);
        Run run = generate(trials(dir, states, states + "  - name: limbo\n"));

        refused(run, "state \"limbo\" is unreachable from \"trial\"");
    }

    /** Catches an initial state the machine never declares. */
    @Test
    void anUndeclaredInitialStateAbortsGeneration(@TempDir Path dir) throws IOException {
        refused(generate(trials(dir, "initial: trial", "initial: pending")), "initial state \"pending\" is not declared");
    }

    /** Catches a transition on an event the aggregate does not emit. */
    @Test
    void aTransitionOnAnUnknownEventAbortsGeneration(@TempDir Path dir) throws IOException {
        refused(generate(trials(dir, "on: subscribed", "on: upgraded")),
                "transition \"on: upgraded\" names an event the aggregate does not emit");
    }

    /** The example machine passes the gate. */
    @Test
    void theExampleMachinePassesTheGate(@TempDir Path dir) throws IOException {
        assertThat(generate(trials(dir, "initial: trial", "initial: trial")).exit()).isZero();
    }
}
