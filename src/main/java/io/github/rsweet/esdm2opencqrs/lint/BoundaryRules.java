package io.github.rsweet.esdm2opencqrs.lint;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelException;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Boundary;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Model;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The proposal 0007 rules of a FEEL boundary (E1 to E6, W1 to W3), and the type of each key for the invariant gate. */
public final class BoundaryRules {

    private static final List<String> RESERVED_KEYS = List.of("event", "events", "type", "data");

    private BoundaryRules() {}

    /** One {@code event.<field> = <key or literal>} of a criteria; {@code key} is null for a literal. */
    private record Comparison(String field, String key) {}

    private static final class CriteriaError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CriteriaError(String message) {
            super(message);
        }
    }

    /** Findings as "0007 error ..." or "0007 warning ...", in model order. */
    public static List<String> findings(Model model, Boundary boundary) {
        List<String> found = new ArrayList<>();
        if (!boundary.feel()) {
            return found;
        }
        List<String> keys = boundary.keys().stream().map(Boundary.Key::name).toList();
        for (String key : keys) {
            if (RESERVED_KEYS.contains(key) || key.contains("-")) {
                found.add(error(boundary, "E3", "key \"" + key + "\" cannot be used in FEEL"));
            }
        }
        Set<String> seen = new HashSet<>();
        Set<String> keysInCriteria = new HashSet<>();
        List<Event> consulted = new ArrayList<>();
        for (Boundary.Consult consult : boundary.consults()) {
            if (!seen.add(consult.event())) {
                found.add(error(boundary, "E4", "event \"" + consult.event() + "\" is consulted twice"));
            }
            if (!consult.boundedContext().equals(boundary.boundedContext())) {
                found.add(error(boundary, "E5", "event \"" + consult.event() + "\" lies in another bounded context"));
            }
            Event event = event(model, consult);
            if (event == null) {
                found.add(error(boundary, "E1", "consulted event \"" + consult.event() + "\" does not exist"));
                continue;
            }
            consulted.add(event);
            try {
                for (Comparison comparison : comparisons(Feel.parse(consult.criteria()), event, keys)) {
                    if (comparison.key() != null) {
                        keysInCriteria.add(comparison.key());
                    }
                }
            } catch (CriteriaError | FeelException e) {
                found.add(error(boundary, "E1", "criteria of \"" + consult.event() + "\": " + e.getMessage()));
            }
        }
        for (Boundary.Key key : boundary.keys()) {
            if (!"command-payload".equals(key.source()) || key.field() == null) {
                continue;
            }
            for (Command command : bound(model, boundary)) {
                if (!command.data().has(key.field())) {
                    found.add(error(boundary, "E6", "command \"" + command.name() + "\" lacks \"" + key.field() + "\""));
                }
            }
        }
        if (boundary.invariants().isEmpty()) {
            found.add(warning(boundary, "W1", "no invariants, so it checks nothing"));
        }
        for (Event event : consulted) {
            boolean published = model.aggregates().stream()
                    .anyMatch(aggregate -> aggregate.commands().stream().anyMatch(c -> c.publishes().contains(event.name())));
            if (!published) {
                found.add(warning(boundary, "W2", "no command publishes \"" + event.name() + "\""));
            }
        }
        for (String key : keys) {
            if (!keysInCriteria.contains(key)) {
                found.add(warning(boundary, "W3", "key \"" + key + "\" appears in no criteria"));
            }
        }
        return found;
    }

    /**
     * The type of each key: the consulted event's field it is compared with (0007 section 3), else the payload
     * field of a command the boundary guards or that is bound to it. Never from the boundary's name alone.
     */
    public static Map<String, String> keyTypes(Model model, Boundary boundary) {
        Map<String, String> types = new LinkedHashMap<>();
        List<String> keys = boundary.keys().stream().map(Boundary.Key::name).toList();
        for (Boundary.Consult consult : boundary.consults()) {
            Event event = event(model, consult);
            if (event == null) {
                continue;
            }
            try {
                for (Comparison comparison : comparisons(Feel.parse(consult.criteria()), event, keys)) {
                    Field declared = comparison.key() == null ? null : event.data().field(comparison.field());
                    if (declared != null) {
                        types.put(comparison.key(), declared.jsonType());
                    }
                }
            } catch (CriteriaError | FeelException e) {
                // reported by findings as E1
            }
        }
        List<Command> commands = new ArrayList<>(guarded(model, boundary));
        commands.addAll(bound(model, boundary));
        for (Boundary.Key key : boundary.keys()) {
            if (key.field() == null) {
                continue;
            }
            for (Command command : commands) {
                Field field = command.data().field(key.field());
                if (field != null) {
                    types.putIfAbsent(key.name(), field.jsonType());
                }
            }
        }
        return types;
    }

    private static Event event(Model model, Boundary.Consult consult) {
        Aggregate aggregate = model.aggregate(consult.boundedContext(), consult.aggregate());
        return aggregate == null ? null : aggregate.event(consult.event());
    }

    /** The commands the boundary guards: every command that publishes an event it consults (0007 section 3). */
    private static List<Command> guarded(Model model, Boundary boundary) {
        List<Command> out = new ArrayList<>();
        for (Aggregate aggregate : model.aggregates()) {
            for (Command command : aggregate.commands()) {
                boolean publishesConsulted = boundary.consults().stream().anyMatch(consult ->
                        consult.boundedContext().equals(aggregate.boundedContext()) && consult.aggregate().equals(aggregate.name())
                                && command.publishes().contains(consult.event()));
                if (publishesConsulted) {
                    out.add(command);
                }
            }
        }
        return out;
    }

    /** The commands bound to the boundary itself (same context, the boundary's name as their aggregate). */
    private static List<Command> bound(Model model, Boundary boundary) {
        List<Command> out = new ArrayList<>();
        for (Aggregate aggregate : model.aggregates()) {
            for (Command command : aggregate.commands()) {
                if (boundary.boundedContext().equals(command.boundedContext()) && boundary.name().equals(command.aggregate())) {
                    out.add(command);
                }
            }
        }
        return out;
    }

    // The criteria in disjunctive normal form, flattened: every comparison of every alternative.
    private static List<Comparison> comparisons(FeelNode node, Event event, List<String> keys) {
        List<Comparison> out = new ArrayList<>();
        if (node instanceof FeelNode.Or or) {
            out.addAll(comparisons(or.left(), event, keys));
            out.addAll(comparisons(or.right(), event, keys));
        } else if (node instanceof FeelNode.And and) {
            out.addAll(comparisons(and.left(), event, keys));
            out.addAll(comparisons(and.right(), event, keys));
        } else {
            out.add(comparison(node, event, keys));
        }
        return out;
    }

    private static Comparison comparison(FeelNode node, Event event, List<String> keys) {
        if (!(node instanceof FeelNode.Binary binary) || !binary.operator().equals("=")) {
            throw new CriteriaError("only \"=\" comparisons are allowed");
        }
        FeelNode fieldSide = isEventField(binary.left()) ? binary.left() : isEventField(binary.right()) ? binary.right() : null;
        if (fieldSide == null) {
            throw new CriteriaError("a comparison needs event.<field> on one side");
        }
        FeelNode other = fieldSide == binary.left() ? binary.right() : binary.left();
        String field = ((FeelNode.Path) fieldSide).property();
        if (!event.data().has(field)) {
            throw new CriteriaError("\"" + event.name() + "\" has no data property \"" + field + "\"");
        }
        if (other instanceof FeelNode.Id id) {
            if (!keys.contains(id.name())) {
                throw new CriteriaError("\"" + id.name() + "\" is not a key of identifiedBy");
            }
            return new Comparison(field, id.name());
        }
        if (other instanceof FeelNode.Str || other instanceof FeelNode.Num || other instanceof FeelNode.Bool) {
            return new Comparison(field, null);
        }
        throw new CriteriaError("the other side must be a key or a literal");
    }

    private static boolean isEventField(FeelNode node) {
        return node instanceof FeelNode.Path path && path.target() instanceof FeelNode.Id root && root.name().equals("event");
    }

    private static String error(Boundary boundary, String code, String message) {
        return "0007 error " + code + ": boundary \"" + boundary.name() + "\": " + message;
    }

    private static String warning(Boundary boundary, String code, String message) {
        return "0007 warning " + code + ": boundary \"" + boundary.name() + "\": " + message;
    }
}
