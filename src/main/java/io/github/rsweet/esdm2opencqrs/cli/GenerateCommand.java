package io.github.rsweet.esdm2opencqrs.cli;

import io.github.rsweet.esdm2opencqrs.adapter.Adapter;
import io.github.rsweet.esdm2opencqrs.adapter.AdapterRegistry;
import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelException;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.feel.Mapping;
import io.github.rsweet.esdm2opencqrs.lint.BoundaryRules;
import io.github.rsweet.esdm2opencqrs.lint.EsdmLinter;
import io.github.rsweet.esdm2opencqrs.lint.LintFinding;
import io.github.rsweet.esdm2opencqrs.lint.LintResult;
import io.github.rsweet.esdm2opencqrs.lint.StateMachineRules;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Boundary;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Feature;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import io.github.rsweet.esdm2opencqrs.model.Policy;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager;
import io.github.rsweet.esdm2opencqrs.model.Query;
import io.github.rsweet.esdm2opencqrs.model.Raw;
import io.github.rsweet.esdm2opencqrs.model.StateMachine;
import io.github.rsweet.esdm2opencqrs.model.Yamls;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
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

    @CommandLine.Option(names = "--skip-lint", description = "Skip the external esdm lint; the generator's own gates always run.")
    private boolean skipLint;

    @CommandLine.Option(names = "--strict", description = "Treat lint warnings as errors.")
    private boolean strict;

    @Override
    public Integer call() throws Exception {
        Path appDir = Paths.get(appDirectory).normalize();
        Map<String, Object> config = readConfig(appDir.resolve("esdmgen.yaml"));

        String targetName = target != null ? target : Raw.string(config.get("target"), "");
        Path modelDir = appDir.resolve(modelOption != null ? modelOption : Raw.string(config.get("model"), "model"));
        Path outDir = appDir.resolve(outOption != null ? outOption : Raw.string(config.get("out"), "generated"));
        Map<String, Object> options = Raw.record(config.get("options"));

        if (targetName.isEmpty()) {
            error("No target adapter given (set `target:` in esdmgen.yaml or pass --target).");
            return 1;
        }

        boolean strictLint = strict || Raw.bool(Raw.record(config.get("lint")).getOrDefault("strict", false));
        if (!skipLint && !lint(modelDir, strictLint)) {
            return 1;
        }

        System.out.println("\nGenerating \"" + targetName + "\" from " + modelDir + "\n");

        Model model = ModelFactory.create(DocumentLoader.loadDirectory(modelDir));

        if (!validateStateMachines(model, strictLint)) {
            return 1;
        }
        if (!validateBoundaries(model, strictLint)) {
            return 1;
        }
        if (!validateModelFeel(model)) {
            return 1;
        }
        if (!validateFeatureScenarios(model)) {
            return 1;
        }
        if (!validateReactionMappings(model)) {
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
        Path wiringDir = Files.isDirectory(appDir.resolve("external-systems"))
                ? appDir.resolve("external-systems")
                : modelDir.toAbsolutePath().getParent().resolve("external-systems");
        options.put("wiring", io.github.rsweet.esdm2opencqrs.model.Wiring.load(wiringDir));

        GeneratedProject project = adapter.generate(model, options);
        project.writeTo(targetDir);

        project.files().keySet().forEach(path -> System.out.println(" * " + path));
        System.out.println("\n[OK] Wrote " + project.files().size() + " files to " + targetDir);

        return 0;
    }

    private static Map<String, Object> readConfig(Path configPath) {
        if (!Files.isRegularFile(configPath)) {
            return new LinkedHashMap<>();
        }
        try (Reader reader = Files.newBufferedReader(configPath, StandardCharsets.UTF_8)) {
            return Raw.record(Yamls.newYaml().load(reader));
        } catch (IOException e) {
            return new LinkedHashMap<>();
        }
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
    private static boolean lint(Path modelDir, boolean strict) {
        EsdmLinter linter = new EsdmLinter();
        if (!linter.isAvailable()) {
            error("Cannot validate the model: " + linter.binaryHint());
            return false;
        }

        System.out.println("\nLinting model in " + modelDir + "\n");

        LintResult result;
        try {
            result = linter.lint(modelDir);
        } catch (IOException | InterruptedException | RuntimeException e) {
            error(e.getMessage());
            return false;
        }

        for (LintFinding finding : result.findings()) {
            String location = finding.locationLabel().isEmpty() ? "" : " (" + finding.locationLabel() + ")";
            System.out.println("  " + (finding.isError() ? "error" : "warning") + " " + finding.message() + location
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
            System.out.println("Model passes esdm lint cleanly.");
        }

        return true;
    }

    /**
     * Model-aware FEEL gate (proposal 0002): parse every state-machine guard expression and bind its
     * identifiers to real aggregate fields. Complements the structural {@code esdm lint}.
     */
    /** The 0001 rules on the resolved model; strict turns their warnings into errors. */
    private static boolean validateStateMachines(Model model, boolean strict) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        for (Aggregate aggregate : model.aggregates()) {
            if (aggregate.stateMachine() == null) {
                continue;
            }
            for (String finding : StateMachineRules.findings(aggregate, aggregate.stateMachine())) {
                if (finding.startsWith("0001 warning ")) {
                    warnings.add(finding.substring("0001 warning ".length()));
                } else {
                    errors.add(finding.substring("0001 error ".length()));
                }
            }
        }
        for (String warning : warnings) {
            if (strict) {
                errors.add(warning);
            } else {
                System.out.println("  warning " + warning);
            }
        }
        if (errors.isEmpty()) {
            return true;
        }
        System.out.println("\nAggregate state machine validation\n");
        errors.forEach(e -> System.out.println("  error " + e));
        error("Aggregate state machines are invalid - aborting before generation.");
        return false;
    }

    /** The 0007 rules of every FEEL boundary; strict turns their warnings into errors. */
    private static boolean validateBoundaries(Model model, boolean strict) {
        List<String> errors = new ArrayList<>();
        for (Boundary boundary : model.boundaries()) {
            for (String finding : BoundaryRules.findings(model, boundary)) {
                if (finding.startsWith("0007 warning ") && !strict) {
                    System.out.println("  warning " + finding.substring("0007 warning ".length()));
                } else {
                    errors.add(finding.substring(finding.indexOf(' ', "0007 ".length()) + 1));
                }
            }
        }
        if (errors.isEmpty()) {
            return true;
        }
        System.out.println("\nConsistency boundary validation\n");
        errors.forEach(e -> System.out.println("  error " + e));
        error("Consistency boundaries are invalid - aborting before generation.");
        return false;
    }

    private static boolean validateModelFeel(Model model) {
        List<String> errors = new ArrayList<>();
        for (Aggregate aggregate : model.aggregates()) {
            StateMachine machine = aggregate.stateMachine();
            if (machine == null) {
                continue;
            }
            List<String> allowed = new ArrayList<>(
                    aggregate.state().fields().stream().map(Field::name).toList());
            allowed.add("status");

            // The arithmetic gate needs the declared types, which the binder never had.
            Map<String, String> types = new LinkedHashMap<>();
            aggregate.state().fields().forEach(field -> types.put(field.name(), field.jsonType()));

            for (StateMachine.Admit admit : machine.admits()) {
                if (admit.when() == null || admit.when().isEmpty()) {
                    continue;
                }
                try {
                    for (String bindError : Feel.validate(Feel.parse(admit.when()), allowed, types)) {
                        errors.add(admit.command() + ".when \"" + admit.when() + "\": " + bindError);
                    }
                } catch (FeelException e) {
                    errors.add(admit.command() + ".when \"" + admit.when() + "\": " + e.getMessage());
                }
            }
        }

        for (Boundary boundary : model.boundaries()) {
            if (!boundary.feel()) {
                continue;
            }
            List<String> roots = new ArrayList<>(List.of("events"));
            boundary.keys().forEach(key -> roots.add(key.name()));
            Map<String, String> keyTypes = BoundaryRules.keyTypes(model, boundary);
            for (Query.NamedRule invariant : boundary.invariants()) {
                checkRule(errors, boundary.name() + " invariant " + invariant.name(), invariant.rule(), roots, keyTypes, null, null);
            }
        }
        for (ProcessManager manager : model.processManagers()) {
            if (!manager.feel()) {
                continue;
            }
            Map<String, Field> state = new LinkedHashMap<>();
            manager.state().fields().forEach(field -> state.put(field.name(), field));
            Map<String, String> types = new LinkedHashMap<>();
            state.forEach((name, field) -> types.put("state." + name, field.jsonType()));
            for (Query.NamedRule end : manager.endsWhen()) {
                checkRule(errors, manager.name() + " endsWhen " + end.name(), end.rule(), List.of("state"), types, "state",
                        state.keySet());
            }
            for (ProcessManager.Reaction reaction : manager.reactions()) {
                Event handled = null;
                if (reaction.when() != null) {
                    Aggregate aggregate = model.aggregate(reaction.when().boundedContext(), reaction.when().aggregate());
                    handled = aggregate == null ? null : aggregate.event(reaction.when().event());
                }
                Map<String, String> reactionTypes = new LinkedHashMap<>(types);
                java.util.Set<String> eventFields = new java.util.LinkedHashSet<>();
                if (handled != null) {
                    handled.data().fields().forEach(field -> {
                        reactionTypes.put("event." + field.name(), field.jsonType());
                        eventFields.add(field.name());
                    });
                }
                List<String> roots = handled == null ? List.of("state") : List.of("state", "event");
                String where = manager.name() + " reaction on " + (reaction.timer() != null ? "timer " + reaction.timer()
                        : reaction.when() == null ? "?" : reaction.when().event());
                Map<String, Object> rule;
                try {
                    rule = io.github.rsweet.esdm2opencqrs.feel.ContextLiteral.parse(reaction.rule());
                } catch (FeelException e) {
                    errors.add(where + ": " + e.getMessage());
                    continue;
                }
                for (FeelNode value : feelValues(rule)) {
                    for (String bindError : Feel.validate(value, roots, reactionTypes)) {
                        errors.add(where + ": " + bindError);
                    }
                    for (String property : Feel.properties(value, "state")) {
                        if (!state.containsKey(property)) {
                            errors.add(where + ": no state property \"" + property + "\"");
                        }
                    }
                    if (handled != null) {
                        for (String property : Feel.properties(value, "event")) {
                            if (!eventFields.contains(property)) {
                                errors.add(where + ": \"" + handled.name() + "\" has no \"" + property + "\"");
                            }
                        }
                    }
                }
            }
            for (ProcessManager.Timer timer : manager.timers()) {
                if (timer.at() == null) {
                    continue;
                }
                Field field = state.get(timer.at());
                if (field == null || !"string".equals(field.jsonType()) || !"date-time".equals(field.format())) {
                    errors.add(manager.name() + " timer " + timer.name() + " reads \"" + timer.at() + "\", not a date-time string");
                }
            }
        }

        if (errors.isEmpty()) {
            return true;
        }

        System.out.println("\nFEEL validation\n");
        errors.forEach(e -> System.out.println("  error " + e));
        error("FEEL guard expressions are invalid - aborting before generation.");
        return false;
    }

    // Every FEEL value of a reaction rule (condition, set and emit values, nested), in order.
    private static List<FeelNode> feelValues(Object value) {
        List<FeelNode> found = new ArrayList<>();
        if (value instanceof FeelNode node) {
            found.add(node);
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(inner -> found.addAll(feelValues(inner)));
        } else if (value instanceof List<?> list) {
            list.forEach(inner -> found.addAll(feelValues(inner)));
        }
        return found;
    }

    // Binds a rule's roots, the properties it reads from {@code root}, and its arithmetic over declared types.
    private static void checkRule(List<String> errors, String where, String rule, List<String> roots, Map<String, String> types,
            String root, java.util.Set<String> properties) {
        try {
            FeelNode ast = Feel.parse(rule);
            for (String bindError : Feel.validate(ast, roots, types)) {
                errors.add(where + " \"" + rule + "\": " + bindError);
            }
            if (root != null) {
                for (String property : Feel.properties(ast, root)) {
                    if (!properties.contains(property)) {
                        errors.add(where + " \"" + rule + "\": no " + root + " property \"" + property + "\"");
                    }
                }
            }
        } catch (FeelException e) {
            errors.add(where + " \"" + rule + "\": " + e.getMessage());
        }
    }

    /**
     * GWT consistency gate: a command emits exactly the events it {@code publishes}, so a scenario's
     * {@code then} events must all be published by the triggering command. A cascade belongs in a
     * {@code policy} (event -&gt; command), not in the command's own outcome.
     */
    private static boolean validateFeatureScenarios(Model model) {
        List<String> errors = new ArrayList<>();
        for (Feature feature : model.features()) {
            Aggregate aggregate = model.aggregate(feature.boundedContext(), feature.aggregate());
            if (aggregate == null) {
                continue;
            }
            for (Feature.Scenario scenario : feature.scenarios()) {
                if (scenario.isRejection()) {
                    continue;
                }
                Command command = aggregate.command(scenario.commandName());
                if (command == null) {
                    continue;
                }
                for (Feature.EventExample example : scenario.thenEvents()) {
                    if (!command.publishes().contains(example.event())) {
                        String published =
                                command.publishes().isEmpty() ? "nothing" : String.join(", ", command.publishes());
                        errors.add(feature.name() + "/" + scenario.name() + ": then-event \"" + example.event()
                                + "\" is not published by \"" + command.name() + "\" (publishes: " + published
                                + "). A command emits only the events it publishes; model a cascade as a policy"
                                + " (event -> command).");
                    }
                }
            }
        }

        if (errors.isEmpty()) {
            return true;
        }

        System.out.println("\nFeature scenario validation\n");
        errors.forEach(e -> System.out.println("  error " + e));
        error("Feature scenarios declare events their command does not publish - aborting before generation.");
        return false;
    }

    /**
     * Reaction mapping gate (proposal 0005): a policy's {@code esdm-extensions.io/mapping} must
     * assign only fields the emitted command declares, must produce every required one, and its
     * expressions bind against the handled event's payload.
     */
    private static boolean validateReactionMappings(Model model) {
        List<String> errors = new ArrayList<>();
        for (Policy policy : model.policies()) {
            if (policy.mapping().isEmpty()) {
                continue;
            }
            Aggregate handled = model.aggregate(policy.handleContext(), policy.handleAggregate());
            Aggregate emitting = model.aggregate(policy.emitContext(), policy.emitAggregate());
            if (handled == null || emitting == null) {
                continue;
            }
            Event event = handled.event(policy.handleEvent());
            Command command = emitting.command(policy.emitCommand());
            if (event == null || command == null) {
                continue;
            }

            Map<String, FeelNode> mapping;
            try {
                mapping = Mapping.parse(policy.mapping());
            } catch (FeelException e) {
                errors.add(policy.name() + ": " + e.getMessage());
                continue;
            }

            List<String> declared = command.data().fields().stream().map(Field::name).toList();
            for (String key : mapping.keySet()) {
                if (!declared.contains(key) && !key.equals(emitting.identityField())) {
                    errors.add(policy.name() + ": \"" + key + "\" is not a field of command \"" + command.name()
                            + "\" (declared: " + (declared.isEmpty() ? "nothing" : String.join(", ", declared)) + ")");
                }
            }
            for (Field field : command.data().fields()) {
                if (field.required() && !mapping.containsKey(field.name())) {
                    errors.add(policy.name() + ": required field \"" + field.name() + "\" of command \""
                            + command.name() + "\" is not assigned by the mapping");
                }
            }

            List<String> bindable =
                    new ArrayList<>(event.data().fields().stream().map(Field::name).toList());
            Map<String, String> types = new LinkedHashMap<>();
            event.data().fields().forEach(field -> types.put(field.name(), field.jsonType()));
            errors.addAll(Mapping.validate(mapping, bindable, types).stream()
                    .map(error -> policy.name() + ": " + error)
                    .toList());
        }

        if (errors.isEmpty()) {
            return true;
        }

        System.out.println("\nReaction mapping validation\n");
        errors.forEach(e -> System.out.println("  error " + e));
        error("Reaction mappings are invalid - aborting before generation.");
        return false;
    }

    private static void error(String message) {
        System.err.println("\n[ERROR] " + message);
    }
}
