package io.github.rsweet.esdm2opencqrs.cli;

import io.github.rsweet.esdm2opencqrs.adapter.Adapter;
import io.github.rsweet.esdm2opencqrs.adapter.AdapterRegistry;
import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.lint.EsdmLinter;
import io.github.rsweet.esdm2opencqrs.lint.LintFinding;
import io.github.rsweet.esdm2opencqrs.lint.LintResult;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import io.github.rsweet.esdm2opencqrs.model.Raw;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import io.github.rsweet.esdm2opencqrs.plan.Gates;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import picocli.CommandLine;

/**
 * {@code generate <app-dir>} - read the app's {@code esdmgen.yaml}, parse its ESDM model and emit a
 * project with the chosen target adapter.
 */
@CommandLine.Command(name = "generate", description = "Generate an application from an ESDM model.")
public final class GenerateCommand implements Callable<Integer> {

    @CommandLine.Parameters(index = "0", arity = "0..1", description = "The app directory holding esdmgen.yaml.")
    private String appDirectory = ".";

    @CommandLine.Option(names = {"-t", "--target"}, description = "Target adapter id.")
    private String target;

    @CommandLine.Option(names = {"-m", "--model"}, description = "Model directory, relative to the app directory.")
    private String modelOption;

    @CommandLine.Option(names = {"-o", "--out"}, description = "Output directory, relative to the app directory.")
    private String outOption;

    @CommandLine.Option(names = {"-w", "--wiring"}, description = "Wiring directory of the external systems, relative to the app directory.")
    private String wiringOption;

    @CommandLine.Option(names = "--skip-lint", description = "Skip the external esdm lint; the generator's own gates always run.")
    private boolean skipLint;

    @CommandLine.Option(names = "--strict", description = "Treat lint warnings as errors.")
    private boolean strict;

    @CommandLine.Spec
    private CommandLine.Model.CommandSpec spec;

    private java.io.PrintWriter out() {
        return spec.commandLine().getOut();
    }

    private java.io.PrintWriter err() {
        return spec.commandLine().getErr();
    }

    @Override
    public Integer call() throws Exception {
        Path appDir = Paths.get(appDirectory).normalize();
        Findings findings = new Findings();
        Map<String, Object> config = Config.read(appDir.resolve("esdmgen.yaml"), findings);
        boolean strictLint = strict || Raw.bool(Raw.record(config.get("lint")).getOrDefault("strict", false));
        if (!report(findings, strictLint)) {
            error("The configuration breaks a rule - aborting before generation.");
            return 1;
        }

        String targetName = target != null ? target : Raw.string(config.get("target"), "");
        Path modelDir = appDir.resolve(modelOption != null ? modelOption : Raw.string(config.get("model"), "model"));
        Path outDir = appDir.resolve(outOption != null ? outOption : Raw.string(config.get("out"), "generated"));
        String wiringDir = wiringOption != null ? wiringOption : Raw.stringOrNull(config.get("wiring"));
        Map<String, Object> options = Raw.record(config.get("options"));

        if (targetName.isEmpty()) {
            error("No target adapter given (set `target:` in esdmgen.yaml or pass --target).");
            return 1;
        }
        if (!skipLint && !lint(modelDir, strictLint)) {
            return 1;
        }

        out().println("\nGenerating \"" + targetName + "\" from " + modelDir + "\n");

        Model model;
        Wiring wiring;
        try {
            model = ModelFactory.create(DocumentLoader.loadDirectory(modelDir), options);
            wiring = Wiring.load(Wiring.folder(modelDir, wiringDir == null ? null : appDir.resolve(wiringDir)));
        } catch (RuntimeException unreadable) {
            report(Findings.errors(List.of("core: " + unreadable.getMessage())), strictLint);
            error("The model cannot be read - aborting before generation.");
            return 1;
        }
        if (!report(Gates.findings(model, wiring), strictLint)) {
            error("The model breaks a rule - aborting before generation.");
            return 1;
        }

        Adapter adapter;
        try {
            adapter = AdapterRegistry.withDefaults().get(targetName);
        } catch (IllegalArgumentException e) {
            error(e.getMessage());
            return 1;
        }

        // Each stack writes into its own subdir so multiple targets never collide.
        Path targetDir = outDir.resolve(adapter.slug());

        // Embed the app's BPMN (if any) so a console Author tab can load it.
        options.put("bpmnSource", readBpmnSource(appDir));
        options.put("wiring", wiring);

        GeneratedProject project = adapter.generate(model, options);
        project.writeTo(targetDir);

        project.files().keySet().forEach(path -> out().println(" * " + path));
        out().println("\n[OK] Wrote " + project.files().size() + " files to " + targetDir);

        return 0;
    }

    /** Prints every finding as {@code error <code>: ...} or {@code warning <code>: ...}; strict makes a warning an error. */
    private boolean report(Findings findings, boolean strict) {
        findings.warnings().forEach(warning -> out().println((strict ? "  error " : "  warning ") + warning));
        findings.errors().forEach(error -> out().println("  error " + error));
        return findings.errors().isEmpty() && (!strict || findings.warnings().isEmpty());
    }

    /** The first BPMN file under the app's {@code authoring/} directory, if present. */
    private static String readBpmnSource(Path appDir) {
        Path authoring = appDir.resolve("authoring");
        if (!Files.isDirectory(authoring)) {
            return "";
        }
        try (Stream<Path> files = Files.list(authoring)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".bpmn"))
                    .min(Comparator.comparing(Path::toString))
                    .map(path -> {
                        try {
                            return Files.readString(path, StandardCharsets.UTF_8);
                        } catch (IOException e) {
                            return "";
                        }
                    })
                    .orElse("");
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * Run {@code esdm lint} as a gate before generation. An invalid model never reaches the adapter -
     * garbage in would only mean garbage out.
     */
    private boolean lint(Path modelDir, boolean strict) {
        EsdmLinter linter = new EsdmLinter();
        if (!linter.isAvailable()) {
            error("Cannot validate the model: " + linter.binaryHint());
            return false;
        }

        out().println("\nLinting model in " + modelDir + "\n");

        LintResult result;
        try {
            result = linter.lint(modelDir);
        } catch (IOException | InterruptedException | RuntimeException e) {
            error(e.getMessage());
            return false;
        }

        for (LintFinding finding : result.findings()) {
            String location = finding.locationLabel().isEmpty() ? "" : " (" + finding.locationLabel() + ")";
            out().println("  " + (finding.isError() ? "error" : "warning") + " " + finding.message() + location
                    + " [" + finding.ruleId() + "]");
        }

        if (result.hasErrors()) {
            error("Model is not valid ESDM - aborting before generation.");
            return false;
        }
        if (strict && !result.warnings().isEmpty()) {
            error("Lint warnings present and --strict is set - aborting.");
            return false;
        }
        if (result.isClean()) {
            out().println("Model passes esdm lint cleanly.");
        }

        return true;
    }

    private void error(String message) {
        err().println("\n[ERROR] " + message);
    }
}
