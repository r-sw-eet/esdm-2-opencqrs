package io.github.rsweet.esdm2opencqrs.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns raw ESDM documents into a resolved {@link Model}: groups by kind, builds typed nodes and
 * wires every cross-reference (command -&gt; event, event -&gt; aggregate, read-model -&gt; events,
 * query -&gt; read-model). This is the parse-and-map stage; it knows nothing about any target framework.
 */
public final class ModelFactory {

    private static final String LIFECYCLE_ANNOTATION = "esdm-extensions.io/lifecycle";
    private static final String MAPPING_ANNOTATION = "esdm-extensions.io/mapping";

    private ModelFactory() {}

    public static Model create(List<Map<String, Object>> documents) {
        Map<String, List<Map<String, Object>>> byKind = new LinkedHashMap<>();
        for (Map<String, Object> document : documents) {
            byKind.computeIfAbsent(Raw.string(document.get("kind"), ""), k -> new ArrayList<>())
                    .add(document);
        }

        String domainName = singleDomainName(byKind.getOrDefault("domain", List.of()));

        Map<String, BoundedContext> contexts = new LinkedHashMap<>();
        for (Map<String, Object> document : byKind.getOrDefault("bounded-context", List.of())) {
            String name = Raw.string(document.get("name"), "");
            contexts.put(name, new BoundedContext(name, domainName));
        }

        Map<String, Aggregate> aggregateIndex = new LinkedHashMap<>();
        for (Map<String, Object> document : byKind.getOrDefault("aggregate", List.of())) {
            Map<String, Object> scope = Raw.record(document.get("scope"));
            String contextName = Raw.string(scope.get("boundedContext"), "default");
            String identityField = Raw.string(Raw.record(document.get("identifiedBy")).get("field"), "id");
            Schema state = Schema.fromRaw(Raw.record(document.get("state"))).withIdentity(identityField);

            Aggregate aggregate = new Aggregate(
                    Raw.string(document.get("name"), ""), domainName, contextName, identityField, state);

            context(contexts, contextName, domainName).aggregates().add(aggregate);
            aggregateIndex.put(contextName + "/" + aggregate.name(), aggregate);
        }

        // Commands first: they tell us which events are create/delete.
        List<Map<String, Object>> rawCommands = byKind.getOrDefault("command", List.of());
        Map<String, Lifecycle> eventLifecycle = new LinkedHashMap<>();
        for (Map<String, Object> document : rawCommands) {
            Lifecycle lifecycle = Lifecycle.fromName(
                    Raw.string(document.get("name"), ""), annotation(document, LIFECYCLE_ANNOTATION));
            for (Object eventName : Raw.list(document.get("publishes"))) {
                eventLifecycle.put(String.valueOf(eventName), lifecycle);
            }
        }

        for (Map<String, Object> document : byKind.getOrDefault("event", List.of())) {
            Map<String, Object> scope = Raw.record(document.get("scope"));
            String contextName = Raw.string(scope.get("boundedContext"), "default");
            String aggregateName = Raw.string(scope.get("aggregate"), "");
            Aggregate aggregate = aggregateIndex.get(contextName + "/" + aggregateName);
            if (aggregate == null) {
                continue;
            }

            String name = Raw.string(document.get("name"), "");
            String annotated = annotation(document, LIFECYCLE_ANNOTATION);
            Lifecycle lifecycle = annotated != null
                    ? Lifecycle.fromName(name, annotated)
                    : eventLifecycle.getOrDefault(name, Lifecycle.MUTATE);
            String type = annotation(document, "cloudevents.type");

            aggregate.events()
                    .add(new Event(
                            name,
                            domainName,
                            contextName,
                            aggregateName,
                            Schema.fromRaw(Raw.record(document.get("data"))).withIdentity(aggregate.identityField()),
                            lifecycle,
                            type != null ? type : domainName + "." + aggregateName + "." + name));
        }

        for (Map<String, Object> document : rawCommands) {
            Map<String, Object> scope = Raw.record(document.get("scope"));
            String contextName = Raw.string(scope.get("boundedContext"), "default");
            String aggregateName = Raw.string(scope.get("aggregate"), "");
            Aggregate aggregate = aggregateIndex.get(contextName + "/" + aggregateName);
            if (aggregate == null) {
                continue;
            }

            List<String> publishes =
                    Raw.list(document.get("publishes")).stream().map(String::valueOf).toList();

            aggregate.commands()
                    .add(new Command(
                            Raw.string(document.get("name"), ""),
                            domainName,
                            contextName,
                            aggregateName,
                            Schema.fromRaw(Raw.record(document.get("data"))),
                            publishes,
                            Lifecycle.fromName(
                                    Raw.string(document.get("name"), ""),
                                    annotation(document, LIFECYCLE_ANNOTATION))));
        }

        for (Map<String, Object> document : byKind.getOrDefault("state-machine", List.of())) {
            Map<String, Object> scope = Raw.record(document.get("scope"));
            String contextName = Raw.string(scope.get("boundedContext"), "default");
            String aggregateName = Raw.string(scope.get("aggregate"), "");
            Aggregate aggregate = aggregateIndex.get(contextName + "/" + aggregateName);
            if (aggregate == null) {
                continue;
            }

            List<StateMachine.State> states = Raw.list(document.get("states")).stream()
                    .map(Raw::record)
                    .map(raw -> new StateMachine.State(
                            Raw.string(raw.get("name"), ""), Raw.bool(raw.getOrDefault("final", false))))
                    .toList();
            List<StateMachine.Transition> transitions = Raw.list(document.get("transitions")).stream()
                    .map(Raw::record)
                    .map(raw -> new StateMachine.Transition(
                            Raw.string(raw.get("on"), ""), Raw.string(raw.get("to"), "")))
                    .toList();
            List<StateMachine.Admit> admits = Raw.list(document.get("admits")).stream()
                    .map(Raw::record)
                    .map(raw -> new StateMachine.Admit(
                            Raw.string(raw.get("command"), ""),
                            Raw.list(raw.get("from")).stream().map(String::valueOf).toList(),
                            Raw.stringOrNull(raw.get("when"))))
                    .toList();

            aggregate.stateMachine(new StateMachine(
                    contextName,
                    aggregateName,
                    Raw.string(document.get("initial"), ""),
                    states,
                    transitions,
                    admits));
        }

        for (Map<String, Object> document : byKind.getOrDefault("read-model", List.of())) {
            Map<String, Object> scope = Raw.record(document.get("scope"));
            String contextName = Raw.string(scope.get("boundedContext"), "default");
            List<ReadModel.Projection> projections = Raw.list(document.get("projections")).stream()
                    .map(Raw::record)
                    .map(raw -> new ReadModel.Projection(
                            Raw.string(raw.get("aggregate"), ""),
                            Raw.string(raw.get("event"), ""),
                            Raw.stringOrNull(raw.get("rule"))))
                    .toList();

            context(contexts, contextName, domainName)
                    .readModels()
                    .add(new ReadModel(
                            Raw.string(document.get("name"), ""),
                            domainName,
                            contextName,
                            Raw.stringOrNull(document.get("paradigm")),
                            Schema.fromRaw(Raw.record(document.get("schema"))),
                            projections,
                            annotations(document)));
        }

        for (Map<String, Object> document : byKind.getOrDefault("query", List.of())) {
            Map<String, Object> scope = Raw.record(document.get("scope"));
            String contextName = Raw.string(scope.get("boundedContext"), "default");
            context(contexts, contextName, domainName)
                    .queries()
                    .add(new Query(
                            Raw.string(document.get("name"), ""),
                            domainName,
                            contextName,
                            Raw.string(document.get("readModel"), ""),
                            Schema.fromRaw(Raw.record(document.get("parameters"))),
                            Raw.record(document.get("parameters")),
                            namedRules(document.get("constraints"), "rule"),
                            resultIsList(document),
                            annotations(document)));
        }

        return new Model(
                domainName,
                List.copyOf(contexts.values()),
                parseFeatures(byKind.getOrDefault("feature", List.of()), domainName),
                parsePolicies(byKind.getOrDefault("policy", List.of()), domainName),
                parseBoundaries(byKind.getOrDefault("dynamic-consistency-boundary", List.of())),
                parseProcessManagers(byKind.getOrDefault("process-manager", List.of())),
                parseEventHandlers(byKind.getOrDefault("event-handler", List.of())),
                parseExternalSystems(byKind.getOrDefault("external-system", List.of())));
    }

    private static boolean feel(Map<String, Object> document) {
        return "feel".equals(annotation(document, Query.LANG_ANNOTATION));
    }

    private static List<Boundary> parseBoundaries(List<Map<String, Object>> documents) {
        List<Boundary> boundaries = new ArrayList<>();
        for (Map<String, Object> document : documents) {
            List<Boundary.Key> keys = Raw.list(document.get("identifiedBy")).stream()
                    .map(Raw::record)
                    .map(raw -> new Boundary.Key(
                            Raw.string(raw.get("name"), ""),
                            Raw.string(raw.get("source"), ""),
                            Raw.stringOrNull(raw.get("field"))))
                    .toList();
            List<Boundary.Consult> consults = Raw.list(document.get("consults")).stream()
                    .map(Raw::record)
                    .map(raw -> new Boundary.Consult(
                            Raw.string(raw.get("boundedContext"), "default"),
                            Raw.string(raw.get("aggregate"), ""),
                            Raw.string(raw.get("event"), ""),
                            Raw.string(raw.get("criteria"), "")))
                    .toList();
            boundaries.add(new Boundary(
                    Raw.string(document.get("name"), ""),
                    Raw.string(Raw.record(document.get("scope")).get("boundedContext"), "default"),
                    feel(document),
                    keys,
                    consults,
                    namedRules(document.get("invariants"), "rule")));
        }
        return boundaries;
    }

    private static List<ProcessManager> parseProcessManagers(List<Map<String, Object>> documents) {
        List<ProcessManager> managers = new ArrayList<>();
        for (Map<String, Object> document : documents) {
            List<ProcessManager.Timer> timers = Raw.list(document.get("timers")).stream()
                    .map(Raw::record)
                    .map(raw -> {
                        Map<String, Object> after = Raw.record(raw.get("after"));
                        return new ProcessManager.Timer(
                                Raw.string(raw.get("name"), ""),
                                Long.parseLong(Raw.string(after.get("value"), "0")),
                                Raw.stringOrNull(after.get("unit")),
                                Raw.stringOrNull(raw.get("at")));
                    })
                    .toList();
            List<ProcessManager.Reaction> reactions = Raw.list(document.get("reactions")).stream()
                    .map(Raw::record)
                    .map(raw -> {
                        Map<String, Object> when = Raw.record(raw.get("when"));
                        return new ProcessManager.Reaction(
                                when.containsKey("timer") ? null : eventRef(when),
                                Raw.stringOrNull(when.get("timer")),
                                Raw.string(raw.get("rule"), "{}"),
                                strings(raw.get("setTimers")),
                                strings(raw.get("cancelTimers")),
                                Raw.list(raw.get("emits")).stream()
                                        .map(Raw::record)
                                        .map(emit -> new ProcessManager.CommandRef(
                                                Raw.string(emit.get("boundedContext"), "default"),
                                                Raw.string(emit.get("aggregate"), ""),
                                                Raw.string(emit.get("command"), "")))
                                        .toList());
                    })
                    .toList();
            Map<String, Object> correlatedBy = Raw.record(document.get("correlatedBy"));
            managers.add(new ProcessManager(
                    Raw.string(document.get("name"), ""),
                    feel(document),
                    Raw.string(document.get("deliveryGuarantee"), ""),
                    Raw.string(Raw.record(document.get("idempotency")).get("owner"), ""),
                    Raw.string(correlatedBy.get("field"), "id"),
                    Schema.fromRaw(Raw.record(document.get("state"))),
                    Raw.list(document.get("startsWhen")).stream().map(Raw::record).map(ModelFactory::eventRef).toList(),
                    namedRules(document.get("endsWhen"), "condition"),
                    timers,
                    reactions));
        }
        return managers;
    }

    private static List<EventHandler> parseEventHandlers(List<Map<String, Object>> documents) {
        List<EventHandler> handlers = new ArrayList<>();
        for (Map<String, Object> document : documents) {
            handlers.add(new EventHandler(
                    Raw.string(document.get("name"), ""),
                    Raw.list(document.get("handles")).stream().map(Raw::record).map(ModelFactory::eventRef).toList(),
                    Raw.list(document.get("sideEffects")).stream()
                            .map(Raw::record)
                            .map(raw -> new EventHandler.SideEffect(
                                    Raw.string(raw.get("type"), ""),
                                    Raw.stringOrNull(raw.get("externalSystem")),
                                    Raw.stringOrNull(raw.get("rule"))))
                            .toList()));
        }
        return handlers;
    }

    private static List<ExternalSystem> parseExternalSystems(List<Map<String, Object>> documents) {
        List<ExternalSystem> systems = new ArrayList<>();
        for (Map<String, Object> document : documents) {
            systems.add(new ExternalSystem(
                    Raw.string(document.get("name"), ""),
                    Raw.string(document.get("direction"), ""),
                    Raw.string(document.get("category"), ""),
                    strings(document.get("capabilities"))));
        }
        return systems;
    }

    private static ProcessManager.EventRef eventRef(Map<String, Object> raw) {
        return new ProcessManager.EventRef(
                Raw.string(raw.get("boundedContext"), "default"),
                Raw.string(raw.get("aggregate"), ""),
                Raw.string(raw.get("event"), ""));
    }

    private static List<String> strings(Object raw) {
        return Raw.list(raw).stream().map(String::valueOf).toList();
    }

    private static List<Query.NamedRule> namedRules(Object raw, String ruleKey) {
        return Raw.list(raw).stream()
                .map(Raw::record)
                .map(entry -> new Query.NamedRule(
                        Raw.string(entry.get("name"), ""), Raw.string(entry.get(ruleKey), "")))
                .toList();
    }

    /** {@code result.type: array} is a list; without a result type, a query without parameters is one. */
    private static boolean resultIsList(Map<String, Object> document) {
        Object type = Raw.record(document.get("result")).get("type");
        if (type != null) {
            return "array".equals(type);
        }
        return Raw.record(Raw.record(document.get("parameters")).get("properties")).isEmpty();
    }

    private static Map<String, String> annotations(Map<String, Object> document) {
        Map<String, String> annotations = new LinkedHashMap<>();
        Raw.record(Raw.record(document.get("metadata")).get("annotations"))
                .forEach((key, value) -> annotations.put(key, value == null ? null : String.valueOf(value)));
        return annotations;
    }

    private static List<Policy> parsePolicies(List<Map<String, Object>> documents, String domainName) {
        List<Policy> policies = new ArrayList<>();
        for (Map<String, Object> document : documents) {
            List<Object> handles = Raw.list(document.get("handles"));
            List<Object> emits = Raw.list(document.get("emits"));
            if (handles.isEmpty() || emits.isEmpty()) {
                continue;
            }
            Map<String, Object> handle = Raw.record(handles.get(0));
            Map<String, Object> emit = Raw.record(emits.get(0));
            // only aggregate-bound handle/emit are supported for now
            if (!handle.containsKey("aggregate") || !emit.containsKey("aggregate")) {
                continue;
            }

            policies.add(new Policy(
                    Raw.string(document.get("name"), ""),
                    domainName,
                    Raw.string(handle.get("boundedContext"), "default"),
                    Raw.string(handle.get("aggregate"), ""),
                    Raw.string(handle.get("event"), ""),
                    Raw.string(emit.get("boundedContext"), "default"),
                    Raw.string(emit.get("aggregate"), ""),
                    Raw.string(emit.get("command"), ""),
                    Raw.string(annotation(document, MAPPING_ANNOTATION), "")));
        }

        return policies;
    }

    private static List<Feature> parseFeatures(List<Map<String, Object>> documents, String domainName) {
        List<Feature> features = new ArrayList<>();
        for (Map<String, Object> document : documents) {
            Map<String, Object> scope = Raw.record(document.get("scope"));
            // only the aggregate variant is supported for now
            if (!scope.containsKey("aggregate")) {
                continue;
            }

            List<Feature.Scenario> scenarios = Raw.list(document.get("scenarios")).stream()
                    .map(Raw::record)
                    .map(scenario -> {
                        Map<String, Object> when = Raw.record(scenario.get("when"));
                        Map<String, Object> then = Raw.record(scenario.get("then"));

                        return new Feature.Scenario(
                                Raw.string(scenario.get("name"), ""),
                                parseExamples(scenario.get("given")),
                                Raw.string(when.get("command"), ""),
                                Raw.record(when.get("data")),
                                parseExamples(then.get("events")),
                                then.containsKey("rejection")
                                        ? Raw.string(Raw.record(then.get("rejection")).get("reason"), "rejected")
                                        : null);
                    })
                    .toList();

            features.add(new Feature(
                    Raw.string(document.get("name"), ""),
                    domainName,
                    Raw.string(scope.get("boundedContext"), "default"),
                    Raw.string(scope.get("aggregate"), ""),
                    scenarios));
        }

        return features;
    }

    private static List<Feature.EventExample> parseExamples(Object raw) {
        return Raw.list(raw).stream()
                .map(Raw::record)
                .map(example ->
                        new Feature.EventExample(Raw.string(example.get("event"), ""), Raw.record(example.get("data"))))
                .toList();
    }

    private static BoundedContext context(Map<String, BoundedContext> contexts, String name, String domain) {
        return contexts.computeIfAbsent(name, key -> new BoundedContext(key, domain));
    }

    private static String singleDomainName(List<Map<String, Object>> domainDocuments) {
        if (domainDocuments.isEmpty()) {
            throw new IllegalArgumentException("Model contains no `domain` document.");
        }
        return Raw.string(domainDocuments.get(0).get("name"), "");
    }

    private static String annotation(Map<String, Object> document, String key) {
        Object value = Raw.record(Raw.record(document.get("metadata")).get("annotations")).get(key);
        return value == null ? null : String.valueOf(value);
    }
}
