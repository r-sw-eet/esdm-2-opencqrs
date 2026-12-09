package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.feel.FeelType;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Boundary;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.Query.NamedRule;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/** A dynamic consistency boundary (proposal 0007) resolved for code generation. */
public record BoundaryPlan(
        String name, String boundedContext, List<Boundary.Key> keys, List<Consult> consults, List<CompiledRule> invariants) {

    /** An event field that equals a key, or a literal when {@code key} is null. */
    public record Comparison(String field, String key, Object literal) {}

    /** The criteria in disjunctive normal form: one list of equalities per alternative; {@code criteria} is the same as a FEEL node. */
    public record Consult(Event event, FeelNode criteria, List<List<Comparison>> alternatives) {}

    private record Sender(Aggregate aggregate, Command command) {

        boolean publishes(Event event) {
            return aggregate.event(event.name()) == event && command.publishes().contains(event.name());
        }
    }

    private static final class CriteriaException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        CriteriaException(String message) {
            super(message);
        }
    }

    private static final Set<String> RESERVED_KEYS = Set.of("event", "events", "type", "data", "item");

    /** The plan of a boundary, null for one in prose. */
    public static BoundaryPlan of(Boundary boundary, Model model) {
        return of(boundary, model, new Findings());
    }

    /** The plans of every boundary that is compiled. */
    public static List<BoundaryPlan> all(Model model) {
        return model.boundaries().stream().map(boundary -> of(boundary, model)).filter(Objects::nonNull).toList();
    }

    /** Whether every write of the command is checked against the boundary: it is bound to it or publishes what it consults. */
    public boolean judges(Aggregate aggregate, Command command) {
        return name.equals(command.boundary()) && boundedContext.equals(command.boundedContext())
                || consults.stream().anyMatch(consult -> new Sender(aggregate, command).publishes(consult.event()));
    }

    private static Stream<Sender> senders(Model model) {
        return model.aggregates().stream().flatMap(aggregate -> aggregate.commands().stream().map(command -> new Sender(aggregate, command)));
    }

    private static Comparison comparison(FeelNode node, Event event, List<String> keys) {
        if (!(node instanceof FeelNode.Binary binary) || !binary.operator().equals("=")) {
            throw new CriteriaException("only \"=\" comparisons are allowed");
        }
        boolean fieldFirst = eventField(binary.left()) != null;
        String field = fieldFirst ? eventField(binary.left()) : eventField(binary.right());
        if (field == null) {
            throw new CriteriaException("a comparison needs event.<field> on one side");
        }
        if (!event.data().has(field)) {
            throw new CriteriaException("\"" + event.name() + "\" has no data property \"" + field + "\"");
        }
        return switch (fieldFirst ? binary.right() : binary.left()) {
            case FeelNode.Id id when keys.contains(id.name()) -> new Comparison(field, id.name(), null);
            case FeelNode.Id id -> throw new CriteriaException("\"" + id.name() + "\" is not a key of identifiedBy");
            case FeelNode.Str text -> new Comparison(field, null, text.value());
            case FeelNode.Num number -> new Comparison(field, null, number.value());
            case FeelNode.Bool bool -> new Comparison(field, null, bool.value());
            default -> throw new CriteriaException("the other side must be a key or a literal");
        };
    }

    private static String eventField(FeelNode node) {
        return node instanceof FeelNode.Path path && path.target() instanceof FeelNode.Id id && id.name().equals("event") ? path.property() : null;
    }

    private static List<List<Comparison>> alternatives(FeelNode node, Event event, List<String> keys) {
        return switch (node) {
            case FeelNode.Or or -> Stream.concat(alternatives(or.left(), event, keys).stream(), alternatives(or.right(), event, keys).stream()).toList();
            case FeelNode.And and -> {
                List<List<Comparison>> right = alternatives(and.right(), event, keys);
                yield alternatives(and.left(), event, keys).stream()
                        .flatMap(first -> right.stream().map(second -> Stream.concat(first.stream(), second.stream()).toList())).toList();
            }
            default -> List.of(List.of(comparison(node, event, keys)));
        };
    }

    /** The types of the keys: of the commands that are bound to the boundary, else of the fields a key is compared with. */
    private static Map<String, FeelType> keyTypes(Boundary boundary, Model model) {
        List<Map<String, FeelType>> scopes = new ArrayList<>();
        Map<String, FeelType> texts = new LinkedHashMap<>();
        boundary.keys().stream().filter(key -> !key.source().equals("command-payload")).forEach(key -> texts.put(key.name(), FeelType.STRING));
        scopes.add(texts);
        senders(model).map(Sender::command).filter(command -> isBound(command, boundary)).forEach(command -> {
            Map<String, FeelType> fields = FeelType.scope(command.data());
            Map<String, FeelType> given = new LinkedHashMap<>();
            boundary.keys().stream().filter(key -> fields.containsKey(key.field())).forEach(key -> given.put(key.name(), fields.get(key.field())));
            scopes.add(given);
        });
        return FeelType.union(scopes);
    }

    private static boolean isBound(Command command, Boundary boundary) {
        return boundary.name().equals(command.boundary()) && boundary.boundedContext().equals(command.boundedContext());
    }

    static BoundaryPlan of(Boundary boundary, Model model, Findings findings) {
        String at = ": boundary \"" + boundary.name() + "\": ";
        if (!boundary.feel()) {
            findings.warn("0007 W4" + at + "its rules are prose, so it is not compiled and checks nothing");
            return null;
        }
        List<String> keys = boundary.keys().stream().map(Boundary.Key::name).toList();
        for (Boundary.Key key : boundary.keys()) {
            if (RESERVED_KEYS.contains(key.name()) || key.name().contains("-")) {
                findings.error("0007 E3" + at + "key \"" + key.name() + "\" cannot be used in FEEL");
            }
            if (key.source().equals("generated") && !"uuid".equals(key.generator())) {
                findings.error("0007 E8" + at + "key \"" + key.name() + "\" names the generator \"" + key.generator() + "\", only \"uuid\" is known");
            }
        }
        Map<String, FeelType> keyTypes = keyTypes(boundary, model);
        List<Consult> consults = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Set<String> compared = new HashSet<>();
        for (Boundary.Consult consult : boundary.consults()) {
            if (!seen.add(consult.event())) {
                findings.error("0007 E4" + at + "event \"" + consult.event() + "\" is consulted twice");
            }
            if (!consult.boundedContext().equals(boundary.boundedContext())) {
                findings.error("0007 E5" + at + "event \"" + consult.event() + "\" lies in another bounded context");
            }
            Event event = model.event(consult.boundedContext(), consult.aggregate(), consult.event());
            if (event == null) {
                findings.error("0007 E1" + at + "consulted event \"" + consult.event() + "\" does not exist");
                continue;
            }
            Map<String, FeelType> fields = FeelType.scope(event.data());
            Map<String, FeelType> scope = keyScope(keys, keyTypes);
            scope.put("event", FeelType.object(fields));
            Feel.Read read = Feel.read(consult.criteria(), scope, FeelType.PREDICATE);
            String wrong = String.join(", ", read.errors());
            List<List<Comparison>> alternatives = List.of();
            if (read.node() != null) {
                try {
                    alternatives = alternatives(read.node(), event, keys);
                } catch (CriteriaException unfit) {
                    wrong = unfit.getMessage();
                }
            }
            if (!wrong.isEmpty()) {
                findings.error("0007 E1" + at + "criteria of \"" + consult.event() + "\": " + wrong);
                continue;
            }
            // A key is what it is compared with: the next criteria and the invariants see its type.
            alternatives.stream().flatMap(List::stream).filter(each -> each.key() != null).forEach(each -> {
                compared.add(each.key());
                keyTypes.putIfAbsent(each.key(), fields.get(each.field()));
            });
            consults.add(new Consult(event, read.node(), alternatives));
        }
        BoundaryPlan plan = new BoundaryPlan(
                boundary.name(), boundary.boundedContext(), boundary.keys(), consults, invariants(boundary, consults, keyScope(keys, keyTypes), at, findings));
        plan.coverage(model, compared, at, findings);
        return plan;
    }

    private static Map<String, FeelType> keyScope(List<String> keys, Map<String, FeelType> types) {
        Map<String, FeelType> scope = new LinkedHashMap<>();
        keys.forEach(key -> scope.put(key, types.getOrDefault(key, FeelType.ANY)));
        return scope;
    }

    private static List<CompiledRule> invariants(
            Boundary boundary, List<Consult> consults, Map<String, FeelType> scope, String at, Findings findings) {
        scope.put("events", FeelType.list(FeelType.object(Map.of(
                "type", FeelType.text(boundary.consults().stream().map(Boundary.Consult::event).toList()),
                "data", FeelType.object(FeelType.union(consults.stream().map(consult -> FeelType.scope(consult.event().data())).toList()))))));
        List<CompiledRule> invariants = new ArrayList<>();
        for (NamedRule rule : boundary.invariants()) {
            Feel.Read read = Feel.read(rule.rule(), scope, FeelType.PREDICATE);
            read.errors().forEach(error -> findings.error("0007 E2" + at + "invariant \"" + rule.name() + "\": " + error));
            if (read.node() != null) {
                invariants.add(new CompiledRule(rule.name(), read.node()));
                if (Feel.readsClock(read.node())) {
                    findings.warn("0007 W5" + at + "invariant \"" + rule.name() + "\" reads the clock, so time alone can break it");
                }
            }
        }
        return invariants;
    }

    private void coverage(Model model, Set<String> compared, String at, Findings findings) {
        if (invariants.isEmpty()) {
            findings.warn("0007 W1" + at + "no invariants, so it checks nothing");
        }
        List<Sender> publishers = senders(model).filter(sender -> consults.stream().anyMatch(consult -> sender.publishes(consult.event()))).toList();
        consults.stream().map(Consult::event).filter(event -> publishers.stream().noneMatch(sender -> sender.publishes(event)))
                .forEach(event -> findings.warn("0007 W2" + at + "no command publishes \"" + event.name() + "\""));
        if (publishers.stream().anyMatch(sender -> !name.equals(sender.command().boundary()))) {
            keys.stream().filter(key -> key.source().equals("command-payload") && !compared.contains(key.name())).forEach(key -> findings.warn(
                    "0007 W3" + at + "key \"" + key.name() + "\" appears in no criteria, so a command of an aggregate cannot fill it"));
        }
    }

    /** The gate of the commands bound to a boundary (0007 section 8), also for a boundary that is prose. */
    static Findings boundCommands(Model model) {
        Findings findings = new Findings();
        senders(model).filter(sender -> sender.command().boundary() != null).forEach(sender -> {
            Command command = sender.command();
            String at = ": command \"" + command.name() + "\": ";
            Boundary boundary = model.boundaries().stream().filter(each -> isBound(command, each)).findFirst().orElse(null);
            if (boundary == null) {
                findings.error("0007 E7" + at + "the boundary \"" + command.boundary() + "\" does not exist in \"" + command.boundedContext() + "\"");
                return;
            }
            for (Boundary.Key key : boundary.keys()) {
                if (key.source().equals("command-payload")) {
                    Field field = command.data().field(key.field());
                    if (field == null) {
                        findings.error("0007 E6" + at + "it has no \"" + key.field() + "\" for the key \"" + key.name() + "\"");
                    } else if (!field.required() && !field.hasDefault()) {
                        findings.error("0007 E6" + at + "\"" + key.field() + "\" fills the key \"" + key.name() + "\" and is not required");
                    }
                }
            }
            command.publishes().stream().map(sender.aggregate()::event).filter(Objects::nonNull).forEach(event -> {
                for (Field field : event.data().fields()) {
                    Field given = command.data().field(field.name());
                    Boundary.Key key = boundary.keys().stream().filter(each -> each.name().equals(field.name())).findFirst().orElse(null);
                    if (field.required() && !field.hasDefault() && key == null && (given == null || !given.required() && !given.hasDefault())) {
                        findings.error("0007 E9" + at + "nothing fills the required \"" + field.name() + "\" of \"" + event.name() + "\"");
                    }
                    String other = givenType(command, given, key).mismatch(FeelType.ofSchema(field.schema()));
                    if (other != null) {
                        findings.error("0007 E9" + at + "what fills \"" + field.name() + "\" of \"" + event.name() + "\" " + other);
                    }
                }
            });
        });
        return findings;
    }

    /** The type of what gives a field of a free-standing event its value: the command, else the key of its name. */
    private static FeelType givenType(Command command, Field given, Boundary.Key key) {
        Field field = given != null || key == null || !key.source().equals("command-payload") ? given : command.data().field(key.field());
        return field != null ? FeelType.ofSchema(field.schema()) : key == null ? FeelType.ANY : FeelType.STRING;
    }
}
