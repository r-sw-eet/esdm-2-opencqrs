package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.GeneratorVersion;
import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Boundary;
import io.github.rsweet.esdm2opencqrs.model.BoundedContext;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.EventHandler;
import io.github.rsweet.esdm2opencqrs.model.ExternalSystem;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.Policy;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager;
import io.github.rsweet.esdm2opencqrs.model.ReadModel;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Proposal 1001 section 5.1: where each module of the runtime module map lives in the emitted app. */
final class ModulesEmitter {

    static final String FORMAT = "esdm-extensions.io/modules/v1";
    static final String GENERATOR = "esdm-2-opencqrs";
    /** The family blueprint version this generator implements (esdm-extensions blueprint/BLUEPRINT.md). */
    static final String BLUEPRINT = "0.3.1";

    private ModulesEmitter() {}

    static void emit(GeneratedProject project, Model model, String basePackage, String target, boolean postgres) {
        String support = path(basePackage + ".support");
        boolean boundary = project.files().containsKey(support + "Boundaries.java");
        boolean process = model.processManagers().stream().anyMatch(ProcessManager::feel);
        boolean external = project.files().containsKey(support + "External.java");
        boolean search = model.boundedContexts().stream().flatMap(c -> c.readModels().stream())
                .anyMatch(QueryEmitter::isSearchIndex);

        Map<String, Object> modules = new LinkedHashMap<>();
        modules.put("store", module(project, java.util.Arrays.asList(support + "Store.java", support + "Schema.java", support + "Times.java",
                        postgres ? path(basePackage + ".store") + "PostgresEventStoreClient.java" : null,
                        path(basePackage + ".config") + (postgres ? "EventStoreConfiguration.java" : "StoreConfiguration.java")),
                functions("load", "append", "observe", "head", boundary ? "query" : null, "probe", "recent", "classify")));
        modules.put("write", module(project, List.of(support + "Write.java"),
                functions("create", "mutate", boundary ? "mutate_checked" : null, "backoff", "assert_safe_id", "minted_id", "replayed")));
        for (BoundedContext context : model.boundedContexts()) {
            for (Aggregate aggregate : context.aggregates()) {
                String write = path(basePackage + ".write." + Naming.packageSegment(aggregate.boundedContext()) + "."
                        + Naming.packageSegment(aggregate.name()));
                List<String> names = new ArrayList<>(List.of("evolve", "fold", "admit", "subject"));
                for (Command command : aggregate.commands()) {
                    names.add("decide_" + Naming.snake(command.name()));
                    names.add("run_" + Naming.snake(command.name()));
                }
                modules.put("aggregate." + aggregate.name(), module(project,
                        List.of(write + Naming.typeName(aggregate.name()) + "Handlers.java",
                                write + Naming.typeName(aggregate.name()) + "Commands.java"),
                        functions(names.toArray(String[]::new))));
            }
        }
        modules.put("errors", module(project, java.util.Arrays.asList(support + "Errors.java", path(basePackage + ".config") + "ApiExceptionHandler.java",
                        boundary ? support + "Boundaries.java" : null),
                functions("subject_not_pristine", "concurrency_conflict", boundary ? "concurrent_write" : null, "illegal_transition",
                        "guard_violation", boundary ? "invariant_violation" : null, "invalid_id", "invalid_input", "is_transient",
                        "is_refusal", "is_misconfigured", "to_http")));
        modules.put("failure", module(project, List.of(support + "Failure.java"),
                functions("classify", "delay", "handle_or_halt", "value_or_halt", "read_or_halt")));
        modules.put("registry", module(project, List.of(support + "Registry.java"),
                functions("register", "retrying", "passed", "failed", "halt", "halt_process", "retry", "skip", "statuses", "halted",
                        "halted_processes", "degraded")));
        modules.put("cursor", module(project, List.of(support + "Cursor.java"), functions("load", "save", "ensure", "carry_over")));
        modules.put("subscription", module(project, List.of(support + "Subscription.java"),
                functions("run", "window.admit", "window.done", "lanes.queue")));
        modules.put("reaction", module(project, List.of(support + "Reaction.java"), functions("causation_id", "minted_id")));
        for (Policy policy : model.policies()) {
            modules.put("policy." + policy.name(), module(project,
                    List.of(path(basePackage + ".policies") + Naming.typeName(policy.name()) + "Policy.java"),
                    functions("key_" + Naming.snake(policy.name()), "on_" + Naming.snake(policy.name()))));
        }
        List<String> processFiles = new ArrayList<>();
        for (ProcessManager manager : model.processManagers()) {
            processFiles.add(path(basePackage + ".processes") + Naming.typeName(manager.name()) + "ProcessManager.java");
        }
        if (process) {
            processFiles.addAll(List.of(support + "ProcessManager.java", support + "ProcessEngine.java", support + "Registry.java", support + "Ops.java"));
        }
        modules.put("process", module(project, processFiles, process
                ? functions("key", "on_event", "on_timer", "outbox_id", "handle", "commit", "dispatch", "tick", "park",
                        "retry_instance", "skip_instance", "halted_instances")
                : Map.of()));
        for (BoundedContext context : model.boundedContexts()) {
            for (ReadModel readModel : context.readModels()) {
                String read = path(basePackage + ".read." + Naming.packageSegment(context.name()) + "."
                        + Naming.packageSegment(readModel.name()));
                modules.put("projection." + readModel.name(), module(project,
                        List.of(read + Naming.typeName(readModel.name()) + "Projector.java"),
                        functions("key_" + Naming.snake(readModel.name()), "project_" + Naming.snake(readModel.name()))));
            }
        }
        modules.put("rows", module(project, List.of(support + "Rows.java", support + "ReadModels.java", support + "Upgrade.java", support + "MongoStore.java",
                        path(basePackage + ".config") + "ReadStoreConfiguration.java"),
                functions("upsert", "delete", "find", "page", "distinct", search ? "candidates" : null, "ensure_indexes")));
        modules.put("query", module(project, List.of(support + "QueryEngine.java", support + "Text.java", support + "ReadModel.java",
                        support + "Vocabulary.java", support + "Numbers.java"),
                functions("parse_params", "run", "reindex", "words", "sort_copy", search ? "stem" : null,
                        search ? "osa_distance" : null, search ? "distance_m" : null)));
        modules.put("boundary", module(project, List.of(support + "Boundaries.java", support + "BoundaryGuard.java"),
                boundary ? functions("plan", "check", "guard", "refuse") : Map.of()));
        List<String> appFiles = new ArrayList<>(List.of(path(basePackage) + "Application.java", support + "Worker.java", support + "Heartbeat.java", support + "Stop.java", support + "Roles.java", support + "Starting.java",
                path(basePackage + ".config") + "HealthController.java", path(basePackage + ".dev") + "DevController.java",
                support + "Ops.java", support + "Telemetry.java", support + "TelemetryFilter.java", support + "SubscriptionIds.java"));
        if (external) {
            appFiles.add(support + "External.java");
            appFiles.add(path(basePackage + ".external") + "WebhookController.java");
        }
        modules.put("app", module(project, appFiles,
                functions("main", "probe_stores", "health", "health_subscriptions", "dev_catalog", "dev_bpmn", "dev_events",
                        "ops_status", "ops_retry", "ops_skip", "ops_retry_instance", "ops_skip_instance",
                        external ? "send" : null, external ? "run_effects" : null, external ? "signature_ok" : null,
                        external ? "fingerprint" : null, external ? "seen" : null, external ? "remember" : null)));

        Map<String, Object> document = new LinkedHashMap<>();
        document.put("format", FORMAT);
        document.put("generator", GENERATOR);
        document.put("generatorVersion", GeneratorVersion.VALUE);
        document.put("blueprint", BLUEPRINT);
        document.put("target", target);
        document.put("language", "java");
        document.put("eventStore", postgres ? "postgresql" : "eventsourcingdb");
        document.put("readStore", "mongodb");
        document.put("app", model.domain());
        document.put("model", model(model));
        document.put("modules", modules);
        document.put("names", names(model, postgres));
        project.add("modules.json", Json.write(document) + "\n");
    }

    private static Map<String, Object> model(Model model) {
        List<Object> aggregates = new ArrayList<>();
        List<Object> readModels = new ArrayList<>();
        for (BoundedContext context : model.boundedContexts()) {
            for (Aggregate aggregate : context.aggregates()) {
                aggregates.add(ordered("name", aggregate.name(), "commands", aggregate.commands().stream().map(Command::name).toList()));
            }
            for (ReadModel readModel : context.readModels()) {
                readModels.add(ordered("name", readModel.name(), "search", QueryEmitter.isSearchIndex(readModel)));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("aggregates", aggregates);
        out.put("readModels", readModels);
        out.put("policies", model.policies().stream().map(Policy::name).toList());
        out.put("processManagers", model.processManagers().stream().map(ProcessManager::name).toList());
        out.put("eventHandlers", model.eventHandlers().stream().map(EventHandler::name).toList());
        out.put("boundaries", model.boundaries().stream().map(Boundary::name).toList());
        out.put("externalSystems", model.externalSystems().stream().map(ExternalSystem::name).toList());
        return out;
    }

    /** Every subscription the app declares, sorted: what /health and ops status list (support/SubscriptionIds). */
    static List<String> subscriptionIds(Model model) {
        java.util.TreeSet<String> ids = new java.util.TreeSet<>();
        for (BoundedContext context : model.boundedContexts()) {
            for (ReadModel readModel : context.readModels()) {
                ids.add(Naming.projectionId(readModel.name()));
            }
        }
        model.policies().forEach(policy -> ids.add(Naming.policyId(policy.name())));
        model.processManagers().forEach(manager -> ids.add(Naming.processId(manager.name())));
        model.eventHandlers().forEach(handler -> ids.add(Naming.handlerId(handler.name())));
        return List.copyOf(ids);
    }

    static String subscriptions(String basePackage, Model model) {
        List<String> quoted = subscriptionIds(model).stream().map(Q::string).toList();
        return "package " + basePackage + ".support;\n\n"
                + "/** The subscriptions this app declares: /health and ops status list these, never a stored row of one it dropped. */\n"
                + "public final class SubscriptionIds {\n\n"
                + "    public static final java.util.List<String> ALL = java.util.List.of(" + String.join(", ", quoted) + ");\n\n"
                + "    /** The process managers among them; each keeps its instances in the collection of the same name without the version. */\n"
                + "    public static final java.util.List<String> PROCESSES = java.util.List.of("
                + model.processManagers().stream().map(manager -> Q.string(Naming.processId(manager.name()))).sorted()
                        .collect(java.util.stream.Collectors.joining(", ")) + ");\n\n"
                + "    private SubscriptionIds() {}\n"
                + "}\n";
    }

    private static Map<String, Object> names(Model model, boolean postgres) {
        List<Object> subscriptions = new ArrayList<>();
        Map<String, Object> rows = new TreeMap<>();
        for (BoundedContext context : model.boundedContexts()) {
            for (ReadModel readModel : context.readModels()) {
                subscriptions.add(subscription(Naming.projectionId(readModel.name()), "projection", readModel.name(), "beginning"));
                rows.put(readModel.name(), Naming.collection(readModel.name()));
            }
        }
        for (Policy policy : model.policies()) {
            subscriptions.add(subscription(Naming.policyId(policy.name()), "policy", policy.name(), "end"));
        }
        Map<String, Object> instances = new TreeMap<>();
        Map<String, Object> inbox = new TreeMap<>();
        for (ProcessManager manager : model.processManagers()) {
            subscriptions.add(subscription(Naming.processId(manager.name()), "process", manager.name(), "end"));
            instances.put(manager.name(), Naming.processInstances(manager.name()));
            inbox.put(manager.name(), Naming.processInbox(manager.name()));
        }
        for (EventHandler handler : model.eventHandlers()) {
            subscriptions.add(subscription(Naming.handlerId(handler.name()), "handler", handler.name(), "end"));
        }
        Map<String, Object> collections = new LinkedHashMap<>();
        collections.put("subscriptions", "subscriptions");
        collections.put("inboundCalls", "inbound_calls");
        collections.put("rows", rows);
        collections.put("processInstances", instances);
        collections.put("processInbox", inbox);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subscriptions", subscriptions);
        out.put("collections", collections);
        if (postgres) {
            out.put("eventStore", ordered("table", "eventstore", "appendLock", 4711, "notifyChannel", "eventstore"));
        }
        out.put("roles", List.of("api", "worker", "all"));
        out.put("services", List.of("eventstore", "readstore", "api", "worker"));
        out.put("ops", List.of("status", "retry", "skip", "retry-instance", "skip-instance"));
        out.put("healthStatus", List.of("httpApi", "eventStore", "readStore", "subscriptions", "processes", "worker"));
        return out;
    }

    // Map.of iterates in a per-JVM order; the file must be the same on every run.
    static Map<String, Object> ordered(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private static Map<String, Object> subscription(String id, String kind, String item, String start) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("kind", kind);
        out.put("item", item);
        out.put("start", start);
        return out;
    }

    // Only files the app really has are listed; a module none of whose functions the model requires may list none.
    private static Map<String, Object> module(GeneratedProject project, List<String> files, Map<String, String> functions) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("files", files.stream().filter(file -> file != null && project.files().containsKey(file)).toList());
        out.put("functions", functions);
        return out;
    }

    /** Neutral name to Java symbol: camel case, and {@code window.admit} as {@code Window.admit}. */
    private static Map<String, String> functions(String... neutral) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String name : neutral) {
            if (name != null) {
                out.put(name, symbol(name));
            }
        }
        return out;
    }

    static String symbol(String neutral) {
        int dot = neutral.indexOf('.');
        if (dot >= 0) {
            String type = camel(neutral.substring(0, dot));
            return Character.toUpperCase(type.charAt(0)) + type.substring(1) + "." + camel(neutral.substring(dot + 1));
        }
        return camel(neutral);
    }

    private static String camel(String snake) {
        StringBuilder out = new StringBuilder();
        boolean upper = false;
        for (char c : snake.toCharArray()) {
            if (c == '_') {
                upper = true;
            } else {
                out.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return out.toString();
    }

    private static String path(String packageName) {
        return "src/main/java/" + packageName.replace('.', '/') + "/";
    }
}
