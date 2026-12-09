package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Models a test writes itself, as documents of one domain {@code lab} with one context {@code work}. */
final class Models {

    static final Map<String, Object> STRING = Map.of("type", "string");
    private static final String CORE = "schema.esdm.io/core/v1";

    private Models() {}

    static Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    private static Map<String, Object> with(Map<String, Object> first, Map<String, ?> more) {
        Map<String, Object> out = new LinkedHashMap<>(first);
        out.putAll(more);
        return out;
    }

    private static Map<String, Object> document(String kind, String name, Map<String, ?> annotations, Map<String, ?> scope) {
        Map<String, Object> document = map("apiVersion", CORE, "kind", kind, "name", name);
        if (!annotations.isEmpty()) {
            document.put("metadata", map("annotations", annotations.entrySet().stream()
                    .collect(Collectors.toMap(each -> "esdm-extensions.io/" + each.getKey(), Map.Entry::getValue))));
        }
        if (!scope.isEmpty()) {
            document.put("scope", scope);
        }
        return document;
    }

    private static Map<String, Object> object(Map<String, ?> properties, List<String> required) {
        return map("type", "object", "properties", properties, "required", required);
    }

    static Map<String, Object> aggregate(String name, Map<String, ?> fields) {
        return with(document("aggregate", name, Map.of(), map("domain", "lab", "boundedContext", "work")),
                map("identifiedBy", map("source", "state", "field", "id"), "state", object(with(map("id", STRING), fields), List.of("id"))));
    }

    private static Map<String, Object> ofAggregate(String kind, String aggregate, String name, Map<String, ?> fields, Map<String, ?> annotations) {
        return with(document(kind, name, annotations, map("domain", "lab", "boundedContext", "work", "aggregate", aggregate)),
                map("data", object(with(map("id", STRING), fields), List.of("id"))));
    }

    static Map<String, Object> event(String aggregate, String name, Map<String, ?> fields, Map<String, ?> annotations) {
        return ofAggregate("event", aggregate, name, fields, annotations);
    }

    static Map<String, Object> event(String aggregate, String name, Map<String, ?> fields) {
        return event(aggregate, name, fields, Map.of());
    }

    static Map<String, Object> command(String aggregate, String name, String publishes, Map<String, ?> fields, Map<String, ?> annotations) {
        return with(ofAggregate("command", aggregate, name, fields, annotations), map("publishes", List.of(publishes)));
    }

    static Map<String, Object> command(String aggregate, String name, String publishes, Map<String, ?> fields) {
        return command(aggregate, name, publishes, fields, Map.of());
    }

    static Map<String, Object> at(String aggregate, Object... rest) {
        return with(map("boundedContext", "work", "aggregate", aggregate), map(rest));
    }

    static Map<String, Object> readModel(String name, Map<String, ?> columns, List<Map<String, Object>> projections) {
        return with(document("read-model", name, Map.of(), map("domain", "lab", "boundedContext", "work")),
                map("paradigm", "tabular", "schema", object(columns, List.copyOf(columns.keySet())), "projections", projections));
    }

    static Map<String, Object> policy(String name, Map<String, ?> on, Map<String, ?> send, Map<String, ?> annotations) {
        return with(document("policy", name, annotations, map("domain", "lab")),
                map("deliveryGuarantee", "at-least-once", "idempotency", map("owner", "self", "strategy", "The causation id of the command."),
                        "handles", List.of(on), "emits", List.of(send)));
    }

    private static final Map<String, Object> FEEL = Map.of("lang", "feel");

    static Map<String, Object> boundary(String name, String aggregate, String event, String rule) {
        return with(document("dynamic-consistency-boundary", name, FEEL, map("domain", "lab", "boundedContext", "work")),
                map("identifiedBy", List.of(map("name", "probe", "source", "command-payload", "field", "id")),
                        "consults", List.of(at(aggregate, "event", event, "criteria", "event.id = probe")),
                        "invariants", List.of(map("name", name + "-holds", "rule", rule))));
    }

    static Map<String, Object> process(String name, Map<String, ?> state, Map<String, ?> on, List<Map<String, Object>> emits, String rule, String ends) {
        Map<String, Object> reaction = map("when", on, "rule", rule);
        if (!emits.isEmpty()) {
            reaction.put("emits", emits);
        }
        return with(document("process-manager", name, FEEL, map("domain", "lab")),
                map("deliveryGuarantee", "at-least-once", "idempotency", map("owner", "self", "strategy", "The position of the event."),
                        "correlatedBy", map("source", "event-field", "field", "id"),
                        "state", map("type", "object", "properties", with(map("id", STRING), state)), "startsWhen", List.of(on),
                        "endsWhen", List.of(map("name", "over", "condition", ends)), "reactions", List.of(reaction)));
    }

    /** The folder of an example with this model as its one file; JSON is YAML. */
    @SafeVarargs
    static Path folder(Map<String, Object>... documents) {
        List<Map<String, Object>> all = new ArrayList<>(List.of(map("apiVersion", CORE, "kind", "domain", "name", "lab"),
                map("apiVersion", CORE, "kind", "bounded-context", "name", "work", "scope", map("domain", "lab"))));
        all.addAll(List.of(documents));
        try {
            Path folder = Files.createTempDirectory("opencqrs-model-");
            Path file = Files.createDirectories(folder.resolve("model")).resolve("lab.esdm.yaml");
            Files.writeString(file, all.stream().map(Family.JSON::writeValueAsString).collect(Collectors.joining("\n---\n")) + "\n");
            file.toFile().deleteOnExit();
            return folder;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @SafeVarargs
    static GeneratedApp app(boolean postgres, Map<String, Object>... documents) {
        return GeneratedApp.from("lab", folder(documents), postgres);
    }
}
