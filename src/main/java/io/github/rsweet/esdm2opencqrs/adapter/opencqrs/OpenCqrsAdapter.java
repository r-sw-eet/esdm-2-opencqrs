package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.Adapter;
import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelException;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.feel.Mapping;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.BoundedContext;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Feature;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Lifecycle;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import io.github.rsweet.esdm2opencqrs.model.Policy;
import io.github.rsweet.esdm2opencqrs.model.Query;
import io.github.rsweet.esdm2opencqrs.model.Raw;
import io.github.rsweet.esdm2opencqrs.model.ReadModel;
import io.github.rsweet.esdm2opencqrs.model.StateMachine;
import io.github.rsweet.esdm2opencqrs.support.Str;
import java.util.ArrayList;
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
        return "opencqrs";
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
        project.add(".env.example", envExample());
        project.add("README.md", readme(appName, model.domain()));
        project.add("src/main/resources/application.properties", applicationProperties(appName));
        project.add("src/main/resources/bpmn.xml", bpmnSource);
        project.add("src/main/resources/catalog.json", Json.write(Catalog.of(model)));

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
        project.add(
                Naming.sourcePath(basePackage + ".support", "MalformedSubject"),
                Bootstrap.malformedSubject(basePackage));
        project.add(Naming.sourcePath(basePackage + ".support", "Guards"), Bootstrap.guards(basePackage));
        project.add(Naming.sourcePath(basePackage + ".dev", "DevController"), devController(basePackage));
        project.add(Naming.sourcePath(basePackage + ".config", "HealthController"), healthController(basePackage));
        emitRuntime(project, basePackage, "Write", "Reaction", "Registry", "Cursor", "Subscription", "Roles",
                "RuntimeConfiguration", "Worker", "Ops", "Errors", "Rows", "RowPositions", "Dyn", "Text", "QueryEngine", "MongoStore",
                "Telemetry", "TelemetryFilter");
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
                emitHandlers(project, basePackage, aggregate);
                emitCommandController(project, basePackage, context, aggregate);
            }
            for (ReadModel readModel : context.readModels()) {
                emitRow(project, basePackage, context, readModel);
                emitRepository(project, basePackage, context, readModel);
                emitProjector(project, basePackage, context, readModel);
                emitQueryController(project, basePackage, context, readModel);
            }
        }

        emitPolicies(project, basePackage, model);
        BoundaryEmitter.emit(project, model, basePackage, Runtime.source("BoundaryGuard" + storeTemplate(), basePackage));
        ProcessManagerEmitter.emit(project, model, basePackage);
        ExternalEmitter.emit(project, model, basePackage, wiring);
        emitTests(project, basePackage, model);
        // Last: what a reaction treats as a refusal is read from the error handlers emitted above.
        project.add(
                Naming.sourcePath(basePackage + ".support", "Failure"),
                Runtime.failure(basePackage, project.files()));
        ModulesEmitter.emit(project, model, basePackage, name(), storeTemplate().equals("Postgres"));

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

    protected String envExample() {
        return Bootstrap.envExample();
    }

    protected String readme(String appName, String domain) {
        return Bootstrap.readme(appName, domain);
    }

    protected String applicationProperties(String appName) {
        return Bootstrap.applicationProperties(appName);
    }

    /** The 0004 event window reads the raw store, so it is store-specific. */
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
            // A create that names its own id: every caller (HTTP, policy, process manager) is refused alike.
            boolean namesItsId = command.lifecycle() == Lifecycle.CREATE
                    && command.data().has(aggregate.identityField())
                    && JavaTypes.of(identityField(aggregate).jsonType()).equals("String");
            if (namesItsId) {
                lines.add("import " + basePackage + ".support.Write;");
            }
            lines.add("import com.opencqrs.framework.command.Command;");
            lines.add("");
            lines.add("public record " + type + "(" + components(fields) + ") implements Command {");
            lines.add("");
            List<Field> defaulted = fields.stream()
                    .filter(f -> f.hasDefault() && f.defaultValue() != null && command.data().has(f.name()))
                    .toList();
            if (!defaulted.isEmpty() || namesItsId) {
                lines.add("    public " + type + " {");
                if (namesItsId) {
                    lines.add("        Write.assertSafeId(" + Naming.memberName(aggregate.identityField()) + ");");
                }
                // A field left out of the input takes its schema default, from any caller.
                for (Field field : defaulted) {
                    String name = Naming.memberName(field.name());
                    lines.add("        " + name + " = " + name + " == null ? " + JavaTypes.defaultLiteral(field) + " : " + name + ";");
                }
                lines.add("    }");
                lines.add("");
            }
            lines.add("    @Override");
            lines.add("    public String getSubject() {");
            lines.add("        return \"/" + aggregate.name() + "/\" + " + Naming.memberName(aggregate.identityField())
                    + ";");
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
            project.add(Naming.sourcePath(commandPackage, type), file(lines));
        }
    }

    private void emitState(GeneratedProject project, String basePackage, Aggregate aggregate) {
        String writePackage = writePackage(basePackage, aggregate);
        String type = stateType(aggregate);

        List<String> components = new ArrayList<>();
        for (Field field : aggregate.state().fields()) {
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

    private void emitHandlers(GeneratedProject project, String basePackage, Aggregate aggregate) {
        String writePackage = writePackage(basePackage, aggregate);
        String stateType = stateType(aggregate);
        String type = Naming.typeName(aggregate.name()) + "Handlers";
        StateMachine machine = aggregate.stateMachine();
        boolean needsGuard = false;

        List<String> body = new ArrayList<>();
        for (Command command : aggregate.commands()) {
            String commandType = Naming.typeName(command.name()) + "Command";
            boolean isCreate = command.lifecycle() == Lifecycle.CREATE;
            StateMachine.Admit admit = machine == null ? null : machine.admitFor(command.name());

            List<String> parameters = new ArrayList<>();
            if (!isCreate) {
                parameters.add(stateType + " state");
            }
            parameters.add(commandType + " command");
            parameters.add("Map<String, ?> metaData");
            parameters.add("CommandEventPublisher<" + stateType + "> publisher");

            body.add("    @CommandHandling");
            body.add("    public " + JavaTypes.of(identityField(aggregate).jsonType()) + " decide"
                    + Naming.typeName(command.name()) + "(");
            body.add("            " + String.join(", ", parameters) + ") {");

            if (!isCreate && (admit == null || admit.from().isEmpty())) {
                body.add("        if (state == null) {");
                body.add("            throw new IllegalTransitionException(" + Q.string(command.name()) + ", \"undefined\");");
                body.add("        }");
            }
            if (admit != null && !admit.from().isEmpty()) {
                String from = admit.from().stream().map(Q::string).collect(Collectors.joining(", "));
                body.add("        admit(" + Q.string(command.name()) + ", state, java.util.Set.of(" + from + "));");
            }
            if (admit != null && admit.when() != null && !admit.when().isEmpty()) {
                needsGuard = true;
                body.add("        if (state == null || !(" + compileGuard(admit.when(), basePackage) + ")) {");
                body.add("            throw new GuardViolationException(" + Q.string(command.name()) + ", "
                        + Q.string(admit.when()) + ");");
                body.add("        }");
            }

            List<Event> checked = checkedEvents(aggregate, command);
            for (String eventName : command.publishes()) {
                Event event = aggregate.event(eventName);
                if (event == null || !checked.isEmpty()) {
                    continue;
                }
                body.add("        publisher.publish(new " + Naming.typeName(event.name()) + "Event("
                        + eventArguments(aggregate, command, event, isCreate) + "), metaData);");
            }
            if (!checked.isEmpty()) {
                // 0007: the boundary sees the new events before they are appended.
                List<String> items = new ArrayList<>();
                for (Event event : checked) {
                    String variable = Naming.memberName(event.name()) + "Event";
                    body.add("        " + Naming.typeName(event.name()) + "Event " + variable + " = new "
                            + Naming.typeName(event.name()) + "Event(" + eventArguments(aggregate, command, event, isCreate)
                            + ");");
                    List<String> fields = new ArrayList<>();
                    for (Field field : event.data().fields()) {
                        fields.add(Q.string(field.name()) + ", " + variable + "." + Naming.memberName(field.name()) + "()");
                    }
                    items.add(basePackage + ".support.Boundaries.item(" + Q.string(event.boundedContext()) + ", "
                            + Q.string(event.aggregate()) + ", " + Q.string(event.name())
                            + (fields.isEmpty() ? "" : ", " + String.join(", ", fields)) + ")");
                }
                body.add("        java.util.List<com.opencqrs.esdb.client.Precondition> guards = " + basePackage
                        + ".support.Boundaries.check(" + Q.string(command.name())
                        + ", java.util.List.of(" + String.join(", ", items) + "));");
                // The guards travel with the first event; the router appends all captured events as one write.
                boolean first = true;
                for (Event event : checked) {
                    body.add("        publisher.publish(" + Naming.memberName(event.name()) + "Event, metaData"
                            + (first ? ", guards" : "") + ");");
                    first = false;
                }
            }

            body.add("        return command." + Naming.memberName(aggregate.identityField()) + "();");
            body.add("    }");
            body.add("");
        }

        for (Event event : aggregate.events()) {
            body.add("    @StateRebuilding");
            body.add("    public " + stateType + " evolve(" + Naming.typeName(event.name()) + "Event event, " + stateType + " state) {");
            body.add("        return new " + stateType + "(" + stateArguments(aggregate, event) + ");");
            body.add("    }");
            body.add("");
        }
        body.add("    /** The state the subject's events fold into, oldest first; null before the first. */");
        body.add("    public " + stateType + " fold(java.util.List<?> events) {");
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
        lines.add("import " + basePackage + ".support.IllegalTransitionException;");
        if (needsGuard) {
            lines.add("import " + basePackage + ".support.GuardViolationException;");
        }
        lines.add("import com.opencqrs.framework.command.CommandEventPublisher;");
        lines.add("import com.opencqrs.framework.command.CommandHandlerConfiguration;");
        lines.add("import com.opencqrs.framework.command.CommandHandling;");
        lines.add("import com.opencqrs.framework.command.StateRebuilding;");
        lines.add("import java.util.Map;");
        lines.add("");
        lines.add("/** Decide (command handling) and evolve (state rebuilding) for the {@code " + aggregate.name()
                + "} aggregate. */");
        lines.add("@CommandHandlerConfiguration");
        lines.add("public class " + type + " {");
        lines.add("");
        lines.addAll(body);
        lines.add("}");

        project.add(Naming.sourcePath(writePackage, type), file(lines));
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
        for (Command command : aggregate.commands()) {
            lines.add("import " + writePackage + ".commands." + Naming.typeName(command.name()) + "Command;");
        }
        lines.add("import " + basePackage + ".support.IllegalTransitionException;");
        lines.add("import " + basePackage + ".support.EventSchemas;");
        lines.add("import " + basePackage + ".support.MalformedSubject;");
        lines.add("import " + basePackage + ".support.Telemetry;");
        lines.add("import " + basePackage + ".support.Write;");
        lines.add("import java.util.Map;");
        lines.add("import java.util.UUID;");
        lines.add("import org.springframework.web.bind.annotation.PostMapping;");
        lines.add("import org.springframework.web.bind.annotation.RequestBody;");
        lines.add("import org.springframework.web.bind.annotation.RequestHeader;");
        lines.add("import org.springframework.web.bind.annotation.RequestMapping;");
        lines.add("import org.springframework.web.bind.annotation.RestController;");
        lines.add("");
        lines.add("@RestController");
        lines.add("@RequestMapping(\"/" + context.name() + "\")");
        lines.add("public class " + type + " {");
        lines.add("");
        lines.add("    private static final String CORRELATION_HEADER = \"X-Correlation-ID\";");
        lines.add("");
        lines.add("    private final " + Naming.typeName(aggregate.name()) + "Commands commands;");
        lines.add("");
        lines.add("    public " + type + "(" + Naming.typeName(aggregate.name()) + "Commands commands) {");
        lines.add("        this.commands = commands;");
        lines.add("    }");
        lines.add("");

        for (Command command : aggregate.commands()) {
            String inputType = Naming.typeName(command.name()) + "Input";
            lines.add("    public record " + inputType + "(" + components(command.data().fields()) + ") {}");
            lines.add("");
        }

        for (Command command : aggregate.commands()) {
            String commandType = Naming.typeName(command.name()) + "Command";
            String inputType = Naming.typeName(command.name()) + "Input";
            String identityType = JavaTypes.of(identityField(aggregate).jsonType());
            String routedType = Q.string(commandType(command));

            lines.add("    @PostMapping(\"/" + command.name() + "\")");
            lines.add("    public Map<String, Object> " + Naming.memberName(command.name()) + "(");
            // Only a body that is not JSON is refused here; the input check belongs to the routed command (blueprint R3-6).
            lines.add("            @RequestBody Object body,");
            lines.add("            @RequestHeader(name = CORRELATION_HEADER, required = false) String correlationId) {");
            lines.add("        Map<String, Object> meta = metaData(correlationId);");
            lines.add("        return Telemetry.route(Telemetry.COMMAND_ROUTER, " + routedType + ", String.valueOf(meta.get(\"correlationid\")), () -> {");
            lines.add("            " + inputType + " input = EventSchemas.input(" + routedType + ", body, " + inputType + ".class);");
            lines.add("            " + identityType + " id;");
            lines.add("            try {");
            // Built once: a lost race re-decides on the same command, so a minted id stays the same.
            lines.add("                " + commandType + " toSend = new " + commandType + "("
                    + commandArguments(aggregate, command) + ");");
            lines.add("                id = commands.run" + Naming.typeName(command.name()) + "(toSend, meta);");
            lines.add("            } catch (RuntimeException failure) {");
            lines.add("                if (MalformedSubject.refused(failure)) {");
            lines.add("                    // No aggregate can live under a subject the store refuses: answered like an unknown id.");
            lines.add("                    throw new IllegalTransitionException(" + Q.string(command.name()) + ", \"undefined\");");
            lines.add("                }");
            lines.add("                throw failure;");
            lines.add("            }");
            lines.add("            return Map.<String, Object>of(\"id\", id);");
            lines.add("        }, answer -> false);");
            lines.add("    }");
            lines.add("");
        }

        lines.add("    private static Map<String, Object> metaData(String correlationId) {");
        lines.add("        String id = correlationId != null ? correlationId : Telemetry.correlationId();");
        lines.add("        return Map.of(\"correlationid\", id != null ? id : UUID.randomUUID().toString());");
        lines.add("    }");
        lines.add("}");

        project.add(Naming.sourcePath(writePackage, type), file(lines));
        emitAggregateCommands(project, basePackage, aggregate);
    }

    /** Every command of one aggregate through the decide-and-append loop: what controllers call. */
    private void emitAggregateCommands(GeneratedProject project, String basePackage, Aggregate aggregate) {
        String writePackage = writePackage(basePackage, aggregate);
        String type = Naming.typeName(aggregate.name()) + "Commands";
        String identityType = JavaTypes.of(identityField(aggregate).jsonType());
        List<String> lines = new ArrayList<>();
        lines.add("package " + writePackage + ";");
        lines.add("");
        for (Command command : aggregate.commands()) {
            lines.add("import " + writePackage + ".commands." + Naming.typeName(command.name()) + "Command;");
        }
        lines.add("import " + basePackage + ".support.Write;");
        lines.add("import com.opencqrs.framework.command.CommandRouter;");
        lines.add("import java.util.Map;");
        lines.add("import org.springframework.stereotype.Component;");
        lines.add("");
        lines.add("/** Runs the {@code " + aggregate.name() + "} commands: decide on a version, append, and decide again on a lost race. */");
        lines.add("@Component");
        lines.add("public class " + type + " {");
        lines.add("");
        lines.add("    private final CommandRouter commandRouter;");
        lines.add("");
        lines.add("    public " + type + "(CommandRouter commandRouter) {");
        lines.add("        this.commandRouter = commandRouter;");
        lines.add("    }");
        for (Command command : aggregate.commands()) {
            lines.add("");
            lines.add("    public " + identityType + " run" + Naming.typeName(command.name()) + "(" + Naming.typeName(command.name())
                    + "Command toSend, Map<String, ?> meta) {");
            lines.add("        return " + BoundaryEmitter.decided(basePackage, model, aggregate, command, "commandRouter.send(toSend, meta)") + ";");
            lines.add("    }");
        }
        lines.add("}");
        project.add(Naming.sourcePath(writePackage, type), file(lines));
    }

    // ---- read side ---------------------------------------------------------

    private void emitRow(GeneratedProject project, String basePackage, BoundedContext context, ReadModel readModel) {
        String readPackage = readPackage(basePackage, context, readModel);
        String type = Naming.typeName(readModel.name()) + "Row";
        String primaryKey = primaryKey(readModel);

        List<String> components = new ArrayList<>();
        for (Field column : readModel.columns().fields()) {
            String prefix = column.name().equals(primaryKey) ? "@Id " : "";
            components.add(prefix + JavaTypes.of(column.jsonType()) + " " + Naming.memberName(column.name()));
        }

        List<String> lines = new ArrayList<>();
        lines.add("package " + readPackage + ";");
        lines.add("");
        lines.add("import org.springframework.data.annotation.Id;");
        lines.add("import org.springframework.data.mongodb.core.mapping.Document;");
        lines.add("");
        lines.add("/** Row keys must match the {@code columns[].name} of the {@code " + readModel.name()
                + "} read model in the 0004 catalog. */");
        lines.add("@Document(collection = \"" + Naming.collection(readModel.name()) + "\")");
        lines.add("public record " + type + "(" + String.join(", ", components) + ") {}");
        project.add(Naming.sourcePath(readPackage, type), file(lines));
    }

    private void emitRepository(
            GeneratedProject project, String basePackage, BoundedContext context, ReadModel readModel) {
        String readPackage = readPackage(basePackage, context, readModel);
        String type = Naming.typeName(readModel.name()) + "Repository";
        String rowType = Naming.typeName(readModel.name()) + "Row";
        String keyType = JavaTypes.of(columnType(readModel, primaryKey(readModel)));

        List<String> lines = new ArrayList<>();
        lines.add("package " + readPackage + ";");
        lines.add("");
        lines.add("import org.springframework.data.mongodb.repository.MongoRepository;");
        lines.add("");
        lines.add("public interface " + type + " extends MongoRepository<" + rowType + ", " + keyType + "> {}");
        project.add(Naming.sourcePath(readPackage, type), file(lines));
    }

    private void emitProjector(
            GeneratedProject project, String basePackage, BoundedContext context, ReadModel readModel) {
        List<Event> events = projectedEvents(context, readModel);
        if (events.isEmpty()) {
            return;
        }
        String readPackage = readPackage(basePackage, context, readModel);
        String type = Naming.typeName(readModel.name()) + "Projector";
        String rowType = Naming.typeName(readModel.name()) + "Row";
        Event anchor = anchorEvent(events);
        String primaryKey = primaryKey(readModel);

        List<String> lines = new ArrayList<>();
        lines.add("package " + readPackage + ";");
        lines.add("");
        for (Event event : events) {
            lines.add("import " + basePackage + ".write." + Naming.packageSegment(event.boundedContext()) + "."
                    + Naming.packageSegment(event.aggregate()) + ".events." + Naming.typeName(event.name())
                    + "Event;");
        }
        lines.add("import " + basePackage + ".support.Rows;");
        lines.add("import " + basePackage + ".support.Subscription;");
        lines.add("import org.springframework.data.mongodb.core.MongoTemplate;");
        lines.add("import java.util.Map;");
        lines.add("import org.springframework.stereotype.Component;");
        lines.add("");
        lines.add("/** Projection {@code " + readModel.name() + "}: rows apply side by side, one row's events in stream order. */");
        lines.add("@Component");
        lines.add("public class " + type + " implements Subscription.Definition {");
        lines.add("");
        lines.add("    public static final String ID = " + Q.string(Naming.projectionId(readModel.name())) + ";");
        lines.add("");
        lines.add("    static final Map<String, Class<?>> TYPES = Map.ofEntries(");
        List<String> entries = new ArrayList<>();
        for (Event event : events) {
            entries.add("            Map.entry(" + Q.string(event.type()) + ", " + Naming.typeName(event.name()) + "Event.class)");
        }
        lines.add(String.join(",\n", entries) + ");");
        lines.add("");
        lines.add("    private final Rows<" + rowType + "> rows;");
        lines.add("");
        lines.add("    public " + type + "(MongoTemplate mongo) {");
        lines.add("        this.rows = new Rows<>(mongo, " + rowType + ".class"
                + (keepsVocabulary(context, readModel)
                        ? ", " + Naming.typeName(readModel.name()) + "SearchWords.vocabulary(mongo)::write"
                        : "")
                + ");");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public String id() {");
        lines.add("        return ID;");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public String formerId() {");
        lines.add("        return " + Q.string(readModel.name()) + ";");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public Subscription.Start start() {");
        lines.add("        return Subscription.Start.BEGINNING;");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public Map<String, Class<?>> types() {");
        lines.add("        return TYPES;");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public Object key(Object event, Subscription.Event raw) {");
        lines.add("        return key" + Naming.typeName(readModel.name()) + "(event);");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public void handle(Object event, Subscription.Event raw) {");
        lines.add("        Rows.at(raw.position(), () -> project" + Naming.typeName(readModel.name()) + "(event));");
        lines.add("    }");
        lines.add("");
        lines.add("    /** The row an event touches: its lane key. */");
        lines.add("    public static Object key" + Naming.typeName(readModel.name()) + "(Object event) {");
        lines.add("        return switch (event) {");
        for (Event event : events) {
            Aggregate aggregate = aggregateOf(context, event.aggregate());
            String identity = aggregate == null ? primaryKey : aggregate.identityField();
            String key = event.data().has(primaryKey) ? primaryKey : identity;
            lines.add("            case " + Naming.typeName(event.name()) + "Event e -> e." + Naming.memberName(key) + "();");
        }
        lines.add("            default -> null;");
        lines.add("        };");
        lines.add("    }");
        lines.add("");
        lines.add("    public void project" + Naming.typeName(readModel.name()) + "(Object event) {");
        lines.add("        switch (event) {");
        for (Event event : events) {
            lines.add("            case " + Naming.typeName(event.name()) + "Event e -> on" + Naming.typeName(event.name()) + "(e);");
        }
        lines.add("            default -> {}");
        lines.add("        }");
        lines.add("    }");
        lines.add("");

        for (Event event : events) {
            Aggregate aggregate = aggregateOf(context, event.aggregate());
            String identity = aggregate == null ? primaryKey : aggregate.identityField();
            String key = event.data().has(primaryKey) ? primaryKey : identity;
            String keyExpression = "event." + Naming.memberName(key) + "()";

            lines.add("    void on" + Naming.typeName(event.name()) + "(" + Naming.typeName(event.name()) + "Event event) {");
            if (event.equals(anchor)) {
                lines.add("        rows.upsert(new " + rowType + "("
                        + rowArguments(readModel, event, primaryKey, identity, key, null) + "));");
            } else if (event.lifecycle() == Lifecycle.DELETE) {
                lines.add("        rows.delete(" + keyExpression + ");");
            } else {
                lines.add("        rows.find(" + keyExpression + ")");
                lines.add("                .ifPresent(row -> rows.upsert(new " + rowType + "("
                        + rowArguments(readModel, event, primaryKey, identity, key, "row") + ")));");
            }
            lines.add("    }");
            lines.add("");
        }

        lines.add("}");
        project.add(Naming.sourcePath(readPackage, type), file(lines));
    }

    private void emitQueryController(
            GeneratedProject project, String basePackage, BoundedContext context, ReadModel readModel) {
        List<Query> queries = context.queries().stream()
                .filter(query -> query.readModel().equals(readModel.name()))
                .toList();
        if (queries.isEmpty()) {
            return;
        }
        String readPackage = readPackage(basePackage, context, readModel);
        String type = Naming.typeName(readModel.name()) + "QueryController";
        String rowType = Naming.typeName(readModel.name()) + "Row";
        String primaryKey = primaryKey(readModel);
        boolean searchIndex = QueryEmitter.isSearchIndex(readModel);
        // 0008 section 5: every query runs through the engine and answers { items, total }.
        emitRuntime(project, basePackage, "Dyn", "Text", "QueryEngine", "MongoStore");
        boolean vocabulary = keepsVocabulary(context, readModel);
        if (vocabulary) {
            emitRuntime(project, basePackage, "Vocabulary");
        }

        List<String> storedNames = new ArrayList<>();
        for (Field column : readModel.columns().fields()) {
            String stored = column.name().equals(primaryKey) ? "_id" : Naming.memberName(column.name());
            if (!stored.equals(column.name())) {
                storedNames.add("java.util.Map.entry(" + Q.string(column.name()) + ", " + Q.string(stored) + ")");
            }
        }
        java.util.Set<String> indexed = new java.util.LinkedHashSet<>();
        if (searchIndex) {
            indexed.addAll(searchIndexFields(readModel));
        }
        for (String field : QueryEmitter.narrowedFields(queries, readModel, primaryKey)) {
            String stored = field.equals(primaryKey) ? "_id" : Naming.memberName(field);
            if (!stored.equals("_id")) {
                indexed.add(stored);
            }
        }

        List<String> lines = new ArrayList<>();
        lines.add("package " + readPackage + ";");
        lines.add("");
        lines.add("import " + basePackage + ".support.MongoStore;");
        lines.add("import " + basePackage + ".support.Telemetry;");
        lines.add("import " + basePackage + ".support.QueryEngine;");
        lines.add("import java.util.LinkedHashMap;");
        lines.add("import java.util.List;");
        lines.add("import java.util.Map;");
        lines.add("import org.springframework.beans.factory.InitializingBean;");
        lines.add("import org.springframework.data.mongodb.core.MongoTemplate;");
        lines.add("import org.springframework.http.ResponseEntity;");
        lines.add("import org.springframework.util.MultiValueMap;");
        lines.add("import org.springframework.web.bind.annotation.GetMapping;");
        lines.add("import org.springframework.web.bind.annotation.RequestMapping;");
        lines.add("import org.springframework.web.bind.annotation.RequestParam;");
        lines.add("import org.springframework.web.bind.annotation.RestController;");
        lines.add("");
        lines.add("@RestController");
        lines.add("@RequestMapping(\"/" + context.name() + "\")");
        lines.add("public class " + type + " implements InitializingBean {");
        lines.add("");
        for (Query query : queries) {
            lines.add("    private static final QueryEngine.Spec " + Str.constant(query.name()) + " = "
                    + QueryEmitter.spec(query, readModel, primaryKey, basePackage) + ";");
            lines.add("");
        }
        lines.add("    /** Columns whose document field has another name. */");
        lines.add("    static final Map<String, String> STORED = Map.ofEntries(" + String.join(", ", storedNames) + ");");
        lines.add("");
        lines.add("    /** The fields this read model's queries narrow on, indexed at boot. */");
        lines.add("    static final List<String> INDEXED = List.of("
                + String.join(", ", indexed.stream().map(Q::string).toList()) + ");");
        lines.add("");
        Map<String, String> sorted = QueryEmitter.sortedColumns(queries, readModel, primaryKey);
        lines.add("    /** The columns every row keeps a sort copy of, so lists page in the store. */");
        lines.add("    static final Map<String, QueryEngine.Kind> SORTED = " + (sorted.isEmpty()
                ? "Map.of();"
                : "Map.ofEntries(" + String.join(", ", sorted.entrySet().stream()
                        .map(e -> "java.util.Map.entry(" + Q.string(e.getKey()) + ", QueryEngine.Kind." + e.getValue() + ")")
                        .toList()) + ");"));
        lines.add("");
        lines.add("    private final MongoTemplate mongo;");
        lines.add("    private final MongoStore store;");
        lines.add("");
        lines.add("    public " + type + "(MongoTemplate mongo) {");
        lines.add("        this.mongo = mongo;");
        lines.add("        this.store = new MongoStore(mongo.getCollection(mongo.getCollectionName(" + rowType
                + ".class)), STORED, this::decode, SORTED" + (vocabulary
                        ? ", " + Naming.typeName(readModel.name()) + "SearchWords.vocabulary(mongo)::words"
                        : "") + ");");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public void afterPropertiesSet() {");
        lines.add("        var collection = mongo.getCollection(mongo.getCollectionName(" + rowType + ".class));");
        lines.add("        MongoStore.ensureIndexes(collection, INDEXED);");
        if (!sorted.isEmpty()) {
            lines.add("        MongoStore.backfillSortCopies(collection, SORTED, this::decode);");
        }
        if (searchIndex) {
            lines.add("        MongoStore.reindex(collection, document -> QueryEngine.words("
                    + Naming.typeName(readModel.name()) + "SearchWords.SEARCH, decode(document)));");
        }
        if (vocabulary) {
            // Before the worker's projections write: the roles start them only once every bean is set.
            lines.add("        " + Naming.typeName(readModel.name()) + "SearchWords.vocabulary(mongo).reconcile();");
        }
        lines.add("    }");
        lines.add("");

        for (Query query : queries) {
            lines.add("    @GetMapping(\"/" + query.name() + "\")");
            lines.add("    public ResponseEntity<Object> " + Naming.memberName(query.name())
                    + "(@RequestParam MultiValueMap<String, String> request) {");
            // A refused parameter is a routing error of the query, as a thrown one is.
            lines.add("        QueryEngine.Result result = Telemetry.route(Telemetry.QUERY_ROUTER, "
                    + Q.string(context.domain() + "." + context.name() + "." + query.name()) + ", Telemetry.correlationId(),");
            lines.add("                () -> QueryEngine.run(" + Str.constant(query.name()) + ", request, store), answer -> answer.status() >= 400);");
            lines.add("        return ResponseEntity.status(result.status()).body(result.body());");
            lines.add("    }");
            lines.add("");
        }

        lines.add("    private Map<String, Object> decode(org.bson.Document document) {");
        lines.add("        return row(mongo.getConverter().read(" + rowType + ".class, document));");
        lines.add("    }");
        lines.add("");
        lines.add("    /** A row as the engine reads it, keyed like the catalog columns. */");
        lines.add("    static Map<String, Object> row(" + rowType + " row) {");
        lines.add("        Map<String, Object> map = new LinkedHashMap<>();");
        for (Field column : readModel.columns().fields()) {
            lines.add("        map.put(" + Q.string(column.name()) + ", row." + Naming.memberName(column.name()) + "());");
        }
        lines.add("        return map;");
        lines.add("    }");
        lines.add("}");
        project.add(Naming.sourcePath(readPackage, type), file(lines));

        if (searchIndex) {
            emitSearchWords(project, basePackage, readPackage, readModel);
        }
        if (!sorted.isEmpty()) {
            emitSortCopies(project, basePackage, readPackage, readModel);
        }
    }

    /** Every saved row carries the sort copies of its sorted columns, so the store orders a list as the app does. */
    private void emitSortCopies(GeneratedProject project, String basePackage, String readPackage, ReadModel readModel) {
        String type = Naming.typeName(readModel.name()) + "SortCopies";
        String rowType = Naming.typeName(readModel.name()) + "Row";
        String controller = Naming.typeName(readModel.name()) + "QueryController";
        List<String> lines = new ArrayList<>();
        lines.add("package " + readPackage + ";");
        lines.add("");
        lines.add("import " + basePackage + ".support.MongoStore;");
        lines.add("import org.bson.Document;");
        lines.add("import org.springframework.data.mongodb.core.mapping.event.BeforeSaveCallback;");
        lines.add("import org.springframework.stereotype.Component;");
        lines.add("");
        lines.add("/** Stores the sort copies of each {@code " + readModel.name() + "} row beside it. */");
        lines.add("@Component");
        lines.add("public class " + type + " implements BeforeSaveCallback<" + rowType + "> {");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public " + rowType + " onBeforeSave(" + rowType + " row, Document document, String collection) {");
        lines.add("        document.put(MongoStore.SORT, MongoStore.sortCopies(" + controller + ".SORTED, " + controller
                + ".row(row)));");
        lines.add("        return row;");
        lines.add("    }");
        lines.add("}");
        project.add(Naming.sourcePath(readPackage, type), file(lines));
    }

    /** A word search index with a query keeps a vocabulary: its words, written with its rows. */
    private static boolean keepsVocabulary(BoundedContext context, ReadModel readModel) {
        return readModel.annotation(QueryEmitter.SEARCH_FIELDS) != null
                && context.queries().stream().anyMatch(query -> query.readModel().equals(readModel.name()));
    }

    /** The word fields of a search index: first spellings of the search and prefix-cut fields, second ones of the search fields. */
    private static List<String> searchIndexFields(ReadModel readModel) {
        List<String> fields = new ArrayList<>();
        List<String> searchFields = QueryEmitter.split(readModel.annotation(QueryEmitter.SEARCH_FIELDS)).stream()
                .map(entry -> entry.split("\\^")[0].trim())
                .toList();
        String prefixes = readModel.annotation("esdm-extensions.io/search-prefixes");
        List<String> cutFields = new ArrayList<>();
        if (prefixes != null && prefixes.trim().startsWith("branches")) {
            int colon = prefixes.indexOf(':');
            cutFields.addAll(colon < 0 ? List.of("branchTitles") : QueryEmitter.split(prefixes.substring(colon + 1)));
        }
        boolean second = !"off".equals(readModel.annotation("esdm-extensions.io/search-second-spelling") == null
                ? "on"
                : readModel.annotation("esdm-extensions.io/search-second-spelling").trim());
        java.util.Set<String> first = new java.util.LinkedHashSet<>(searchFields);
        first.addAll(cutFields);
        first.forEach(field -> fields.add("_words." + field));
        if (second) {
            searchFields.forEach(field -> fields.add("_second." + field));
        }
        return fields;
    }

    /** 0009: every saved row of a search index carries its words, so a search narrows inside the store. */
    private void emitSearchWords(GeneratedProject project, String basePackage, String readPackage, ReadModel readModel) {
        String type = Naming.typeName(readModel.name()) + "SearchWords";
        String rowType = Naming.typeName(readModel.name()) + "Row";
        List<String> lines = new ArrayList<>();
        lines.add("package " + readPackage + ";");
        lines.add("");
        lines.add("import " + basePackage + ".support.QueryEngine;");
        if (readModel.annotation(QueryEmitter.SEARCH_FIELDS) != null) {
            lines.add("import " + basePackage + ".support.Vocabulary;");
        }
        lines.add("import org.bson.Document;");
        if (readModel.annotation(QueryEmitter.SEARCH_FIELDS) != null) {
            lines.add("import org.springframework.data.mongodb.core.MongoTemplate;");
        }
        lines.add("import org.springframework.data.mongodb.core.mapping.event.BeforeSaveCallback;");
        lines.add("import org.springframework.stereotype.Component;");
        lines.add("");
        lines.add("/** Stores the words of each {@code " + readModel.name() + "} row beside it, as the search reads them. */");
        lines.add("@Component");
        lines.add("public class " + type + " implements BeforeSaveCallback<" + rowType + "> {");
        lines.add("");
        lines.add("    static final QueryEngine.Search SEARCH = " + QueryEmitter.search(readModel) + ";");
        lines.add("");
        if (readModel.annotation(QueryEmitter.SEARCH_FIELDS) != null) {
            lines.add("    /** The words the rows of the index hold, in {@code <collection>_vocabulary}. */");
            lines.add("    static Vocabulary vocabulary(MongoTemplate mongo) {");
            lines.add("        return Vocabulary.of(mongo, mongo.getCollectionName(" + rowType + ".class), SEARCH);");
            lines.add("    }");
            lines.add("");
        }
        lines.add("    @Override");
        lines.add("    public " + rowType + " onBeforeSave(" + rowType + " row, Document document, String collection) {");
        lines.add("        document.putAll(QueryEngine.words(SEARCH, " + Naming.typeName(readModel.name())
                + "QueryController.row(row)));");
        lines.add("        return row;");
        lines.add("    }");
        lines.add("}");
        project.add(Naming.sourcePath(readPackage, type), file(lines));
    }

    /** Adds runtime support classes once, however many emitters ask for them. */
    static void emitRuntime(GeneratedProject project, String basePackage, String... names) {
        for (String name : names) {
            String path = Naming.sourcePath(basePackage + ".support", name);
            if (!project.files().containsKey(path)) {
                project.add(path, Runtime.source(name, basePackage));
            }
        }
    }

    // ---- policies ----------------------------------------------------------

    private void emitPolicies(GeneratedProject project, String basePackage, Model model) {
        String policyPackage = basePackage + ".policies";
        for (Policy policy : model.policies()) {
            Aggregate handleAggregate = model.aggregate(policy.handleContext(), policy.handleAggregate());
            Aggregate emitAggregate = model.aggregate(policy.emitContext(), policy.emitAggregate());
            if (handleAggregate == null || emitAggregate == null) {
                continue;
            }
            Event event = handleAggregate.event(policy.handleEvent());
            Command command = emitAggregate.command(policy.emitCommand());
            if (event == null || command == null) {
                continue;
            }

            String type = Naming.typeName(policy.name()) + "Policy";
            String eventType = Naming.typeName(event.name()) + "Event";
            String commandType = Naming.typeName(command.name()) + "Command";

            // A declared mapping (proposal 0005) wins per field; everything it leaves out falls back
            // to the convention below, which is what that proposal documents as the default.
            Map<String, FeelNode> mapping = policy.mapping().isEmpty()
                    ? Map.of()
                    : Mapping.parse(policy.mapping());

            // The emitted command's "<handled aggregate>Id" field carries the handled event's identity;
            // the reacting aggregate's own id is minted here, the way a create controller would.
            String crossReference = Naming.memberName(policy.handleAggregate() + "-id");
            boolean mintsTarget = false;
            List<String> arguments = new ArrayList<>();
            for (Field field : commandFields(emitAggregate, command)) {
                FeelNode assigned = mapping.get(field.name());
                if (assigned != null) {
                    arguments.add(FeelJava.compile(assigned, basePackage, "event"));
                } else if (Naming.memberName(field.name()).equals(crossReference)) {
                    arguments.add("event." + Naming.memberName(handleAggregate.identityField()) + "()");
                } else if (field.name().equals(emitAggregate.identityField())
                        && !command.data().has(field.name())) {
                    // Derived from the event, so a retried reaction targets the same new subject.
                    mintsTarget = true;
                    arguments.add("Reaction.mintedId(Reaction.causationId(ID, raw.id(), 0))");
                } else if (event.data().has(field.name())) {
                    arguments.add("event." + Naming.memberName(field.name()) + "()");
                } else {
                    arguments.add(JavaTypes.defaultLiteral(field));
                }
            }

            List<String> lines = new ArrayList<>();
            lines.add("package " + policyPackage + ";");
            lines.add("");
            lines.add("import " + basePackage + ".write." + Naming.packageSegment(event.boundedContext()) + "."
                    + Naming.packageSegment(event.aggregate()) + ".events." + eventType + ";");
            lines.add("import " + basePackage + ".write." + Naming.packageSegment(command.boundedContext()) + "."
                    + Naming.packageSegment(command.aggregate()) + ".commands." + commandType + ";");
            String on = "on" + Naming.typeName(policy.name());
            String key = "key" + Naming.typeName(policy.name());
            lines.add("import " + basePackage + ".support.Failure;");
            lines.add("import " + basePackage + ".support.Reaction;");
            lines.add("import " + basePackage + ".support.Store;");
            lines.add("import " + basePackage + ".support.Subscription;");
            lines.add("import " + basePackage + ".support.Write;");
            lines.add("import com.opencqrs.framework.command.CommandRouter;");
            lines.add("import java.util.Map;");
            lines.add("import java.util.function.Consumer;");
            lines.add("import org.slf4j.Logger;");
            lines.add("import org.slf4j.LoggerFactory;");
            lines.add("import org.springframework.stereotype.Component;");
            lines.add("");
            lines.add("/** Reaction (ESDM policy): {@code " + policy.handleEvent() + "} triggers {@code "
                    + policy.emitCommand() + "}. */");
            lines.add("@Component");
            lines.add("public class " + type + " implements Subscription.Definition {");
            lines.add("");
            lines.add("    public static final String ID = " + Q.string(Naming.policyId(policy.name())) + ";");
            lines.add("");
            lines.add("    private static final Logger log = LoggerFactory.getLogger(" + type + ".class);");
            lines.add("");
            lines.add("    private final CommandRouter commandRouter;");
            lines.add("    private final Store store;");
            lines.add("");
            lines.add("    public " + type + "(CommandRouter commandRouter, Store store) {");
            lines.add("        this.commandRouter = commandRouter;");
            lines.add("        this.store = store;");
            lines.add("    }");
            lines.add("");
            lines.add("    @Override");
            lines.add("    public String id() {");
            lines.add("        return ID;");
            lines.add("    }");
            lines.add("");
            lines.add("    @Override");
            lines.add("    public String formerId() {");
            lines.add("        return " + Q.string(policy.name()) + ";");
            lines.add("    }");
            lines.add("");
            lines.add("    @Override");
            lines.add("    public Subscription.Start start() {");
            lines.add("        return Subscription.Start.END;");
            lines.add("    }");
            lines.add("");
            lines.add("    @Override");
            lines.add("    public Map<String, Class<?>> types() {");
            lines.add("        return Map.of(" + Q.string(event.type()) + ", " + eventType + ".class);");
            lines.add("    }");
            lines.add("");
            lines.add("    @Override");
            lines.add("    public Object key(Object event, Subscription.Event raw) {");
            lines.add("        return " + key + "((" + eventType + ") event, raw);");
            lines.add("    }");
            lines.add("");
            lines.add("    @Override");
            lines.add("    public void handle(Object event, Subscription.Event raw) {");
            lines.add("        " + on + "((" + eventType + ") event, raw);");
            lines.add("    }");
            lines.add("");
            // 1002 section 9: reactions on one target keep their stream order, whichever subject raised them.
            lines.add("    /** The lane of a reaction: " + (mintsTarget
                    ? "each event mints a subject of its own, so only one source's events keep their order."
                    : "the subject the command acts on, not the one that raised the event.") + " */");
            lines.add("    public Object " + key + "(" + eventType + " event, Subscription.Event raw) {");
            lines.add("        " + commandType + " toSend = command(event, raw);");
            lines.add("        return toSend == null ? null : " + (mintsTarget ? "raw.subject()" : "toSend.getSubject()") + ";");
            lines.add("    }");
            lines.add("");
            lines.add("    public void " + on + "(" + eventType + " event, Subscription.Event raw) {");
            lines.add("        " + commandType + " toSend = command(event, raw);");
            lines.add("        if (toSend == null) {");
            lines.add("            return;");
            lines.add("        }");
            lines.add("        String causation = Reaction.causationId(ID, raw.id(), 0);");
            // 1002 section 9: a restart may hand a done event in again; the marker is in the effect's own append.
            lines.add("        Map<String, Object> meta = Map.of(Write.CAUSATION, causation);");
            lines.add("        try {");
            lines.add("            if (Write.replayed(this::events, toSend.getSubject(), causation)) {");
            lines.add("                return;");
            lines.add("            }");
            lines.add("            " + BoundaryEmitter.routed(basePackage, model, emitAggregate, command, "commandRouter.send(toSend, meta)") + ";");
            lines.add("        } catch (RuntimeException e) {");
            // A domain refusal is final; a lost race, a refusal of the command itself or an outage goes back to the subscription.
            lines.add("            refused(e, causation);");
            lines.add("        }");
            lines.add("    }");
            lines.add("");
            lines.add("    // The command the event asks for, or null when it cannot even be built (an id no store addresses).");
            lines.add("    private " + commandType + " command(" + eventType + " event, Subscription.Event raw) {");
            lines.add("        try {");
            lines.add("            return new " + commandType + "(" + String.join(", ", arguments) + ");");
            lines.add("        } catch (RuntimeException e) {");
            lines.add("            refused(e, Reaction.causationId(ID, raw.id(), 0));");
            lines.add("            return null;");
            lines.add("        }");
            lines.add("    }");
            lines.add("");
            lines.add("    private static void refused(RuntimeException e, String commandId) {");
            lines.add("        if (!Failure.domainRefusal(e)) {");
            lines.add("            throw e;");
            lines.add("        }");
            lines.add("        log.error(\"policy " + policy.name() + ": " + policy.emitCommand() + " {} was refused by the domain: {}\", commandId, e.toString());");
            lines.add("    }");
            lines.add("");
            lines.add("    private void events(String subject, Consumer<Map<String, ?>> each) {");
            lines.add("        store.load(subject).forEach(stored -> each.accept(stored.data()));");
            lines.add("    }");
            lines.add("}");

            project.add(Naming.sourcePath(policyPackage, type), file(lines));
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
                    if (admit == null) {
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

    /** Event constructor arguments inside a command handler. */
    private String eventArguments(Aggregate aggregate, Command command, Event event, boolean isCreate) {
        List<String> arguments = new ArrayList<>();
        for (Field field : event.data().fields()) {
            if (command.data().has(field.name()) || field.name().equals(aggregate.identityField())) {
                arguments.add("command." + Naming.memberName(field.name()) + "()");
            } else if (isCreate || !aggregate.state().has(field.name())) {
                arguments.add(JavaTypes.nullLiteral(field));
            } else {
                arguments.add("state." + Naming.memberName(field.name()) + "()");
            }
        }
        return String.join(", ", arguments);
    }

    /** State constructor arguments inside a {@code @StateRebuilding} method. */
    private String stateArguments(Aggregate aggregate, Event event) {
        boolean isCreate = event.lifecycle() == Lifecycle.CREATE;
        List<String> arguments = new ArrayList<>();
        for (Field field : aggregate.state().fields()) {
            if (event.data().has(field.name())) {
                arguments.add("event." + Naming.memberName(field.name()) + "()");
            } else if (isCreate) {
                arguments.add(JavaTypes.nullLiteral(field));
            } else {
                arguments.add("state." + Naming.memberName(field.name()) + "()");
            }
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

    /** Command constructor arguments inside an HTTP controller. */
    private String commandArguments(Aggregate aggregate, Command command) {
        List<String> arguments = new ArrayList<>();
        for (Field field : commandFields(aggregate, command)) {
            if (command.data().has(field.name())) {
                arguments.add("input." + Naming.memberName(field.name()) + "()");
            } else {
                // Server-minted aggregate id for a create command.
                arguments.add("Write.newId()");
            }
        }
        return String.join(", ", arguments);
    }

    /** Read-model row constructor arguments; {@code existing} is the variable holding the current row, if any. */
    private String rowArguments(
            ReadModel readModel, Event event, String primaryKey, String identity, String key, String existing) {
        List<String> arguments = new ArrayList<>();
        for (Field column : readModel.columns().fields()) {
            if (column.name().equals(primaryKey)) {
                arguments.add(existing == null
                        ? "event." + Naming.memberName(key) + "()"
                        : existing + "." + Naming.memberName(column.name()) + "()");
            } else if (event.data().has(column.name())) {
                arguments.add("event." + Naming.memberName(column.name()) + "()");
            } else if (existing != null) {
                arguments.add(existing + "." + Naming.memberName(column.name()) + "()");
            } else if (column.name().equals(identity)) {
                arguments.add("event." + Naming.memberName(identity) + "()");
            } else {
                arguments.add(JavaTypes.nullLiteral(column));
            }
        }
        return String.join(", ", arguments);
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
            } else if (field.name().equals(aggregate.identityField())) {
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

    private String literal(Field field, Object value) {
        return switch (field.jsonType()) {
            case "boolean" -> Boolean.parseBoolean(String.valueOf(value)) ? "true" : "false";
            case "number" -> Double.parseDouble(String.valueOf(value)) + "d";
            case "integer" -> Long.parseLong(String.valueOf(value)) + "L";
            // A collection would otherwise be stringified into "[rush]", which does not compile.
            case "array", "object" -> JavaTypes.defaultLiteral(
                    new Field(field.name(), field.jsonType(), field.required(), value, true, field.identity()));
            default -> Q.string(String.valueOf(value));
        };
    }

    private String compileGuard(String expression, String basePackage) {
        try {
            return FeelJava.compile(Feel.parse(expression), basePackage);
        } catch (FeelException e) {
            throw new IllegalStateException("invalid FEEL guard \"" + expression + "\": " + e.getMessage(), e);
        }
    }

    // ---- model helpers -----------------------------------------------------

    /** Command record components: the aggregate id first, then the modeled data fields. */
    /** The events of a command that a FEEL boundary consults (0007 section 3), all of them when any is. */
    List<Event> checkedEvents(Aggregate aggregate, Command command) {
        if (model == null) {
            return List.of();
        }
        List<Event> events = new ArrayList<>();
        boolean any = false;
        for (String eventName : command.publishes()) {
            Event event = aggregate.event(eventName);
            if (event == null) {
                continue;
            }
            events.add(event);
            any |= !model.boundariesConsulting(event.boundedContext(), event.aggregate(), event.name()).isEmpty();
        }
        return any ? events : List.of();
    }

    static List<Field> commandFields(Aggregate aggregate, Command command) {
        List<Field> fields = new ArrayList<>();
        if (!command.data().has(aggregate.identityField())) {
            fields.add(identityField(aggregate));
        }
        fields.addAll(command.data().fields());
        return fields;
    }

    private static Field identityField(Aggregate aggregate) {
        Field field = aggregate.state().field(aggregate.identityField());
        return field != null ? field : new Field(aggregate.identityField(), "string", true, null, false, true);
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

    private static String columnType(ReadModel readModel, String columnName) {
        Field column = readModel.columns().field(columnName);
        return column == null ? "string" : column.jsonType();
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
    private static Event anchorEvent(List<Event> events) {
        return events.stream()
                .filter(event -> event.lifecycle() == Lifecycle.CREATE)
                .findFirst()
                .orElse(events.isEmpty() ? null : events.get(0));
    }

    private static Aggregate aggregateOf(BoundedContext context, String name) {
        return context.aggregates().stream()
                .filter(aggregate -> aggregate.name().equals(name))
                .findFirst()
                .orElse(null);
    }

    private static String writePackage(String basePackage, Aggregate aggregate) {
        return basePackage + ".write." + Naming.packageSegment(aggregate.boundedContext()) + "."
                + Naming.packageSegment(aggregate.name());
    }

    private static String readPackage(String basePackage, BoundedContext context, ReadModel readModel) {
        return basePackage + ".read." + Naming.packageSegment(context.name()) + "."
                + Naming.packageSegment(readModel.name());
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

    /** The 0004 catalog, built from the model. */
    private static final class Catalog {

        static Map<String, Object> of(Model model) {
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
                    List<Object> params = new ArrayList<>();
                    // 0008 section 5: each parameter with its type, required, default, maximum and enum.
                    for (Map<String, Object> definition : QueryEmitter.parameters(query)) {
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("name", definition.get("name"));
                        entry.put("type", Raw.string(definition.get("type"), "string"));
                        entry.put("required", definition.get("required"));
                        entry.put("default", definition.get("default"));
                        entry.put("maximum", definition.get("maximum"));
                        entry.put("enum", definition.get("enum"));
                        params.add(entry);
                    }
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("name", query.name());
                    entry.put("path", base + "/" + query.name());
                    entry.put("kind", isList(query) ? "list" : "get");
                    entry.put("params", params);
                    entry.put("readModel", query.readModel());
                    entry.put("search", search(query, context.readModel(query.readModel())));
                    queries.add(entry);
                }

                List<Object> readModels = new ArrayList<>();
                for (ReadModel readModel : context.readModels()) {
                    List<Object> columns = new ArrayList<>();
                    for (Field column : readModel.columns().fields()) {
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("name", Naming.memberName(column.name()));
                        entry.put("type", column.jsonType());
                        entry.put("identity", column.identity());
                        columns.add(entry);
                    }

                    String listPath = null;
                    for (Query query : context.queries()) {
                        if (query.readModel().equals(readModel.name()) && isList(query)) {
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
            return catalog;
        }

        private static boolean isList(Query query) {
            return query.resultIsList();
        }

        /** 0009 section 7: the search fields and weights, the settings, the facets and whether near is taken. */
        private static Object search(Query query, ReadModel readModel) {
            if (readModel == null || readModel.annotation(QueryEmitter.SEARCH_FIELDS) == null) {
                return null;
            }
            Map<String, Object> settings = new LinkedHashMap<>();
            readModel.annotations().forEach((key, value) -> {
                if (key.startsWith("esdm-extensions.io/search-") && !key.equals(QueryEmitter.SEARCH_FIELDS)) {
                    settings.put(key.substring("esdm-extensions.io/".length()), value);
                }
            });
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("fields", readModel.annotation(QueryEmitter.SEARCH_FIELDS));
            entry.put("settings", settings);
            entry.put("facets", QueryEmitter.facets(query));
            entry.put("near", Raw.record(query.rawParameters().get("properties")).containsKey("near"));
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
