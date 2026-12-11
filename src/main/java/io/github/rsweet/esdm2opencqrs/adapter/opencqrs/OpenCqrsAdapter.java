package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.Adapter;
import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelType;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.BoundedContext;
import io.github.rsweet.esdm2opencqrs.model.Boundary;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.ExternalSystem;
import io.github.rsweet.esdm2opencqrs.model.Feature;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Lifecycle;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import io.github.rsweet.esdm2opencqrs.plan.AggregateRules;
import io.github.rsweet.esdm2opencqrs.plan.QueryPlan;
import io.github.rsweet.esdm2opencqrs.plan.SearchPlan;
import io.github.rsweet.esdm2opencqrs.model.Policy;
import io.github.rsweet.esdm2opencqrs.model.Query;
import io.github.rsweet.esdm2opencqrs.model.Raw;
import io.github.rsweet.esdm2opencqrs.model.ReadModel;
import io.github.rsweet.esdm2opencqrs.model.StateMachine;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Emits a runnable, dockerized Spring Boot application that implements the ESDM model with CQRS +
 * event sourcing on OpenCQRS and EventSourcingDB. Write side: HTTP command -&gt; {@code @CommandHandling}
 * -&gt; events appended on subject {@code /<aggregate>/<id>}. Read side: {@code @EventHandling}
 * processors project the same events into MongoDB read collections the query API reads. One process
 * serves HTTP and runs the projections.
 */
public class OpenCqrsAdapter implements Adapter {

    /** The model of the current {@link #generate} call, for emitters that look across aggregates. */
    private Model model;

    @Override
    public String name() {
        return "opencqrs-eventsourcingdb";
    }

    @Override
    public String description() {
        return "Spring Boot + OpenCQRS + EventSourcingDB + MongoDB read models (CQRS, event-sourced, Spring Web MVC).";
    }

    @Override
    public String slug() {
        return "opencqrs-esdb";
    }

    @Override
    public GeneratedProject generate(Model model, Map<String, Object> options) {
        String appName = Raw.string(options.get("appName"), model.domain());
        String basePackage = Raw.string(options.get("basePackage"), "app." + Naming.packageSegment(model.domain()));
        String source = Raw.string(options.get("source"), "https://esdm-extensions.io/" + model.domain());
        String bpmnSource = Raw.string(options.get("bpmnSource"), "");

        GeneratedProject project = new GeneratedProject();
        this.model = model;
        Wiring wiring = options.get("wiring") instanceof Wiring loaded ? loaded : Wiring.empty();

        project.add("pom.xml", pom(appName));
        project.add("Dockerfile", dockerfile(appName));
        project.add("compose.yaml", ExternalEmitter.composeWithEnv(
                compose().replace("{{app}}", appName.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_.-]", "-")), wiring));
        project.add(".dockerignore", Bootstrap.dockerignore());
        project.add("compose.override.yaml", composeOverride());
        project.add(".env.example", envExample());
        project.add("README.md", readme(appName, model.domain()));
        project.add("src/main/resources/application.properties", applicationProperties(appName));
        project.add("src/main/resources/bpmn.xml", bpmnSource);
        project.add("src/main/resources/catalog.json", Json.write(Catalog.of(model, wiring)));

        project.add(Naming.sourcePath(basePackage, "Application"), Bootstrap.application(basePackage, appName));
        project.add(
                Naming.sourcePath(basePackage + ".config", "NimbusEventDataMarshaller"),
                Bootstrap.marshaller(basePackage));
        project.add(
                Naming.sourcePath(basePackage + ".config", "WebConfiguration"), Bootstrap.webConfiguration(basePackage));
        project.add(Naming.sourcePath(basePackage + ".config", "ReadStoreConfiguration"),
                Bootstrap.readStoreConfiguration(basePackage));
        project.add(
                Naming.sourcePath(basePackage + ".config", "ApiExceptionHandler"),
                Bootstrap.exceptionHandler(basePackage));
        project.add(Naming.sourcePath(basePackage + ".support", "ApiError"), Bootstrap.apiError(basePackage));
        project.add(
                Naming.sourcePath(basePackage + ".support", "DomainRuleException"),
                Bootstrap.domainRuleException(basePackage));
        project.add(
                Naming.sourcePath(basePackage + ".support", "IllegalTransitionException"),
                Bootstrap.illegalTransition(basePackage));
        project.add(
                Naming.sourcePath(basePackage + ".support", "GuardViolationException"),
                Bootstrap.guardViolation(basePackage));
        project.add(Naming.sourcePath(basePackage + ".dev", "DevConsole"), Bootstrap.devConsole(basePackage));
        project.add(Naming.sourcePath(basePackage + ".dev", "DevController"), devController(basePackage));
        project.add(Naming.sourcePath(basePackage + ".config", "HealthController"), healthController(basePackage));
        emitRuntime(project, basePackage, "Write", "InvariantViolationException", "Reaction", "Registry", "Cursor", "Subscription", "Roles",
                "RuntimeConfiguration", "Worker", "Heartbeat", "Stop", "Ops", "Errors", "ReadModel", "Rows", "Upgrade", "Vocabulary", "Dyn",
                "Numbers", "Json", "Times", "Values", "Text", "QueryEngine", "MongoStore",
                "Telemetry", "TelemetryFilter", "Body", "Ulid", "Failure", "Starting");
        if (!model.processManagers().isEmpty()) {
            emitRuntime(project, basePackage, "ProcessManager", "ProcessEngine");
        }
        project.add(Naming.sourcePath(basePackage + ".support", "Store"), Runtime.source("Store" + storeTemplate(), basePackage));
        project.add(Naming.sourcePath(basePackage + ".support", "SubscriptionIds"), ModulesEmitter.subscriptions(basePackage, model));
        project.add("ops", Bootstrap.opsScript());
        EventSchemaEmitter.emit(project, model, basePackage);
        emitStore(project, basePackage);
        project.add(
                Naming.sourcePath(basePackage + ".config", "EventTypeConfiguration"),
                eventTypeConfiguration(model, basePackage, source));

        for (BoundedContext context : model.boundedContexts()) {
            for (Aggregate aggregate : context.aggregates()) {
                emitEvents(project, basePackage, aggregate);
                emitCommands(project, basePackage, aggregate);
                emitState(project, basePackage, aggregate);
                emitHandlers(project, basePackage, model, aggregate);
                emitCommandController(project, basePackage, context, aggregate);
            }
        }
        ReadSideEmitter.emit(project, basePackage, model);

        PolicyEmitter.emit(project, basePackage, model);
        BoundaryEmitter.emit(project, model, basePackage, Runtime.source("BoundaryGuard" + storeTemplate(), basePackage));
        ProcessManagerEmitter.emit(project, model, basePackage);
        ExternalEmitter.emit(project, model, basePackage, wiring);
        emitTests(project, basePackage, model);
        ModulesEmitter.emit(project, model, basePackage, slug(), storeTemplate().equals("Postgres"));

        return project;
    }

    // ---- store seam (override these to swap the event store) ---------------

    /** Build file; the Postgres target swaps dependencies and pins the interface-bearing build. */
    protected String pom(String appName) {
        return Bootstrap.pom(appName);
    }

    protected String dockerfile(String appName) {
        return Bootstrap.dockerfile(appName);
    }

    protected String compose() {
        return Bootstrap.compose();
    }

    protected String composeOverride() {
        return Bootstrap.composeOverride();
    }

    protected String envExample() {
        return Bootstrap.envExample();
    }

    protected String readme(String appName, String domain) {
        return Bootstrap.readme(appName, domain);
    }

    protected String applicationProperties(String appName) {
        return Bootstrap.applicationProperties(appName);
    }

    /** The 1003 event window reads the raw store, so it is store-specific. */
    protected String devController(String basePackage) {
        return Bootstrap.devController(basePackage);
    }

    protected String healthController(String basePackage) {
        return Bootstrap.healthController(basePackage, "eventSourcingDB");
    }

    /** The suffix of the runtime templates that speak to this target's event store. */
    protected String storeTemplate() {
        return "EventSourcingDb";
    }


    /** Emits the app's event store port; the starter auto-configures the framework's own client. */
    protected void emitStore(GeneratedProject project, String basePackage) {
        project.add(Naming.sourcePath(basePackage + ".config", "StoreConfiguration"), Bootstrap.storeConfiguration(basePackage));
    }

    // ---- write side --------------------------------------------------------

    private void emitEvents(GeneratedProject project, String basePackage, Aggregate aggregate) {
        String eventPackage = writePackage(basePackage, aggregate) + ".events";
        for (Event event : aggregate.events()) {
            String type = Naming.typeName(event.name()) + "Event";
            List<String> lines = new ArrayList<>();
            lines.add("package " + eventPackage + ";");
            lines.add("");
            lines.add("public record " + type + "(" + components(event.data().fields()) + ") {}");
            project.add(Naming.sourcePath(eventPackage, type), file(lines));
        }
    }

    private void emitCommands(GeneratedProject project, String basePackage, Aggregate aggregate) {
        String commandPackage = writePackage(basePackage, aggregate) + ".commands";
        for (Command command : aggregate.commands()) {
            String type = Naming.typeName(command.name()) + "Command";
            List<Field> fields = commandFields(aggregate, command);
            String condition = subjectCondition(command);

            List<String> lines = new ArrayList<>();
            lines.add("package " + commandPackage + ";");
            lines.add("");
            lines.add("import " + basePackage + ".support.Dyn;");
            lines.add("import " + basePackage + ".support.EventSchemas;");
            lines.add("import " + basePackage + ".support.Json;");
            lines.add("import " + basePackage + ".support.Write;");
            lines.add("import com.opencqrs.framework.command.Command;");
            lines.add("import java.util.Map;");
            lines.add("");
            lines.add("public record " + type + "(" + components(fields) + ") implements Command {");
            lines.add("");
            lines.add("    public static final String TYPE = " + Q.string(commandType(command)) + ";");
            lines.add("");
            List<Field> defaulted = fields.stream()
                    .filter(f -> f.hasDefault() && f.defaultValue() != null && command.data().field(f.name()) == f)
                    .toList();
            if (!defaulted.isEmpty()) {
                lines.add("    public " + type + " {");
                // A field left out of the input takes its schema default, from any caller.
                for (Field field : defaulted) {
                    String name = Naming.memberName(field.name());
                    lines.add("        " + name + " = " + name + " == null ? " + JavaTypes.defaultLiteral(field) + " : " + name + ";");
                }
                lines.add("    }");
                lines.add("");
            }
            lines.addAll(commandFactory(aggregate, command, type, fields));
            lines.add("    @Override");
            lines.add("    public String getSubject() {");
            lines.add("        return \"/" + aggregate.name() + "/\" + " + identity(aggregate) + ";");
            lines.add("    }");
            if (condition.equals("NONE")) {
                lines.add("");
                lines.add("    // No EXISTS condition: the handler refuses an unknown subject as an illegal transition");
                lines.add("    // from \"undefined\", the family answer, rather than the framework's 404.");
            }
            lines.add("");
            lines.add("    @Override");
            lines.add("    public SubjectCondition getSubjectCondition() {");
            lines.add("        return SubjectCondition." + condition + ";");
            lines.add("    }");
            lines.add("}");
            String text = String.join("\n", lines);
            for (String helper : List.of("Dyn", "Json")) {
                if (!text.contains(helper + ".")) {
                    lines.remove("import " + basePackage + ".support." + helper + ";");
                }
            }
            project.add(Naming.sourcePath(commandPackage, type), file(lines));
        }
    }

    /** The one way from data to a command, whoever sends it: its schema, then the rule of its identity. */
    private static List<String> commandFactory(Aggregate aggregate, Command command, String type, List<Field> fields) {
        List<String> arguments = new ArrayList<>();
        for (Field field : fields) {
            String name = Q.string(Naming.memberName(field.name()));
            String value = "given.get(" + name + ")";
            if (!isIdentity(aggregate, field)) {
                arguments.add(JavaTypes.untyped(field.jsonType())
                        ? "given.containsKey(" + name + ") ? Json.node(" + value + ") : null"
                        : ProcessManagerEmitter.convert("Dyn", field, value));
            } else if (command.lifecycle() != Lifecycle.CREATE) {
                arguments.add("Write.subjectId(" + value + ")");
            } else {
                arguments.add(!aggregate.free() && command.data().has(field.name())
                        ? "given.containsKey(" + name + ") ? Write.assertSafeId(" + value + ", data) : Write.mintedId(meta)"
                        : "Write.mintedId(meta)");
            }
        }
        return List.of(
                "    /** The command its data asks for; the metadata fixes the identity a create mints. */",
                "    public static " + type + " of(Object data, Map<String, ?> meta) {",
                "        Map<String, Object> given = EventSchemas.input(TYPE, data);",
                "        return new " + type + "(",
                "                " + String.join(",\n                ", arguments) + ");",
                "    }",
                "");
    }

    private void emitState(GeneratedProject project, String basePackage, Aggregate aggregate) {
        String writePackage = writePackage(basePackage, aggregate);
        String type = stateType(aggregate);

        List<String> components = new ArrayList<>();
        for (Field field : stateFields(aggregate)) {
            components.add(JavaTypes.of(field.jsonType()) + " " + Naming.memberName(field.name()));
        }
        if (aggregate.stateMachine() != null) {
            components.add("String status");
        }

        List<String> lines = new ArrayList<>();
        lines.add("package " + writePackage + ";");
        lines.add("");
        lines.add("/** Write model for the {@code " + aggregate.name() + "} aggregate."
                + (aggregate.stateMachine() != null
                        ? " {@code status} carries the 0001 state machine position."
                        : "")
                + " */");
        lines.add("public record " + type + "(" + String.join(", ", components) + ") {}");
        project.add(Naming.sourcePath(writePackage, type), file(lines));
    }

    private void emitHandlers(GeneratedProject project, String basePackage, Model model, Aggregate aggregate) {
        String writePackage = writePackage(basePackage, aggregate);
        String stateType = stateType(aggregate);
        String type = Naming.typeName(aggregate.name()) + "Handlers";
        StateMachine machine = aggregate.stateMachine();
        List<Query.NamedRule> invariants = aggregate.invariants().stream().filter(Query.NamedRule::feel).toList();
        boolean needsGuard = false;

        List<String> body = new ArrayList<>();
        if (!invariants.isEmpty()) {
            body.add("    /** The invariants of the aggregate, in the order of the model; the first one a command would break refuses it. */");
            body.add("    static final List<Write.Invariant<" + stateType + ">> INVARIANTS = List.of(");
            body.add(invariants.stream().map(invariant -> "            new Write.Invariant<>(" + Q.string(invariant.name()) + ", state -> "
                    + compileGuard(invariant.rule(), basePackage, aggregate) + ")").collect(Collectors.joining(",\n")) + ");");
            body.add("");
        }
        for (Command command : aggregate.commands()) {
            String commandType = Naming.typeName(command.name()) + "Command";
            boolean isCreate = command.lifecycle() == Lifecycle.CREATE;
            // A create has no state before it: its pristine subject is the rule, not the states it is admitted from.
            StateMachine.Admit admit = machine == null || isCreate ? null : machine.admitFor(command.name());
            List<Boundary> boundaries = BoundaryEmitter.judging(model, command);

            List<String> parameters = new ArrayList<>();
            if (!isCreate) {
                parameters.add(stateType + " state");
            }
            parameters.add(commandType + " command");
            parameters.add("Map<String, ?> metaData");
            parameters.add("CommandEventPublisher<" + stateType + "> publisher");

            // Only a boundary write tries again, and only it has to tell a taken subject from a changed boundary.
            body.add("    @CommandHandling(sourcingMode = SourcingMode." + (isCreate && boundaries.isEmpty() ? "NONE" : "LOCAL") + ")");
            body.add("    public " + JavaTypes.of(identityField(aggregate).jsonType()) + " decide" + Naming.typeName(command.name()) + "(");
            body.add("            " + String.join(", ", parameters) + ") {");

            if (!isCreate && (admit == null || admit.from().isEmpty())) {
                body.add("        if (state == null) {");
                body.add("            throw new IllegalTransitionException(" + Q.string(command.name()) + ", \"undefined\");");
                body.add("        }");
            }
            // A command the machine does not name, or names without a state, is admitted in every state that is not final (0001).
            List<String> closed = machine == null ? List.of() : machine.finalStates();
            if (!isCreate && (admit == null || admit.from().isEmpty()) && !closed.isEmpty()) {
                body.add("        if (java.util.Set.of(" + closed.stream().map(Q::string).collect(Collectors.joining(", "))
                        + ").contains(String.valueOf(state.status()))) {");
                body.add("            throw new IllegalTransitionException(" + Q.string(command.name()) + ", state.status());");
                body.add("        }");
            }
            if (admit != null && !admit.from().isEmpty()) {
                String from = admit.from().stream().map(Q::string).collect(Collectors.joining(", "));
                body.add("        admit(" + Q.string(command.name()) + ", state, java.util.Set.of(" + from + "));");
            }
            if (admit != null && admit.when() != null && !admit.when().isEmpty()) {
                needsGuard = true;
                body.add("        if (state == null || !" + compileGuard(admit.when(), basePackage, aggregate) + ") {");
                body.add("            throw new GuardViolationException(" + Q.string(command.name()) + ", "
                        + Q.string(admit.when()) + ");");
                body.add("        }");
            }

            List<Event> events = command.publishes().stream().map(aggregate::event).filter(java.util.Objects::nonNull).toList();
            List<String> names = new ArrayList<>();
            for (Event event : events) {
                String name = events.size() == 1 ? "event" : "event" + (names.size() + 1);
                names.add(name);
                body.add("        " + Naming.typeName(event.name()) + "Event " + name + " = new " + Naming.typeName(event.name()) + "Event("
                        + eventArguments(aggregate, command, event, isCreate) + ");");
            }
            // With its last event the aggregate and its rules end.
            if (!invariants.isEmpty() && events.stream().noneMatch(event -> event.lifecycle() == Lifecycle.DELETE)) {
                String before = isCreate ? "null" : "state";
                String after = before;
                for (String name : names) {
                    after = "evolve(" + name + ", " + after + ")";
                }
                String allowed = isCreate ? "" : invariants.stream().map(Query.NamedRule::name).filter(command.allowedWhileBroken()::contains)
                        .map(Q::string).collect(Collectors.joining(", "));
                body.add("        Write.judge(" + Q.string(command.name()) + ", INVARIANTS, " + before + ", " + after + ", List.of(" + allowed + "));");
            }
            // The guard travels with the first event; the router appends all captured events as one write.
            String guards = "";
            if (!boundaries.isEmpty()) {
                List<String> items = new ArrayList<>();
                for (int n = 0; n < events.size(); n++) {
                    StringBuilder item = new StringBuilder("Boundaries.item(" + Q.string(events.get(n).type()));
                    for (Field field : events.get(n).data().fields()) {
                        item.append(", ").append(Q.string(field.name())).append(", ").append(names.get(n)).append(".").append(Naming.memberName(field.name())).append("()");
                    }
                    items.add(item + ")");
                }
                String allowed = BoundaryEmitter.allowed(model, command).entrySet().stream().map(entry -> "Map.entry(" + Q.string(entry.getKey()) + ", List.of("
                        + entry.getValue().stream().map(Q::string).collect(Collectors.joining(", ")) + "))").collect(Collectors.joining(", "));
                body.add("        List<com.opencqrs.esdb.client.Precondition> guards = Boundaries.check(" + Q.string(command.name()) + ", List.of("
                        + String.join(", ", items) + "),");
                body.add("                " + bound(model, aggregate, command) + ", Map.ofEntries(" + allowed + "));");
                guards = ", guards";
            }
            for (String name : names) {
                body.add("        publisher.publish(" + name + ", metaData" + guards + ");");
                guards = "";
            }

            body.add("        return command." + identity(aggregate) + "();");
            body.add("    }");
            body.add("");
        }

        for (Event event : aggregate.events()) {
            body.add("    @StateRebuilding");
            body.add("    public " + stateType + " evolve(" + Naming.typeName(event.name()) + "Event event, " + stateType + " state) {");
            String arguments = stateArguments(aggregate, event);
            if (arguments.contains("state.")) {
                body.add("        if (state == null) {");
                body.add("            return evolve(event, " + emptyState(aggregate, stateType) + ");");
                body.add("        }");
            }
            body.add("        return new " + stateType + "(" + arguments + ");");
            body.add("    }");
            body.add("");
        }
        body.add("    /** The state the subject's events fold into, oldest first; null before the first. */");
        body.add("    public " + stateType + " fold(List<?> events) {");
        body.add("        " + stateType + " state = null;");
        body.add("        for (Object event : events) {");
        body.add("            state = switch (event) {");
        for (Event event : aggregate.events()) {
            body.add("                case " + Naming.typeName(event.name()) + "Event e -> evolve(e, state);");
        }
        body.add("                default -> state;");
        body.add("            };");
        body.add("        }");
        body.add("        return state;");
        body.add("    }");
        body.add("");
        body.add("    /** The subject every event of one instance is stored under. */");
        body.add("    public static String subject(Object id) {");
        body.add("        return \"/" + aggregate.name() + "/\" + id;");
        body.add("    }");
        body.add("");

        body.add("    /** The states a command is admitted from; any other refuses it as an illegal transition. */");
        body.add("    public static void admit(String command, " + stateType
                + " state, java.util.Set<String> from) {");
        // Without a state machine there is no status: only the undefined state, before the first event, exists.
        body.add("        String status = " + (machine == null ? "state == null ? \"undefined\" : \"defined\";"
                : "state == null || state.status() == null ? \"undefined\" : state.status();"));
        body.add("        if (!from.contains(status)) {");
        body.add("            throw new IllegalTransitionException(command, status);");
        body.add("        }");
        body.add("    }");
        body.add("");

        List<String> lines = new ArrayList<>();
        lines.add("package " + writePackage + ";");
        lines.add("");
        for (Command command : aggregate.commands()) {
            lines.add("import " + writePackage + ".commands." + Naming.typeName(command.name()) + "Command;");
        }
        for (Event event : aggregate.events()) {
            lines.add("import " + writePackage + ".events." + Naming.typeName(event.name()) + "Event;");
        }
        String text = String.join("\n", body);
        if (text.contains("Boundaries.")) {
            lines.add("import " + basePackage + ".support.Boundaries;");
        }
        lines.add("import " + basePackage + ".support.IllegalTransitionException;");
        if (needsGuard) {
            lines.add("import " + basePackage + ".support.GuardViolationException;");
        }
        if (text.contains(" Write.") || text.contains("<Write.")) {
            lines.add("import " + basePackage + ".support.Write;");
        }
        if (!aggregate.commands().isEmpty()) {
            lines.add("import com.opencqrs.framework.command.CommandEventPublisher;");
            lines.add("import com.opencqrs.framework.command.CommandHandling;");
            lines.add("import com.opencqrs.framework.command.SourcingMode;");
            lines.add("import java.util.Map;");
        }
        lines.add("import com.opencqrs.framework.command.CommandHandlerConfiguration;");
        if (!aggregate.events().isEmpty()) {
            lines.add("import com.opencqrs.framework.command.StateRebuilding;");
        }
        lines.add("import java.util.List;");
        lines.add("");
        lines.add("/** Decide (command handling) and evolve (state rebuilding) for " + (aggregate.free()
                ? "the free-standing events of {@code " + aggregate.name() + "}" : "the {@code " + aggregate.name() + "} aggregate") + ". */");
        lines.add("@CommandHandlerConfiguration");
        lines.add("public class " + type + " {");
        lines.add("");
        lines.addAll(body);
        lines.add("}");

        project.add(Naming.sourcePath(writePackage, type), file(lines));
    }

    /** The instance a command is bound to (0007 section 8), or null when none is compiled. */
    private static String bound(Model model, Aggregate aggregate, Command command) {
        Boundary boundary = BoundaryEmitter.boundTo(model, command);
        if (boundary == null || !boundary.feel()) {
            return "null";
        }
        return "Boundaries.bound(" + Q.string(boundary.name()) + boundary.keys().stream()
                .map(key -> ", " + Q.string(key.name()) + ", " + keyValue(aggregate, key)).collect(Collectors.joining()) + ")";
    }

    private static String keyValue(Aggregate aggregate, Boundary.Key key) {
        return switch (key.source()) {
            case "command-payload" -> "command." + Naming.memberName(key.field() == null ? key.name() : key.field()) + "()";
            case "static" -> Q.string(key.value());
            default -> "command." + identity(aggregate) + "()";
        };
    }

    private void emitCommandController(
            GeneratedProject project, String basePackage, BoundedContext context, Aggregate aggregate) {
        if (aggregate.commands().isEmpty()) {
            return;
        }
        String writePackage = writePackage(basePackage, aggregate);
        String type = Naming.typeName(aggregate.name()) + "Controller";

        List<String> lines = new ArrayList<>();
        lines.add("package " + writePackage + ";");
        lines.add("");
        lines.add("import " + basePackage + ".support.Body;");
        lines.add("import " + basePackage + ".support.Write;");
        lines.add("import jakarta.servlet.http.HttpServletRequest;");
        lines.add("import java.util.Map;");
        lines.add("import org.springframework.web.bind.annotation.PostMapping;");
        lines.add("import org.springframework.web.bind.annotation.RequestMapping;");
        lines.add("import org.springframework.web.bind.annotation.RestController;");
        lines.add("");
        lines.add("@RestController");
        lines.add("@RequestMapping(\"/" + context.name() + "\")");
        lines.add("public class " + type + " {");
        lines.add("");
        lines.add("    private final " + Naming.typeName(aggregate.name()) + "Commands commands;");
        lines.add("");
        lines.add("    public " + type + "(" + Naming.typeName(aggregate.name()) + "Commands commands) {");
        lines.add("        this.commands = commands;");
        lines.add("    }");
        for (Command command : aggregate.commands()) {
            lines.add("");
            lines.add("    @PostMapping(\"/" + command.name() + "\")");
            lines.add("    public Map<String, Object> " + Naming.memberName(command.name()) + "(HttpServletRequest request) {");
            lines.add("        return Map.of(\"id\", commands.run" + Naming.typeName(command.name()) + "(new Write.Outside(Body.parse(request)), Write.requested()));");
            lines.add("    }");
        }
        lines.add("}");

        project.add(Naming.sourcePath(writePackage, type), file(lines));
        emitAggregateCommands(project, basePackage, aggregate);
    }

    /** Every command of one aggregate, from its data to its answer: what each sender calls. */
    private void emitAggregateCommands(GeneratedProject project, String basePackage, Aggregate aggregate) {
        String writePackage = writePackage(basePackage, aggregate);
        String type = Naming.typeName(aggregate.name()) + "Commands";
        String identityType = JavaTypes.of(identityField(aggregate).jsonType());
        String identity = identity(aggregate);
        List<String> lines = new ArrayList<>();
        lines.add("package " + writePackage + ";");
        lines.add("");
        for (Command command : aggregate.commands()) {
            lines.add("import " + writePackage + ".commands." + Naming.typeName(command.name()) + "Command;");
        }
        boolean mutates = aggregate.commands().stream().anyMatch(command -> command.lifecycle() != Lifecycle.CREATE);
        if (mutates) {
            lines.add("import " + basePackage + ".support.IllegalTransitionException;");
        }
        lines.add("import " + basePackage + ".support.Store;");
        lines.add("import " + basePackage + ".support.Telemetry;");
        lines.add("import " + basePackage + ".support.Write;");
        lines.add("import com.opencqrs.framework.command.CommandRouter;");
        lines.add("import java.util.Map;");
        lines.add("import java.util.function.Consumer;");
        lines.add("import org.springframework.stereotype.Component;");
        lines.add("");
        lines.add("/** Runs the {@code " + aggregate.name() + "} commands, whoever sends them: check, decide on a version, append. */");
        lines.add("@Component");
        lines.add("public class " + type + " {");
        lines.add("");
        lines.add("    private final CommandRouter commandRouter;");
        lines.add("    private final Store store;");
        lines.add("");
        lines.add("    public " + type + "(CommandRouter commandRouter, Store store) {");
        lines.add("        this.commandRouter = commandRouter;");
        lines.add("        this.store = store;");
        lines.add("    }");
        for (Command command : aggregate.commands()) {
            String commandType = Naming.typeName(command.name()) + "Command";
            lines.add("");
            lines.add("    public " + identityType + " run" + Naming.typeName(command.name()) + "(Object data, Map<String, ?> meta) {");
            lines.add("        return Telemetry.route(" + commandType + ".TYPE, meta, () -> {");
            lines.add("            " + commandType + " command = " + commandType + ".of(data, meta);");
            if (command.lifecycle() != Lifecycle.CREATE) {
                lines.add("            if (command." + identity + "().isEmpty()) {");
                lines.add("                throw new IllegalTransitionException(" + Q.string(command.name()) + ", \"undefined\");");
                lines.add("            }");
            }
            boolean judged = aggregate.invariants().stream().anyMatch(Query.NamedRule::feel);
            String named = "(" + Q.string(command.name()) + ", ";
            lines.add("            return Write." + (!BoundaryEmitter.judging(model, command).isEmpty() ? "mutateChecked" + named
                    : command.lifecycle() != Lifecycle.CREATE ? "mutate" + named : judged ? "createJudged(" : "create(")
                    + "this::events, command, meta, command." + identity + "(), () -> commandRouter.send(command, meta));");
            lines.add("        });");
            lines.add("    }");
        }
        lines.add("");
        lines.add("    private void events(String subject, Consumer<Map<String, ?>> each) {");
        lines.add("        store.load(subject).forEach(stored -> each.accept(stored.data()));");
        lines.add("    }");
        lines.add("}");
        project.add(Naming.sourcePath(writePackage, type), file(lines));
    }

    // ---- read side ---------------------------------------------------------

    /** Adds runtime support classes once, however many emitters ask for them. */
    static void emitRuntime(GeneratedProject project, String basePackage, String... names) {
        for (String name : names) {
            String path = Naming.sourcePath(basePackage + ".support", name);
            if (!project.files().containsKey(path)) {
                project.add(path, Runtime.source(name, basePackage));
            }
        }
    }

    // ---- emitted tests -----------------------------------------------------

    private void emitTests(GeneratedProject project, String basePackage, Model model) {
        for (Feature feature : model.features()) {
            Aggregate aggregate = model.aggregate(feature.boundedContext(), feature.aggregate());
            if (aggregate == null || feature.scenarios().isEmpty()) {
                continue;
            }
            String writePackage = writePackage(basePackage, aggregate);
            String type = Naming.typeName(feature.name()) + "Test";
            String fallbackId = fallbackIdentity(aggregate, feature);

            Set<String> commandImports = new LinkedHashSet<>();
            Set<String> eventImports = new LinkedHashSet<>();
            boolean needsDomainRule = false;

            List<String> body = new ArrayList<>();
            for (Feature.Scenario scenario : feature.scenarios()) {
                Command command = aggregate.command(scenario.commandName());
                if (command == null) {
                    continue;
                }
                String commandType = Naming.typeName(command.name()) + "Command";
                commandImports.add(commandType);

                body.add("    @Test");
                body.add("    void " + Naming.memberName(scenario.name()) + "(@Autowired CommandHandlingTestFixture<"
                        + commandType + "> fixture) {");
                body.add("        fixture.given()");

                if (scenario.given().isEmpty()) {
                    body.add("                .nothing()");
                } else {
                    List<String> givens = new ArrayList<>();
                    for (Feature.EventExample example : scenario.given()) {
                        Event event = aggregate.event(example.event());
                        if (event == null) {
                            continue;
                        }
                        eventImports.add(Naming.typeName(event.name()) + "Event");
                        givens.add("new " + Naming.typeName(event.name()) + "Event("
                                + exampleArguments(event, example, fallbackId) + ")");
                    }
                    body.add("                .events(" + String.join(", ", givens) + ")");
                }

                body.add("                .when(new " + commandType + "("
                        + scenarioCommandArguments(aggregate, command, scenario, fallbackId) + "))");

                if (scenario.isRejection()) {
                    StateMachine machine = aggregate.stateMachine();
                    StateMachine.Admit admit = machine == null ? null : machine.admitFor(command.name());
                    if (admit == null || command.lifecycle() == Lifecycle.CREATE) {
                        body.add("                .fails();");
                    } else {
                        // The model states that the command is refused, not which rule refuses it.
                        needsDomainRule = true;
                        body.add("                .fails()");
                        body.add("                .throwing(DomainRuleException.class);");
                    }
                } else {
                    List<String> expected = new ArrayList<>();
                    for (Feature.EventExample example : scenario.thenEvents()) {
                        Event event = aggregate.event(example.event());
                        if (event == null) {
                            continue;
                        }
                        eventImports.add(Naming.typeName(event.name()) + "Event");
                        expected.add("new " + Naming.typeName(event.name()) + "Event("
                                + exampleArguments(event, example, fallbackId) + ")");
                    }
                    body.add("                .succeeds()");
                    body.add("                .allEvents()");
                    body.add("                .exactly(" + String.join(", ", expected) + ");");
                }

                body.add("    }");
                body.add("");
            }

            if (body.isEmpty()) {
                continue;
            }

            List<String> lines = new ArrayList<>();
            lines.add("package " + writePackage + ";");
            lines.add("");
            if (needsDomainRule) {
                lines.add("import " + basePackage + ".support.DomainRuleException;");
            }
            commandImports.forEach(name -> lines.add("import " + writePackage + ".commands." + name + ";"));
            eventImports.forEach(name -> lines.add("import " + writePackage + ".events." + name + ";"));
            lines.add("import com.opencqrs.framework.command.CommandHandlingTest;");
            lines.add("import com.opencqrs.framework.command.CommandHandlingTestFixture;");
            lines.add("import org.junit.jupiter.api.Test;");
            lines.add("import org.springframework.beans.factory.annotation.Autowired;");
            lines.add("");
            lines.add("/** One test per scenario of the {@code " + feature.name() + "} GWT feature. */");
            lines.add("@CommandHandlingTest");
            lines.add("class " + type + " {");
            lines.add("");
            lines.addAll(body);
            lines.add("}");

            project.add(Naming.testSourcePath(writePackage, type), file(lines));
        }
    }

    // ---- configuration -----------------------------------------------------

    private String eventTypeConfiguration(Model model, String basePackage, String source) {
        List<Event> events = model.aggregates().stream()
                .flatMap(aggregate -> aggregate.events().stream())
                .toList();

        List<String> lines = new ArrayList<>();
        lines.add("package " + basePackage + ".config;");
        lines.add("");
        for (Event event : events) {
            lines.add("import " + basePackage + ".write." + Naming.packageSegment(event.boundedContext()) + "."
                    + Naming.packageSegment(event.aggregate()) + ".events." + Naming.typeName(event.name())
                    + "Event;");
        }
        lines.add("import com.opencqrs.framework.persistence.EventSource;");
        lines.add("import com.opencqrs.framework.serialization.EventDataMarshaller;");
        lines.add("import com.opencqrs.framework.types.EventTypeResolver;");
        lines.add("import com.opencqrs.framework.types.PreconfiguredAssignableClassEventTypeResolver;");
        lines.add("import java.util.LinkedHashMap;");
        lines.add("import java.util.Map;");
        lines.add("import org.springframework.context.annotation.Bean;");
        lines.add("import org.springframework.context.annotation.Configuration;");
        lines.add("import tools.jackson.databind.ObjectMapper;");
        lines.add("");
        lines.add("/**");
        lines.add(" * Event wire types and envelope. The resolver map must be complete: once a custom");
        lines.add(" * {@link EventTypeResolver} is defined there is no class-name fallback.");
        lines.add(" */");
        lines.add("@Configuration");
        lines.add("public class EventTypeConfiguration {");
        lines.add("");
        lines.add("    @Bean");
        lines.add("    public EventTypeResolver eventTypeResolver() {");
        lines.add("        Map<String, Class<?>> types = new LinkedHashMap<>();");
        for (Event event : events) {
            lines.add("        types.put(" + Q.string(event.type()) + ", " + Naming.typeName(event.name())
                    + "Event.class);");
        }
        lines.add("        return new PreconfiguredAssignableClassEventTypeResolver(types);");
        lines.add("    }");
        lines.add("");
        lines.add("    @Bean");
        lines.add("    public EventDataMarshaller eventDataMarshaller(ObjectMapper objectMapper, EventTypeResolver eventTypeResolver) {");
        lines.add("        return new NimbusEventDataMarshaller(objectMapper, eventTypeResolver);");
        lines.add("    }");
        lines.add("");
        lines.add("    /** The family's CloudEvents source; OpenCQRS would default to {@code tag://<application name>}. */");
        lines.add("    @Bean");
        lines.add("    public EventSource eventSource() {");
        lines.add("        return new EventSource(" + Q.string(source) + ");");
        lines.add("    }");
        lines.add("}");

        return file(lines);
    }

    // ---- argument builders -------------------------------------------------

    /** Event constructor arguments inside a command handler (1002): the command gives a field, else the state, else its default. */
    private String eventArguments(Aggregate aggregate, Command command, Event event, boolean isCreate) {
        List<String> arguments = new ArrayList<>();
        Boundary boundary = BoundaryEmitter.boundTo(model, command);
        for (Field field : event.data().fields()) {
            Field given = command.data().field(field.name());
            java.util.Optional<Boundary.Key> key = boundary == null ? java.util.Optional.empty()
                    : boundary.keys().stream().filter(one -> one.name().equals(field.name())).findFirst();
            String otherwise = field.hasDefault() ? JavaTypes.defaultLiteral(field) : "null";
            if (isIdentity(aggregate, field)) {
                arguments.add("command." + identity(aggregate) + "()");
            } else if (given != null) {
                String value = "command." + Naming.memberName(field.name()) + "()";
                arguments.add(given.required() || given.hasDefault() || !field.hasDefault() ? value : value + " == null ? " + otherwise + " : " + value);
            } else if (key.isPresent()) {
                arguments.add(keyValue(aggregate, key.get()));
            } else if (!isCreate && stateFields(aggregate).stream().anyMatch(held -> held.name().equals(field.name()))) {
                // A stream of an older model may lack what the event needs today; its commands still work.
                String held = "state." + Naming.memberName(field.name()) + "()";
                arguments.add(field.required() || field.hasDefault() ? held + " == null ? " + JavaTypes.defaultLiteral(field) + " : " + held : held);
            } else {
                arguments.add(otherwise);
            }
        }
        return String.join(", ", arguments);
    }

    /** The fields of the state; its place in the state machine is the component {@code status}. */
    private static List<Field> stateFields(Aggregate aggregate) {
        return aggregate.state().fields().stream()
                .filter(field -> aggregate.stateMachine() == null || !Naming.memberName(field.name()).equals("status"))
                .toList();
    }

    /** What a state field holds before an event sets it: null, or its schema default. */
    private static String unset(Field field) {
        return field.hasDefault() ? JavaTypes.defaultLiteral(field) : "null";
    }

    /** What an event that changes a subject is folded onto when it is the first one there. */
    private static String emptyState(Aggregate aggregate, String stateType) {
        List<String> arguments = new ArrayList<>(stateFields(aggregate).stream().map(OpenCqrsAdapter::unset).toList());
        if (aggregate.stateMachine() != null) {
            arguments.add(Q.string(aggregate.stateMachine().initial()));
        }
        return "new " + stateType + "(" + String.join(", ", arguments) + ")";
    }

    /** State constructor arguments inside a {@code @StateRebuilding} method. */
    private String stateArguments(Aggregate aggregate, Event event) {
        boolean isCreate = event.lifecycle() == Lifecycle.CREATE;
        List<String> arguments = new ArrayList<>();
        for (Field field : stateFields(aggregate)) {
            String name = Naming.memberName(field.name()) + "()";
            String otherwise = isCreate ? unset(field) : "state." + name;
            // An optional field the event does not state leaves the state as it is.
            arguments.add(!event.data().has(field.name()) ? otherwise
                    : event.data().field(field.name()).required() ? "event." + name
                    : "event." + name + " == null ? " + otherwise + " : event." + name);
        }

        StateMachine machine = aggregate.stateMachine();
        if (machine != null) {
            String target = machine.transitionTarget(event.name());
            if (target != null && !target.isEmpty()) {
                arguments.add(Q.string(target));
            } else if (isCreate) {
                arguments.add(Q.string(machine.initial()));
            } else {
                arguments.add("state.status()");
            }
        }

        return String.join(", ", arguments);
    }

    /** The type a command is routed and stored under: {@code <domain>.<aggregate>.<command>}. */
    static String commandType(Command command) {
        return command.domain() + "." + command.aggregate() + "." + command.name();
    }

    /** Event constructor arguments from a GWT example's literal data. */
    private String exampleArguments(Event event, Feature.EventExample example, String fallbackId) {
        List<String> arguments = new ArrayList<>();
        for (Field field : event.data().fields()) {
            Object value = example.data().get(field.name());
            arguments.add(value == null ? fallbackOrNull(field, fallbackId) : literal(field, value));
        }
        return String.join(", ", arguments);
    }

    private String scenarioCommandArguments(
            Aggregate aggregate, Command command, Feature.Scenario scenario, String fallbackId) {
        List<String> arguments = new ArrayList<>();
        for (Field field : commandFields(aggregate, command)) {
            Object value = scenario.commandData().get(field.name());
            if (value != null) {
                arguments.add(literal(field, value));
            } else if (isIdentity(aggregate, field)) {
                arguments.add(fallbackId);
            } else {
                arguments.add(JavaTypes.nullLiteral(field));
            }
        }
        return String.join(", ", arguments);
    }

    private String fallbackOrNull(Field field, String fallbackId) {
        return field.identity() ? fallbackId : JavaTypes.nullLiteral(field);
    }

    /**
     * The aggregate id used by emitted tests when a scenario does not carry one (a create command
     * mints it at runtime): the first id any example in the feature declares, else a fixed literal.
     */
    private String fallbackIdentity(Aggregate aggregate, Feature feature) {
        for (Feature.Scenario scenario : feature.scenarios()) {
            Object fromCommand = scenario.commandData().get(aggregate.identityField());
            if (fromCommand != null) {
                return Q.string(String.valueOf(fromCommand));
            }
            for (Feature.EventExample example : scenario.thenEvents()) {
                Object value = example.data().get(aggregate.identityField());
                if (value != null) {
                    return Q.string(String.valueOf(value));
                }
            }
            for (Feature.EventExample example : scenario.given()) {
                Object value = example.data().get(aggregate.identityField());
                if (value != null) {
                    return Q.string(String.valueOf(value));
                }
            }
        }
        return Q.string("00000000-0000-0000-0000-000000000000");
    }

    private static String literal(Field field, Object value) {
        String plain = JavaTypes.literal(field.jsonType(), value);
        return JavaTypes.untyped(field.jsonType()) ? JavaTypes.node(plain) : plain;
    }

    private static String compileGuard(String expression, String basePackage, Aggregate aggregate) {
        return new FeelDyn(basePackage, name -> {
            Field field = aggregate.state().field(name);
            String value = "state." + Naming.memberName(name) + "()";
            return field != null && JavaTypes.untyped(field.jsonType()) ? basePackage + ".support.Json.value(" + value + ")" : "(Object) " + value;
        }).test(Feel.read(expression, AggregateRules.scope(aggregate), FeelType.PREDICATE).node());
    }

    // ---- model helpers -----------------------------------------------------

    /** Command record components: the identity first, then the modeled data fields. */
    static List<Field> commandFields(Aggregate aggregate, Command command) {
        List<Field> fields = new ArrayList<>();
        if (aggregate.free() || !command.data().has(aggregate.identityField())) {
            fields.add(identityField(aggregate));
        }
        fields.addAll(command.data().fields());
        return fields;
    }

    private static final Field STREAM = new Field("stream-id", "string", true, null, false, true);

    /** The stream a bound command writes has an id of its own, whatever its data names {@code id}. */
    private static Field identityField(Aggregate aggregate) {
        Field field = aggregate.free() ? STREAM : aggregate.state().field(aggregate.identityField());
        return field != null ? field : new Field(aggregate.identityField(), "string", true, null, false, true);
    }

    static boolean isIdentity(Aggregate aggregate, Field field) {
        return field == STREAM || !aggregate.free() && field.name().equals(aggregate.identityField());
    }

    /** The component of a command that holds the id of the stream it writes. */
    static String identity(Aggregate aggregate) {
        return Naming.memberName(aggregate.free() ? STREAM.name() : aggregate.identityField());
    }

    private static String subjectCondition(Command command) {
        if (command.lifecycle() == Lifecycle.CREATE) {
            return "PRISTINE";
        }
        // Every mutate reaches its handler, which answers an unknown subject like nimbus does.
        return "NONE";
    }

    static String primaryKey(ReadModel readModel) {
        for (Field column : readModel.columns().fields()) {
            if (column.identity()) {
                return column.name();
            }
        }
        return readModel.columns().fields().isEmpty()
                ? "id"
                : readModel.columns().fields().get(0).name();
    }

    static List<Event> projectedEvents(BoundedContext context, ReadModel readModel) {
        List<Event> events = new ArrayList<>();
        for (ReadModel.Projection projection : readModel.projections()) {
            Aggregate aggregate = aggregateOf(context, projection.aggregate());
            Event event = aggregate == null ? null : aggregate.event(projection.event());
            if (event != null && !events.contains(event)) {
                events.add(event);
            }
        }
        return events;
    }

    /** The event that creates a row: the first create-lifecycle event, else simply the first. */
    static Event anchorEvent(List<Event> events) {
        return events.stream()
                .filter(event -> event.lifecycle() == Lifecycle.CREATE)
                .findFirst()
                .orElse(events.isEmpty() ? null : events.get(0));
    }

    static Aggregate aggregateOf(BoundedContext context, String name) {
        return context.aggregates().stream()
                .filter(aggregate -> aggregate.name().equals(name))
                .findFirst()
                .orElse(null);
    }

    static String writePackage(String basePackage, Aggregate aggregate) {
        return basePackage + ".write." + Naming.packageSegment(aggregate.boundedContext()) + "."
                + Naming.packageSegment(aggregate.name());
    }

    private static String stateType(Aggregate aggregate) {
        return Naming.typeName(aggregate.name()) + "State";
    }

    private static String components(List<Field> fields) {
        return fields.stream()
                .map(field -> JavaTypes.of(field.jsonType()) + " " + Naming.memberName(field.name()))
                .collect(Collectors.joining(", "));
    }

    private static String file(List<String> lines) {
        return String.join("\n", lines) + "\n";
    }

    /** The 1003 catalog, built from the model. */
    private static final class Catalog {

        static Map<String, Object> of(Model model, Wiring wiring) {
            List<Object> contexts = new ArrayList<>();
            for (BoundedContext context : model.boundedContexts()) {
                String base = "/" + context.name();

                List<Object> commands = new ArrayList<>();
                for (Aggregate aggregate : context.aggregates()) {
                    Map<String, Object> hints = FeelHints.of(aggregate);
                    for (Command command : aggregate.commands()) {
                        List<Object> fields = new ArrayList<>();
                        for (Field field : command.data().fields()) {
                            Map<String, Object> entry = new LinkedHashMap<>();
                            entry.put("name", Naming.memberName(field.name()));
                            entry.put("type", field.jsonType());
                            entry.put("feel", hints.get(field.name()));
                            fields.add(entry);
                        }

                        Object guard = null;
                        StateMachine machine = aggregate.stateMachine();
                        StateMachine.Admit admit = machine == null ? null : machine.admitFor(command.name());
                        if (admit != null && (!admit.from().isEmpty() || admit.when() != null)) {
                            Map<String, Object> entry = new LinkedHashMap<>();
                            entry.put("from", admit.from());
                            entry.put("when", admit.when());
                            guard = entry;
                        }

                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("name", command.name());
                        entry.put("lifecycle", command.lifecycle().wireName());
                        entry.put("path", base + "/" + command.name());
                        entry.put("fields", fields);
                        entry.put("guard", guard);
                        commands.add(entry);
                    }
                }

                List<Object> queries = new ArrayList<>();
                for (Query query : context.queries()) {
                    ReadModel readModel = context.readModel(query.readModel());
                    QueryPlan plan = QueryPlan.of(query, readModel);
                    List<Object> params = new ArrayList<>();
                    for (QueryPlan.Param param : plan.params()) {
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("name", param.name());
                        entry.put("type", param.type());
                        entry.put("required", param.required());
                        entry.put("default", param.defaultValue());
                        entry.put("maximum", param.maximum());
                        entry.put("enum", param.values());
                        params.add(entry);
                    }
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("name", query.name());
                    entry.put("path", base + "/" + query.name());
                    entry.put("kind", query.resultIsList() ? "list" : "get");
                    entry.put("params", params);
                    entry.put("readModel", query.readModel());
                    if (plan.search() != null) {
                        entry.put("search", search(plan));
                    }
                    queries.add(entry);
                }

                List<Object> readModels = new ArrayList<>();
                for (ReadModel readModel : context.readModels()) {
                    List<Object> columns = new ArrayList<>();
                    for (Field column : readModel.columns().fields()) {
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("name", Naming.memberName(column.name()));
                        entry.put("type", column.jsonType());
                        entry.put("identity", column.name().equals(readModel.key()));
                        columns.add(entry);
                    }

                    String listPath = null;
                    for (Query query : context.queries()) {
                        if (query.readModel().equals(readModel.name()) && query.resultIsList() && !QueryPlan.of(query, readModel).needsAParameter()) {
                            listPath = base + "/" + query.name();
                            break;
                        }
                    }

                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("name", readModel.name());
                    entry.put("columns", columns);
                    entry.put("listPath", listPath);
                    entry.put("stateMachine", stateMachine(context, readModel));
                    readModels.add(entry);
                }

                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("name", context.name());
                entry.put("commands", commands);
                entry.put("queries", queries);
                entry.put("readModels", readModels);
                contexts.add(entry);
            }

            Map<String, Object> catalog = new LinkedHashMap<>();
            catalog.put("domain", model.domain());
            catalog.put("contexts", contexts);
            catalog.put("policies", model.policies().stream().map(Policy::name).sorted().toList());
            if (!model.externalSystems().isEmpty()) {
                catalog.put("externalSystems", externalSystems(model, wiring));
            }
            return catalog;
        }

        /** 1003 section 2: per system what each capability is wired to. */
        private static List<Object> externalSystems(Model model, Wiring wiring) {
            List<Object> systems = new ArrayList<>();
            for (ExternalSystem system : model.externalSystems()) {
                Wiring.Outbound outbound = wiring.outbound().get(system.name());
                Wiring.Inbound inbound = wiring.inbound().get(system.name());
                Collection<Wiring.Route> routed = inbound == null ? List.of() : inbound.routes().values();
                List<Object> capabilities = new ArrayList<>();
                for (String capability : system.capabilities()) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("name", capability);
                    Wiring.Call call = outbound == null ? null : outbound.calls().get(capability);
                    Wiring.Route route = routed.stream().filter(each -> each.capability().equals(capability)).findFirst().orElse(null);
                    entry.put("wired", call != null ? "call" : route != null ? "route" : "stub");
                    if (call != null || route != null) {
                        entry.put("method", call != null ? call.method() : "POST");
                        entry.put("path", call != null ? call.path() : route.path());
                    }
                    capabilities.add(entry);
                }
                List<Object> routes = new ArrayList<>();
                for (Wiring.Route route : routed) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("capability", route.capability());
                    entry.put("path", route.path());
                    entry.put("command", route.commandName());
                    routes.add(entry);
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("name", system.name());
                entry.put("direction", system.direction());
                entry.put("category", system.category());
                entry.put("capabilities", capabilities);
                entry.put("routes", routes);
                systems.add(entry);
            }
            return systems;
        }

        private static Object search(QueryPlan plan) {
            SearchPlan search = plan.search();
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("search-prefix", search.prefix() == 0 ? null : search.prefix());
            settings.put("search-typos", search.typos().isEmpty() ? null : search.typos());
            settings.put("search-second-spelling", search.secondSpelling());
            settings.put("search-synonyms", search.synonyms().entrySet().stream().map(entry -> List.of(entry.getKey(), entry.getValue())).toList());
            settings.put("search-stemming", search.stemming() ? "light" : "off");
            settings.put("search-prefixes", search.prefixFields());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("fields", search.fields().stream().map(field -> ModulesEmitter.ordered("name", Naming.memberName(field.name()), "weight", field.weight())).toList());
            entry.put("settings", settings);
            entry.put("facets", plan.facets().stream().map(Naming::memberName).toList());
            entry.put("near", plan.query().parameters().has("near"));
            return entry;
        }

        /** Attached when the read model carries a {@code status} column, so a console can show the lifecycle. */
        private static Object stateMachine(BoundedContext context, ReadModel readModel) {
            Aggregate projected = null;
            for (ReadModel.Projection projection : readModel.projections()) {
                projected = aggregateOf(context, projection.aggregate());
                if (projected != null) {
                    break;
                }
            }
            if (projected == null || projected.stateMachine() == null || !readModel.columns().has("status")) {
                return null;
            }

            StateMachine machine = projected.stateMachine();
            List<Object> admits = new ArrayList<>();
            for (StateMachine.Admit admit : machine.admits()) {
                Command command = projected.command(admit.command());
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("command", admit.command());
                entry.put("from", admit.from());
                entry.put("when", admit.when());
                entry.put(
                        "to",
                        command == null || command.primaryEvent() == null
                                ? null
                                : machine.transitionTarget(command.primaryEvent()));
                admits.add(entry);
            }

            List<Object> states = new ArrayList<>();
            for (StateMachine.State state : machine.states()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("name", state.name());
                entry.put("final", state.isFinal());
                states.add(entry);
            }

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("statusColumn", "status");
            entry.put("initial", machine.initial());
            entry.put("states", states);
            entry.put("admits", admits);
            return entry;
        }
    }
}
