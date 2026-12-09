package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.feel.ContextLiteral;
import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelException;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.feel.FeelType;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Lifecycle;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager.CommandRef;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager.EventRef;
import io.github.rsweet.esdm2opencqrs.model.Query.NamedRule;
import io.github.rsweet.esdm2opencqrs.model.StateMachine;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A process manager (proposal 0006) resolved for code generation; its rules are checked, so they can be compiled. */
public record PmPlan(ProcessManager manager, List<Event> feed, List<Event> starts, List<CompiledRule> ends, List<Reaction> reactions) {

    /** What a reaction sends: a payload, nothing, or {@code if} over both at any depth. */
    public sealed interface EmitValue {

        record Nothing() implements EmitValue {}

        record Payload(Map<String, FeelNode> fields) implements EmitValue {}

        record Choice(FeelNode condition, EmitValue whenTrue, EmitValue whenFalse) implements EmitValue {}
    }

    public record Emit(Aggregate aggregate, Command command, EmitValue value) {}

    /** {@code event} is null for a reaction on a timer, {@code condition} for one without. */
    public record Reaction(ProcessManager.Reaction source, Event event, FeelNode condition, Map<String, FeelNode> set, List<Emit> emits) {}

    private static final List<String> UNITS = List.of("seconds", "minutes", "hours", "days", "weeks", "months", "years");

    /** The plan of a process manager, null for one in prose. */
    public static PmPlan of(ProcessManager manager, Model model) {
        return of(manager, model, new Findings());
    }

    static PmPlan of(ProcessManager manager, Model model, Findings findings) {
        if (!manager.feel()) {
            findings.warn("0006 W5: process manager \"" + manager.name() + "\": its rules are prose, so it is not compiled");
            return null;
        }
        return new Check(manager, model, findings).plan();
    }

    private static final class Check {

        private static final Pattern WORD = Pattern.compile("\"[^\"]*\"|[(\\[{]|[)\\]}]|[A-Za-z_][A-Za-z0-9_]*");

        /** A rule with the scope it has, to ask later which state fields it needs. */
        private record Rule(String source, String where, Event event) {}

        private final ProcessManager manager;
        private final Model model;
        private final Findings findings;
        private final Map<String, FeelType> state;
        private final Map<String, Event> feed = new LinkedHashMap<>();
        private final List<Rule> rules = new ArrayList<>();

        Check(ProcessManager manager, Model model, Findings findings) {
            this.manager = manager;
            this.model = model;
            this.findings = findings;
            this.state = FeelType.scope(manager.state());
        }

        private void fail(String code, String message) {
            findings.error("0006 " + code + ": process manager \"" + manager.name() + "\": " + message);
        }

        private void warn(String code, String message) {
            findings.warn("0006 " + code + ": process manager \"" + manager.name() + "\": " + message);
        }

        PmPlan plan() {
            if (!"at-least-once".equals(manager.deliveryGuarantee()) || !"self".equals(manager.idempotencyOwner())) {
                fail("E9", "only deliveryGuarantee at-least-once with idempotency.owner self is compiled");
            }
            if (!"event-field".equals(manager.correlationSource())) {
                fail("E9", "only correlatedBy.source event-field is known");
            }
            List<Event> starts = new ArrayList<>();
            for (EventRef ref : manager.startsWhen()) {
                Event event = event(ref);
                if (event != null && !starts.contains(event)) {
                    starts.add(event);
                }
            }
            manager.timers().forEach(this::timer);
            List<Reaction> reactions = reactions();
            List<CompiledRule> ends = ends();
            neverSet(reactions);
            warnings(starts, reactions);
            return new PmPlan(manager, List.copyOf(feed.values()), starts, ends, reactions);
        }

        private Event event(EventRef ref) {
            Event event = model.event(ref);
            if (event == null) {
                fail("E1", "event \"" + ref.event() + "\" does not exist");
                return null;
            }
            Field key = event.data().field(manager.correlationField());
            if (key == null) {
                fail("E1", "\"" + manager.correlationField() + "\" is not a data property of \"" + event.name() + "\"");
            } else if (!key.required()) {
                fail("E1", "\"" + manager.correlationField() + "\" is not required in \"" + event.name() + "\"");
            }
            feed.put(event.type(), event);
            return event;
        }

        private boolean isTimer(String name) {
            return manager.timers().stream().anyMatch(timer -> timer.name().equals(name));
        }

        private void timer(ProcessManager.Timer timer) {
            if (timer.at() != null) {
                Field field = manager.state().field(timer.at());
                if (field == null || !field.jsonType().equals("string") || !"date-time".equals(field.format())) {
                    fail("E3", "timer \"" + timer.name() + "\" reads \"" + timer.at() + "\", not a date-time string");
                }
            } else if (!UNITS.contains(timer.afterUnit())) {
                fail("E3", "timer \"" + timer.name() + "\" has the unit \"" + timer.afterUnit() + "\"");
            }
        }

        // ---- reactions --------------------------------------------------------------------------------------

        private List<Reaction> reactions() {
            List<Reaction> reactions = new ArrayList<>();
            Set<String> triggers = new HashSet<>();
            for (ProcessManager.Reaction reaction : manager.reactions()) {
                Event event = reaction.when() == null ? null : event(reaction.when());
                String trigger = reaction.timer() != null ? "timer:" + reaction.timer() : "event:" + (event == null ? reaction.when().event() : event.type());
                if (!triggers.add(trigger)) {
                    fail("E4", "trigger " + trigger + " appears in more than one reaction");
                }
                Set<String> named = new LinkedHashSet<>(reaction.setTimers());
                named.addAll(reaction.cancelTimers());
                if (reaction.timer() != null) {
                    named.add(reaction.timer());
                }
                named.stream().filter(timer -> !isTimer(timer)).forEach(timer -> fail("E2", "timer \"" + timer + "\" is not declared"));
                try {
                    reactions.add(reaction(reaction, event, "reaction on " + trigger));
                } catch (FeelException syntax) {
                    fail("E5", "reaction on " + trigger + ": " + syntax.getMessage());
                }
            }
            return reactions;
        }

        private Reaction reaction(ProcessManager.Reaction reaction, Event event, String where) {
            Map<String, String> entries = ContextLiteral.entries(reaction.rule());
            entries.keySet().stream().filter(key -> !List.of("condition", "set", "emit").contains(key))
                    .forEach(key -> fail("E5", where + ": \"" + key + "\" is not condition, set or emit"));
            FeelNode condition = entries.containsKey("condition")
                    ? checked(entries.get("condition"), where + ": condition", event, "E5", FeelType.PREDICATE) : null;
            Map<String, FeelNode> set = new LinkedHashMap<>();
            if (entries.containsKey("set")) {
                ContextLiteral.entries(entries.get("set")).forEach((property, value) -> {
                    if (!manager.state().has(property)) {
                        fail("E5", where + ": set names \"" + property + "\", not a state property");
                    }
                    set.put(property, checked(value, where + ": set " + property, event, "E7", state.getOrDefault(property, FeelType.ANY_VALUE)));
                });
            }
            return new Reaction(reaction, event, condition, set, emits(reaction, event, entries.get("emit"), where));
        }

        private Map<String, FeelType> scope(Event event) {
            Map<String, FeelType> scope = new LinkedHashMap<>();
            scope.put("state", FeelType.object(state));
            if (event != null) {
                scope.put("event", FeelType.object(FeelType.scope(event.data())));
            }
            return scope;
        }

        private FeelNode checked(String source, String where, Event event, String code, FeelType wanted) {
            FeelNode node = Feel.parse(source);
            rules.add(new Rule(source, where, event));
            // A name that is not there has its own code; what a rule gives belongs to the rule.
            Feel.check(node, scope(event), wanted).forEach(error ->
                    fail(code.equals("E5") && error.startsWith("unknown field") ? "E7" : code, where + ": " + error));
            return node;
        }

        private List<Emit> emits(ProcessManager.Reaction reaction, Event event, String source, String where) {
            List<String> names = reaction.emits().stream().map(CommandRef::command).toList();
            if (source == null) {
                if (!names.isEmpty()) {
                    fail("E6", where + ": the rule has no emit entry for \"" + String.join("\", \"", names) + "\"");
                }
                return List.of();
            }
            Map<String, String> entries = ContextLiteral.entries(source);
            if (names.size() != entries.size() || !new TreeSet<>(names).equals(new TreeSet<>(entries.keySet()))) {
                fail("E6", where + ": emit keys are not exactly the emits commands");
            }
            List<Emit> emits = new ArrayList<>();
            for (CommandRef ref : reaction.emits()) {
                Command command = model.command(ref);
                if (command == null) {
                    fail("E6", where + ": command \"" + ref.command() + "\" does not exist");
                } else if (entries.containsKey(ref.command())) {
                    emits.add(new Emit(model.aggregate(ref), command, value(entries.get(ref.command()).trim(), command, event, where)));
                }
            }
            return emits;
        }

        /** A payload, {@code null} for no command, or {@code if} over both, at any depth (0006 section 1). */
        private EmitValue value(String source, Command command, Event event, String where) {
            if (source.equals("null")) {
                return new EmitValue.Nothing();
            }
            if (source.startsWith("{")) {
                return payload(source, command, event, where);
            }
            if (!source.matches("(?s)if\\b.*")) {
                throw new FeelException("an emit value is a context, null, or \"if c then ... else ...\" of both");
            }
            int[] at = branches(source);
            return new EmitValue.Choice(
                    checked(source.substring(2, at[0]), where + ": emit " + command.name(), event, "E7", FeelType.PREDICATE),
                    value(source.substring(at[0] + 4, at[1]).trim(), command, event, where),
                    value(source.substring(at[1] + 4).trim(), command, event, where));
        }

        private EmitValue payload(String source, Command command, Event event, String where) {
            Map<String, FeelType> types = FeelType.scope(command.data());
            Map<String, FeelNode> fields = new LinkedHashMap<>();
            ContextLiteral.entries(source).forEach((field, value) -> {
                if (!command.data().has(field)) {
                    fail("E6", where + ": \"" + field + "\" is not a field of \"" + command.name() + "\"");
                }
                fields.put(field, checked(
                        value, where + ": " + command.name() + "." + field, event, "E7", types.getOrDefault(field, FeelType.ANY_VALUE)));
            });
            command.data().fields().stream().filter(field -> field.required() && !field.hasDefault() && !fields.containsKey(field.name()))
                    .forEach(field -> fail("E6", where + ": \"" + command.name() + "\" needs \"" + field.name() + "\""));
            return new EmitValue.Payload(fields);
        }

        /** Where the {@code then} and the {@code else} of a leading {@code if} stand, past the nested ones and the texts. */
        private static int[] branches(String source) {
            int[] found = {-1, -1};
            Deque<String> open = new ArrayDeque<>();
            int depth = 0;
            for (Matcher words = WORD.matcher(source); words.find();) {
                String word = words.group();
                if ("([{".contains(word)) {
                    depth++;
                } else if (")]}".contains(word)) {
                    depth--;
                } else if (depth == 0 && word.equals("if")) {
                    open.push(word);
                } else if (depth == 0 && (word.equals("then") || word.equals("else"))) {
                    String before = word.equals("then") ? "if" : "then";
                    while (!open.isEmpty() && !open.peek().equals(before)) {
                        open.pop();
                    }
                    if (open.isEmpty()) {
                        break;
                    }
                    open.pop();
                    open.push(word);
                    if (open.size() == 1) {
                        found[word.equals("then") ? 0 : 1] = words.start();
                    }
                }
            }
            if (found[0] < 0 || found[1] < found[0]) {
                throw new FeelException("\"if\" needs \"then\" and \"else\"");
            }
            return found;
        }

        // ---- the whole --------------------------------------------------------------------------------------

        private List<CompiledRule> ends() {
            List<CompiledRule> ends = new ArrayList<>();
            for (NamedRule end : manager.endsWhen()) {
                String where = "endsWhen " + end.name();
                try {
                    ends.add(new CompiledRule(end.name(), checked(end.rule(), where, null, "E8", FeelType.PREDICATE)));
                } catch (FeelException syntax) {
                    fail("E8", where + ": " + syntax.getMessage());
                }
            }
            return ends;
        }

        /** 0006 E10: a rule or a timer over a state field that no reaction sets would read null for ever. */
        private void neverSet(List<Reaction> reactions) {
            Set<String> set = new HashSet<>(Set.of(manager.correlationField()));
            reactions.forEach(reaction -> set.addAll(reaction.set().keySet()));
            for (Field field : manager.state().fields()) {
                if (field.hasDefault() || set.contains(field.name())) {
                    continue;
                }
                Set<String> places = new LinkedHashSet<>();
                rules.stream().filter(rule -> Feel.needs(rule.source(), scope(rule.event()), "state", field.name())).map(Rule::where).forEach(places::add);
                manager.timers().stream().filter(timer -> field.name().equals(timer.at()))
                        .forEach(timer -> places.add("timer \"" + timer.name() + "\""));
                places.forEach(place -> fail("E10", place + ": no reaction sets \"" + field.name() + "\" and it has no default"));
            }
        }

        private void warnings(List<Event> starts, List<Reaction> reactions) {
            starts.stream().filter(start -> reactions.stream().noneMatch(reaction -> reaction.event() == start))
                    .forEach(start -> warn("W1", "start event " + start.type() + " has no reaction"));
            for (ProcessManager.Timer timer : manager.timers()) {
                boolean armed = manager.reactions().stream().anyMatch(reaction -> reaction.setTimers().contains(timer.name()));
                boolean handled = manager.reactions().stream().anyMatch(reaction -> timer.name().equals(reaction.timer()));
                if (!armed || !handled) {
                    warn("W2", "timer \"" + timer.name() + "\" is never armed or never handled");
                }
            }
            // A repeated create meets its own stream, so the store refuses it.
            reactions.stream().flatMap(reaction -> reaction.emits().stream()).filter(emit -> emit.command().lifecycle() != Lifecycle.CREATE).forEach(emit -> {
                StateMachine machine = emit.aggregate().stateMachine();
                if (machine == null) {
                    warn("W3", "\"" + emit.command().name() + "\" may apply twice: its aggregate has no state machine");
                } else if (admittedAgain(machine, emit.command())) {
                    warn("W3", "\"" + emit.command().name() + "\" may apply twice: its own target state admits it again");
                }
            });
            if (!manager.state().has(manager.correlationField())) {
                warn("W4", "the state does not declare \"" + manager.correlationField() + "\"");
            }
        }

        private static boolean admittedAgain(StateMachine machine, Command command) {
            List<String> from = List.copyOf(machine.admittedIn(command.name()));
            List<String> after = from;
            for (String event : command.publishes()) {
                String target = machine.transitionTarget(event);
                after = target == null ? after : List.of(target);
            }
            return after.stream().anyMatch(from::contains);
        }
    }
}
