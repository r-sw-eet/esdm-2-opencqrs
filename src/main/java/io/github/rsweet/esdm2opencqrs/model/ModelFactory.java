package io.github.rsweet.esdm2opencqrs.model;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager.CommandRef;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager.EventRef;
import io.github.rsweet.esdm2opencqrs.model.Query.NamedRule;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Turns raw ESDM documents into a resolved {@link Model}: groups by kind, builds typed nodes and wires every
 * cross-reference. What it cannot resolve is a finding of the model, never a skipped document.
 */
public final class ModelFactory {

    private static final String NAMESPACE = "esdm-extensions.io/";
    private static final String LIFECYCLE = NAMESPACE + "lifecycle";
    private static final String MAPPING = NAMESPACE + "mapping";
    private static final String ALLOWED = NAMESPACE + "allowed-while-broken";

    /** Kinds that carry no behaviour a generated app could have. */
    private static final Set<String> DESCRIPTIVE =
            Set.of("subdomain", "context-mapping", "entity", "value-object", "domain-service", "actor", "story");

    private static final Set<String> COMPILED = Set.of(
            "domain", "bounded-context", "aggregate", "event", "command", "state-machine", "read-model", "query", "feature",
            "policy", "dynamic-consistency-boundary", "process-manager", "external-system", "event-handler");

    /** Rules that no generator compiles (0002), by kind. */
    private static final Map<String, List<String>> NOT_COMPILED = Map.of(
            "command", List.of("constraints"),
            "value-object", List.of("invariants", "constraints"),
            "entity", List.of("invariants", "constraints"),
            "domain-service", List.of("rules"),
            "process-manager", List.of("invariants", "constraints"));

    /** Where an annotation of the namespace is read; an empty list is every kind. A misplaced mapping is an error of 0005. */
    private static final Map<String, List<String>> ANNOTATIONS = new HashMap<>(Map.of(
            "lang", List.of(),
            "mapping", List.of(),
            "lifecycle", List.of("command", "event"),
            "allowed-while-broken", List.of("command"),
            "facets", List.of("query")));

    static {
        for (String search : List.of("search-fields", "geo-point", "search-prefix", "search-typos", "search-second-spelling",
                "search-synonyms", "search-stemming", "search-prefixes")) {
            ANNOTATIONS.put(search, List.of("read-model"));
        }
    }

    private static final Map<String, List<String>> MACHINE_KEYS = Map.of(
            "document", List.of("apiVersion", "kind", "name", "description", "metadata", "scope", "initial", "states",
                    "transitions", "admits", "neutral"),
            "scope", List.of("domain", "boundedContext", "aggregate"),
            "states", List.of("name", "final", "description"),
            "transitions", List.of("on", "to", "description"),
            "admits", List.of("command", "from", "when", "description"));

    private record Publisher(String command, Lifecycle lifecycle) {}

    private final Findings findings = new Findings();
    private final Map<String, List<Map<String, Object>>> byKind = new LinkedHashMap<>();
    private final Map<String, BoundedContext> contexts = new LinkedHashMap<>();
    private final Map<String, Aggregate> units = new LinkedHashMap<>();
    private final Map<String, Object> options;
    private final boolean projectFeel;
    private String domain;

    private ModelFactory(Map<String, Object> options) {
        this.options = options;
        Object lang = Raw.record(options.get("rules")).get("lang");
        this.projectFeel = "feel".equals(lang);
        if (lang != null && !projectFeel) {
            findings.error("0002 E5: options.rules.lang: \"" + lang + "\" is not a known language, only \"feel\" is");
        }
    }

    public static Model create(List<Map<String, Object>> documents) {
        return create(documents, Map.of());
    }

    /** {@code options} of the generator config: {@code rules.lang} (0002) and {@code reactions} (0005) add to the documents. */
    public static Model create(List<Map<String, Object>> documents, Map<String, Object> options) {
        return new ModelFactory(options).model(documents);
    }

    private Model model(List<Map<String, Object>> documents) {
        sort(documents);
        domain = singleDomainName(documents("domain"));
        for (Map<String, Object> document : documents("bounded-context")) {
            context(text(document, "name"));
        }
        aggregates();
        events();
        commands();
        documents("state-machine").forEach(this::attachStateMachine);
        readModels();
        queries();
        List<Policy> policies = policies();
        List<Feature> features = features();
        List<Boundary> boundaries = boundaries();

        return new Model(
                domain,
                List.copyOf(contexts.values()),
                features,
                policies,
                boundaries,
                documents("process-manager").stream().map(this::processManager).toList(),
                documents("event-handler").stream().map(this::eventHandler).toList(),
                documents("external-system").stream()
                        .map(document -> new ExternalSystem(
                                text(document, "name"),
                                text(document, "direction"),
                                document.get("category") instanceof String category ? category : "",
                                strings(document.get("capabilities"))))
                        .toList(),
                findings);
    }

    /** Groups by kind, and names what a document says that nobody reads. */
    private void sort(List<Map<String, Object>> documents) {
        Set<List<Object>> seen = new HashSet<>();
        for (Map<String, Object> document : documents) {
            String kind = text(document, "kind");
            Map<String, Object> scope = scope(document);
            String at = kind + " \"" + document.get("name") + "\"";
            // Two domains have an error of their own.
            if (!seen.add(Arrays.asList(kind, scope.get("boundedContext"), scope.get("aggregate"), document.get("name")))
                    && !kind.isEmpty() && !kind.equals("domain")) {
                findings.error("core: " + at + ": the model has this document twice");
                continue;
            }
            byKind.computeIfAbsent(kind, key -> new ArrayList<>()).add(document);
            String lang = annotation(document, Query.LANG_ANNOTATION);
            if (lang != null && !lang.equals("feel")) {
                findings.error("0002 E5: " + at + ": \"" + lang + "\" is not a known language, only \"feel\" is");
            }
            for (String name : annotations(document).keySet()) {
                List<String> kinds = name.startsWith(NAMESPACE) ? ANNOTATIONS.get(name.substring(NAMESPACE.length())) : List.of();
                if (kinds == null || !kinds.isEmpty() && !kinds.contains(kind)) {
                    findings.warn("0002 W3: " + at + ": the annotation \"" + name + "\" means nothing here");
                }
            }
            if (!COMPILED.contains(kind)) {
                if (text(document, "apiVersion").contains("/state-machine/")) {
                    findings.error("0001 E10: " + at + ": the kind is not state-machine");
                } else if (!DESCRIPTIVE.contains(kind)) {
                    findings.warn("0002 W2: " + at + ": the kind is not known, the document is not compiled");
                }
            }
            for (String key : NOT_COMPILED.getOrDefault(kind, List.of())) {
                rules(document, key, "rule").stream().filter(NamedRule::feel)
                        .forEach(rule -> findings.warn("0002 W2: " + at + ": " + key + " \"" + rule.name() + "\" is FEEL and is not compiled"));
            }
        }
    }

    /** The invariant a rejection names (ESDM 0.15), or the reason of an older model; null without a rejection. */
    private static String rejection(Map<String, Object> then) {
        Map<String, Object> raw = Raw.record(then.get("rejection"));
        return then.containsKey("rejection") ? Raw.string(raw.get("invariant"), Raw.string(raw.get("reason"), "rejected")) : null;
    }

    private boolean isRejectedBy(String aggregate, String invariant) {
        return documents("feature").stream()
                .filter(feature -> aggregate.equals(scope(feature).get("aggregate")))
                .flatMap(feature -> records(feature.get("scenarios")).stream())
                .anyMatch(scenario -> invariant.equals(rejection(Raw.record(scenario.get("then")))));
    }

    private void aggregates() {
        for (Map<String, Object> document : documents("aggregate")) {
            String contextName = contextOf(document);
            String identityField = Raw.string(Raw.record(document.get("identifiedBy")).get("field"), "id");
            Aggregate aggregate = new Aggregate(
                    text(document, "name"),
                    domain,
                    contextName,
                    identityField,
                    Schema.fromRaw(Raw.record(document.get("state"))).withIdentity(identityField),
                    // One in prose that a scenario proves is enforced elsewhere, such as by the state machine.
                    rules(document, "invariants", "rule").stream()
                            .filter(rule -> rule.feel() || !isRejectedBy(text(document, "name"), rule.name()))
                            .toList(),
                    false);
            units.values().stream().filter(other -> other.name().equals(aggregate.name())).findFirst()
                    .ifPresent(namesake -> findings.error("core: aggregate \"" + aggregate.name() + "\": the contexts \""
                            + namesake.boundedContext() + "\" and \"" + contextName
                            + "\" both have it, and event types and subjects name no context, so the streams would meet"));
            add(aggregate);
        }
    }

    private void add(Aggregate aggregate) {
        context(aggregate.boundedContext()).aggregates().add(aggregate);
        units.put(aggregate.boundedContext() + "/" + aggregate.name(), aggregate);
    }

    /** The free-standing events of a context and the commands bound to its boundaries live in one unit of its name. */
    private Aggregate freeUnit(String contextName, String at) {
        Aggregate namesake = units.values().stream().filter(unit -> !unit.free() && unit.name().equals(contextName)).findFirst().orElse(null);
        if (namesake != null) {
            findings.error("0007 E10: " + at + ": the context \"" + contextName + "\" has the name of an aggregate of \""
                    + namesake.boundedContext() + "\", so the streams would meet");
            return null;
        }
        if (!units.containsKey(contextName + "/" + contextName)) {
            add(new Aggregate(contextName, domain, contextName, "id", Schema.empty(), List.of(), true));
        }
        return units.get(contextName + "/" + contextName);
    }

    /** The aggregate of an event or a command, null after a finding. */
    private Aggregate unitOf(Map<String, Object> document, boolean command) {
        Map<String, Object> scope = scope(document);
        String contextName = contextOf(document);
        String at = document.get("kind") + " \"" + document.get("name") + "\"";
        if (scope.get("aggregate") == null) {
            if (!command || scope.get("dynamicConsistencyBoundary") != null) {
                return freeUnit(contextName, at);
            }
            findings.error("0007 E7: " + at + ": the scope names neither an aggregate nor a boundary");
            return null;
        }
        Aggregate found = units.get(contextName + "/" + scope.get("aggregate"));
        if (found == null || found.free()) {
            findings.error("core: " + at + ": the aggregate \"" + scope.get("aggregate") + "\" does not exist in \"" + contextName + "\"");
            return null;
        }
        return found;
    }

    /** The commands of each event, with the lifecycle they give it. */
    private Map<String, List<Publisher>> publishers() {
        Map<String, List<Publisher>> publishers = new HashMap<>();
        for (Map<String, Object> document : documents("command")) {
            Lifecycle lifecycle = Lifecycle.fromName(text(document, "name"), annotation(document, LIFECYCLE));
            List<String> names = strings(document.get("publishes"));
            for (int index = 0; index < names.size(); index++) {
                // Of several events the first creates and the last deletes; the others change what is there.
                boolean between = lifecycle == Lifecycle.CREATE && index > 0 || lifecycle == Lifecycle.DELETE && index < names.size() - 1;
                publishers.computeIfAbsent(contextOf(document) + "/" + scope(document).get("aggregate") + "/" + names.get(index), key -> new ArrayList<>())
                        .add(new Publisher(text(document, "name"), between ? Lifecycle.MUTATE : lifecycle));
            }
        }
        return publishers;
    }

    private void events() {
        Map<String, List<Publisher>> publishers = publishers();
        for (Map<String, Object> document : documents("event")) {
            Aggregate aggregate = unitOf(document, false);
            if (aggregate == null) {
                continue;
            }
            String name = text(document, "name");
            String annotated = annotation(document, LIFECYCLE);
            List<Publisher> published = publishers.getOrDefault(aggregate.boundedContext() + "/" + aggregate.name() + "/" + name, List.of());
            Lifecycle lifecycle = annotated != null ? Lifecycle.fromName(name, annotated)
                    : aggregate.free() ? Lifecycle.CREATE
                    : published.isEmpty() ? Lifecycle.MUTATE : published.getFirst().lifecycle();
            if (annotated == null && !aggregate.free()) {
                published.stream().filter(other -> other.lifecycle() != lifecycle).findFirst()
                        .ifPresent(other -> findings.error("core: event \"" + name + "\": \"" + published.getFirst().command() + "\" publishes it as "
                                + lifecycle.wireName() + ", \"" + other.command() + "\" as " + other.lifecycle().wireName()
                                + "; the annotation \"" + LIFECYCLE + "\" on the event decides"));
            }
            Schema data = Schema.fromRaw(Raw.record(document.get("data")));
            String type = annotation(document, "cloudevents.type");
            aggregate.events().add(new Event(
                    name,
                    domain,
                    aggregate.boundedContext(),
                    aggregate.name(),
                    aggregate.free() ? data : data.withIdentity(aggregate.identityField()),
                    lifecycle,
                    type != null ? type : domain + "." + aggregate.name() + "." + name));
        }

        Map<String, Event> typed = new HashMap<>();
        for (Aggregate aggregate : units.values()) {
            for (Event event : aggregate.events()) {
                Event other = typed.putIfAbsent(event.type(), event);
                // The same event of an aggregate that stands in two contexts has the error of the aggregate.
                if (other != null && !(other.aggregate().equals(event.aggregate()) && other.name().equals(event.name()))) {
                    findings.error("core: event \"" + event.name() + "\": \"" + other.name() + "\" has the type \"" + event.type() + "\" too");
                }
            }
        }
    }

    private void commands() {
        for (Map<String, Object> document : documents("command")) {
            Aggregate aggregate = unitOf(document, true);
            if (aggregate == null) {
                continue;
            }
            String name = text(document, "name");
            String at = "command \"" + name + "\": ";
            List<String> publishes = strings(document.get("publishes"));
            for (String event : publishes) {
                if (aggregate.event(event) == null) {
                    findings.error(aggregate.free()
                            ? "0007 E7: " + at + "\"" + event + "\" is not a free-standing event of \"" + aggregate.name() + "\""
                            : "core: " + at + "\"" + event + "\" is not an event of the aggregate \"" + aggregate.name() + "\"");
                }
            }
            if (publishes.isEmpty()) {
                findings.error("core: " + at + "it publishes no event, so it would do nothing");
            }
            Schema data = Schema.fromRaw(Raw.record(document.get("data")));
            Lifecycle lifecycle = aggregate.free() ? Lifecycle.CREATE : Lifecycle.fromName(name, annotation(document, LIFECYCLE));
            if (lifecycle != Lifecycle.CREATE && !data.has(aggregate.identityField())) {
                findings.error("core: " + at + "its lifecycle is " + lifecycle.wireName() + " and it has no \"" + aggregate.identityField()
                        + "\", so it names no " + aggregate.name());
            }
            if (units.values().stream().anyMatch(unit -> unit.boundedContext().equals(aggregate.boundedContext()) && unit.command(name) != null)) {
                findings.error("core: " + at + "\"" + aggregate.boundedContext() + "\" has a second command of this name");
            }
            String allowed = annotation(document, ALLOWED);
            aggregate.commands().add(new Command(
                    name,
                    domain,
                    aggregate.boundedContext(),
                    aggregate.name(),
                    data,
                    publishes,
                    lifecycle,
                    aggregate.free() ? Raw.stringOrNull(scope(document).get("dynamicConsistencyBoundary")) : null,
                    allowed == null ? List.of() : Arrays.stream(allowed.split(",", -1)).map(String::trim).toList()));
        }
    }

    private void attachStateMachine(Map<String, Object> document) {
        String name = text(document, "name");
        String at = ": state machine \"" + name + "\": ";
        Map<String, Object> scope = scope(document);
        String contextName = contextOf(document);
        String aggregateName = text(scope, "aggregate");

        unknownKeys(at + "the document", document, "document");
        unknownKeys(at + "scope", scope, "scope");
        for (String part : List.of("states", "transitions", "admits")) {
            List<Object> entries = Raw.list(document.get(part));
            for (int i = 0; i < entries.size(); i++) {
                unknownKeys(at + part + "[" + i + "]", Raw.record(entries.get(i)), part);
            }
        }
        List<Map<String, Object>> admits = records(document.get("admits"));
        for (int i = 0; i < admits.size(); i++) {
            if (Raw.list(admits.get(i).get("from")).isEmpty()) {
                findings.error("0001 E7" + at + "admits[" + i + "] \"" + admits.get(i).get("command") + "\" has no \"from\"");
            }
        }

        Aggregate aggregate = units.get(contextName + "/" + aggregateName);
        if (aggregate == null || aggregate.free()) {
            findings.error("0001 E1" + at + "the aggregate \"" + aggregateName + "\" does not exist in the context \"" + contextName + "\"");
            return;
        }
        if (aggregate.stateMachine() != null) {
            findings.error("0001 E9" + at + "the aggregate \"" + aggregateName + "\" has the state machine \"" + aggregate.stateMachine().name() + "\" already");
            return;
        }
        aggregate.stateMachine(new StateMachine(
                contextName,
                aggregateName,
                text(document, "initial"),
                records(document.get("states")).stream()
                        .map(raw -> new StateMachine.State(text(raw, "name"), Boolean.TRUE.equals(raw.get("final")))).toList(),
                records(document.get("transitions")).stream()
                        .map(raw -> new StateMachine.Transition(text(raw, "on"), text(raw, "to"))).toList(),
                admits.stream()
                        .map(raw -> new StateMachine.Admit(
                                text(raw, "command"),
                                strings(raw.get("from")),
                                raw.get("when") == null ? null : Feel.withoutPrefix(text(raw, "when"))))
                        .toList(),
                strings(document.get("neutral")),
                name));
    }

    private void unknownKeys(String where, Map<String, Object> raw, String part) {
        raw.keySet().stream().filter(key -> !MACHINE_KEYS.get(part).contains(key))
                .forEach(key -> findings.error("0001 E10" + where + " has the unknown key \"" + key + "\""));
    }

    private void readModels() {
        for (Map<String, Object> document : documents("read-model")) {
            String name = text(document, "name");
            String contextName = contextOf(document);
            meet("read model", name, contextName, other -> other.readModel(name) != null);
            context(contextName).readModels().add(new ReadModel(
                    name,
                    domain,
                    contextName,
                    Raw.stringOrNull(document.get("paradigm")),
                    Schema.fromRaw(Raw.record(document.get("schema"))),
                    records(document.get("projections")).stream()
                            .map(raw -> {
                                String producer = Raw.string(raw.get("boundedContext"), contextName);
                                return new ReadModel.Projection(
                                        producer, Raw.string(raw.get("aggregate"), producer), text(raw, "event"), Raw.stringOrNull(raw.get("rule")));
                            })
                            .toList(),
                    annotations(document)));
        }
    }

    private void queries() {
        for (Map<String, Object> document : documents("query")) {
            context(contextOf(document)).queries().add(new Query(
                    text(document, "name"),
                    domain,
                    contextOf(document),
                    text(document, "readModel"),
                    Schema.fromRaw(Raw.record(document.get("parameters"))),
                    rules(document, "constraints", "rule"),
                    Raw.record(document.get("result")),
                    annotations(document)));
        }
    }

    private List<Policy> policies() {
        Map<String, Object> mappings = Raw.record(options.get("reactions"));
        mappings.forEach((name, mapping) -> {
            if (documents("policy").stream().noneMatch(document -> name.equals(document.get("name")))) {
                findings.error("0005 E7: options.reactions: \"" + name + "\" is not a policy of the model");
            } else if (!(mapping instanceof String)) {
                findings.error("0005 E4: policy \"" + name + "\": the mapping in options.reactions is not a text");
            }
        });
        byKind.forEach((kind, documents) -> documents.stream()
                .filter(document -> !kind.equals("policy") && annotation(document, MAPPING) != null)
                .forEach(document -> findings.error("0005 E6: " + kind + " \"" + document.get("name") + "\": a mapping belongs to a policy only")));

        return documents("policy").stream()
                .map(document -> new Policy(
                        text(document, "name"),
                        domain,
                        eventRefs(document.get("handles")),
                        commandRefs(document.get("emits")),
                        mappings.get(text(document, "name")) instanceof String mapping ? mapping : Objects.requireNonNullElse(annotation(document, MAPPING), ""),
                        rules(document, "constraints", "rule")))
                .toList();
    }

    private List<Boundary> boundaries() {
        List<Map<String, Object>> documents = documents("dynamic-consistency-boundary");
        return documents.stream()
                .map(document -> {
                    String name = text(document, "name");
                    String contextName = contextOf(document);
                    meet("boundary", name, contextName, other -> other.name().compareTo(contextName) < 0 && documents.stream()
                            .anyMatch(each -> name.equals(each.get("name")) && contextOf(each).equals(other.name())));
                    return new Boundary(
                            name,
                            contextName,
                            isCompiled(document, "consults", "criteria", "invariants", "rule"),
                            records(document.get("identifiedBy")).stream()
                                    .map(raw -> new Boundary.Key(
                                            text(raw, "name"),
                                            text(raw, "source"),
                                            Raw.stringOrNull(raw.get("field")),
                                            Raw.stringOrNull(raw.get("value")),
                                            Raw.stringOrNull(raw.get("generator"))))
                                    .toList(),
                            records(document.get("consults")).stream()
                                    .map(raw -> {
                                        EventRef event = eventRef(raw);
                                        return new Boundary.Consult(
                                                event.boundedContext(), event.aggregate(), event.event(), Feel.withoutPrefix(text(raw, "criteria")));
                                    })
                                    .toList(),
                            rules(document, "invariants", "rule"));
                })
                .toList();
    }

    private ProcessManager processManager(Map<String, Object> document) {
        Map<String, Object> correlatedBy = Raw.record(document.get("correlatedBy"));
        return new ProcessManager(
                text(document, "name"),
                isCompiled(document, "reactions", "rule", "endsWhen", "condition"),
                text(document, "deliveryGuarantee"),
                text(Raw.record(document.get("idempotency")), "owner"),
                text(correlatedBy, "source"),
                text(correlatedBy, "field"),
                Schema.fromRaw(Raw.record(document.get("state"))),
                eventRefs(document.get("startsWhen")),
                rules(document, "endsWhen", "condition"),
                records(document.get("timers")).stream()
                        .map(raw -> {
                            Map<String, Object> after = Raw.record(raw.get("after"));
                            return new ProcessManager.Timer(
                                    text(raw, "name"),
                                    after.get("value") instanceof Number value && value.doubleValue() == value.longValue() ? value.longValue() : 0,
                                    Raw.stringOrNull(after.get("unit")),
                                    Raw.stringOrNull(raw.get("at")));
                        })
                        .toList(),
                records(document.get("reactions")).stream()
                        .map(raw -> {
                            Map<String, Object> when = Raw.record(raw.get("when"));
                            return new ProcessManager.Reaction(
                                    when.containsKey("event") ? eventRef(when) : null,
                                    Raw.stringOrNull(when.get("timer")),
                                    Feel.withoutPrefix(text(raw, "rule")),
                                    strings(raw.get("setTimers")),
                                    strings(raw.get("cancelTimers")),
                                    commandRefs(raw.get("emits")));
                        })
                        .toList());
    }

    private EventHandler eventHandler(Map<String, Object> document) {
        return new EventHandler(
                text(document, "name"),
                text(document, "deliveryGuarantee"),
                eventRefs(document.get("handles")),
                records(document.get("sideEffects")).stream()
                        .map(raw -> new EventHandler.SideEffect(text(raw, "type"), text(raw, "externalSystem"), text(raw, "rule")))
                        .toList(),
                rules(document, "constraints", "rule"));
    }

    private List<Feature> features() {
        List<Feature> features = new ArrayList<>();
        for (Map<String, Object> document : documents("feature")) {
            if (!scope(document).containsKey("aggregate")) {
                findings.warn("core: feature \"" + document.get("name")
                        + "\": only a feature of an aggregate becomes a test, the document is not compiled");
                continue;
            }
            features.add(new Feature(
                    text(document, "name"),
                    domain,
                    contextOf(document),
                    text(scope(document), "aggregate"),
                    records(document.get("scenarios")).stream()
                            .map(scenario -> {
                                Map<String, Object> when = Raw.record(scenario.get("when"));
                                Map<String, Object> then = Raw.record(scenario.get("then"));
                                return new Feature.Scenario(
                                        text(scenario, "name"),
                                        examples(scenario.get("given")),
                                        text(when, "command"),
                                        Raw.record(when.get("data")),
                                        examples(then.get("events")),
                                        rejection(then));
                            })
                            .toList()));
        }
        return features;
    }

    private static List<Feature.EventExample> examples(Object raw) {
        return records(raw).stream().map(example -> new Feature.EventExample(text(example, "event"), Raw.record(example.get("data")))).toList();
    }

    /** Whether the whole document is FEEL: by the config of the project or by its annotation. */
    private boolean isDeclared(Map<String, Object> document) {
        return projectFeel || "feel".equals(annotation(document, Query.LANG_ANNOTATION));
    }

    /**
     * Process managers and boundaries are compiled as a whole: by the declaration of the document, or when every one of
     * their strings has the prefix. A mix is an error, because half a rule set is none.
     */
    private boolean isCompiled(Map<String, Object> document, String... lists) {
        if (isDeclared(document)) {
            return true;
        }
        List<Boolean> marked = new ArrayList<>();
        for (int i = 0; i < lists.length; i += 2) {
            for (Map<String, Object> entry : records(document.get(lists[i]))) {
                marked.add(Feel.hasPrefix(text(entry, lists[i + 1])));
            }
        }
        if (!marked.contains(true)) {
            return false;
        }
        if (marked.contains(false)) {
            findings.error("0002 E6: " + document.get("kind") + " \"" + document.get("name")
                    + "\": some rules have the prefix \"feel: \" and some have not");
        }
        return true;
    }

    private List<NamedRule> rules(Map<String, Object> document, String key, String field) {
        return records(document.get(key)).stream()
                .map(raw -> new NamedRule(
                        text(raw, "name"), Feel.withoutPrefix(text(raw, field)), isDeclared(document) || Feel.hasPrefix(text(raw, field))))
                .toList();
    }

    /** Rows and refusals name no context, so a name stands for one thing in the whole model. */
    private void meet(String what, String name, String own, Predicate<BoundedContext> has) {
        contexts.values().stream().filter(other -> !other.name().equals(own) && has.test(other)).findFirst()
                .ifPresent(other -> findings.error("core: " + what + " \"" + name + "\": the contexts \"" + other.name() + "\" and \"" + own + "\" both have it"));
    }

    /** Where a reference without an aggregate leads: the free unit of the context, if it has one. */
    private String unitName(String contextName) {
        Aggregate unit = units.get(contextName + "/" + contextName);
        return unit != null && unit.free() ? contextName : "";
    }

    private EventRef eventRef(Map<String, Object> raw) {
        String contextName = text(raw, "boundedContext");
        return new EventRef(contextName, Raw.string(raw.get("aggregate"), unitName(contextName)), text(raw, "event"));
    }

    private List<EventRef> eventRefs(Object raw) {
        return records(raw).stream().map(this::eventRef).toList();
    }

    private List<CommandRef> commandRefs(Object list) {
        return records(list).stream()
                .map(raw -> {
                    String contextName = text(raw, "boundedContext");
                    return new CommandRef(
                            contextName,
                            Raw.string(raw.get("aggregate"), unitName(contextName)),
                            text(raw, "command"),
                            Raw.stringOrNull(raw.get("dynamicConsistencyBoundary")));
                })
                .toList();
    }

    private List<Map<String, Object>> documents(String kind) {
        return byKind.getOrDefault(kind, List.of());
    }

    private BoundedContext context(String name) {
        return contexts.computeIfAbsent(name, key -> new BoundedContext(key, domain));
    }

    private static Map<String, Object> scope(Map<String, Object> document) {
        return Raw.record(document.get("scope"));
    }

    private static String contextOf(Map<String, Object> document) {
        return Raw.string(scope(document).get("boundedContext"), "default");
    }

    private static String text(Map<String, Object> raw, String key) {
        return Raw.string(raw.get(key), "");
    }

    private static List<String> strings(Object raw) {
        return Raw.list(raw).stream().map(String::valueOf).toList();
    }

    private static List<Map<String, Object>> records(Object raw) {
        return Raw.list(raw).stream().map(Raw::record).toList();
    }

    private static Map<String, String> annotations(Map<String, Object> document) {
        Map<String, String> annotations = new LinkedHashMap<>();
        Raw.record(Raw.record(document.get("metadata")).get("annotations")).forEach((key, value) -> annotations.put(key, Raw.stringOrNull(value)));
        return annotations;
    }

    private static String annotation(Map<String, Object> document, String key) {
        return annotations(document).get(key);
    }

    private static String singleDomainName(List<Map<String, Object>> domains) {
        if (domains.isEmpty()) {
            throw new IllegalArgumentException("Model contains no `domain` document.");
        }
        if (domains.size() > 1) {
            throw new IllegalArgumentException("the model has " + domains.size() + " domains ("
                    + String.join(", ", domains.stream().map(document -> text(document, "name")).toList()) + "), an app has one");
        }
        return text(domains.getFirst(), "name");
    }
}
