package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Lifecycle;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager;
import io.github.rsweet.esdm2opencqrs.plan.PmPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Proposal 0006: a process manager becomes one component that reads its feed as a subscription of its
 * own, keeps one document per instance (state, armed timers, position, the
 * commands still to send) and fires due timers from a poller. A reaction commits that one
 * document, so its parts land together or not at all, and only then are its commands sent.
 */
final class ProcessManagerEmitter {

    private ProcessManagerEmitter() {}

    static void emit(GeneratedProject project, Model model, String basePackage) {
        for (ProcessManager manager : model.processManagers()) {
            PmPlan plan = PmPlan.of(manager, model);
            if (plan == null) {
                continue;
            }
            OpenCqrsAdapter.emitRuntime(project, basePackage, "Dyn", "Numbers", "ProcessManager", "ProcessEngine");
            emitManager(project, model, basePackage, plan);
        }
    }

    private static void emitManager(
            GeneratedProject project, Model model, String basePackage, PmPlan plan) {
        ProcessManager manager = plan.manager();
        String pkg = basePackage + ".processes";
        String type = Naming.typeName(manager.name()) + "ProcessManager";
        Set<String> imports = new TreeSet<>();
        List<String> feed = new ArrayList<>();
        List<String> starts = new ArrayList<>();
        List<String> types = new ArrayList<>();
        for (Event event : plan.feed()) {
            String stored = Q.string(event.type());
            feed.add(stored);
            types.add("                Map.entry(" + stored + ", " + OpenCqrsAdapter.writePackage(basePackage, model.aggregate(event.boundedContext(), event.aggregate()))
                    + ".events." + Naming.typeName(event.name()) + "Event.class)");
            if (plan.starts().contains(event)) {
                starts.add(stored);
            }
        }

        Map<String, String> senders = new TreeMap<>();
        Map<String, String> sends = new TreeMap<>();
        List<String> reactions = new ArrayList<>();
        for (PmPlan.Reaction reaction : plan.reactions()) {
            reactions.add(reaction(basePackage, reaction, senders, sends));
        }

        List<String> defaults = new ArrayList<>();
        for (Field field : manager.state().fields()) {
            defaults.add("        defaults.put(" + Q.string(field.name()) + ", "
                    + (field.hasDefault() ? JavaTypes.literal(field.jsonType(), field.defaultValue()) : "null") + ");");
        }
        List<String> timers = new ArrayList<>();
        for (ProcessManager.Timer timer : manager.timers()) {
            timers.add("                Map.entry(" + Q.string(timer.name()) + ", " + (timer.at() != null
                    ? "new Timer(0, null, " + Q.string(timer.at()) + ")"
                    : "new Timer(" + timer.afterValue() + ", ChronoUnit." + unit(timer.afterUnit()) + ", null)") + ")");
        }
        FeelDyn state = new FeelDyn(basePackage, root -> root.equals("state") ? "(Object) state" : null);
        List<String> ends = plan.ends().stream()
                .map(end -> "                (state, event) -> " + state.test(end.node())).toList();

        List<String> lines = new ArrayList<>();
        lines.add("package " + pkg + ";");
        lines.add("");
        senders.forEach((sender, qualified) -> imports.add(qualified));
        for (String support : List.of("ProcessEngine", "ProcessManager", "ProcessManager.Definition", "ProcessManager.Emit",
                "ProcessManager.FeedEvent", "ProcessManager.Reaction", "ProcessManager.Timer", "Registry", "Store", "Subscription", "Times")) {
            imports.add(basePackage + ".support." + support);
        }
        imports.addAll(List.of("java.time.temporal.ChronoUnit", "java.util.LinkedHashMap", "java.util.List", "java.util.Map",
                "org.springframework.data.mongodb.core.MongoTemplate", "org.springframework.stereotype.Component"));
        imports.forEach(name -> lines.add("import " + name + ";"));
        lines.add("");
        lines.add("/** Process manager {@code " + manager.name() + "} (proposal 0006). */");
        lines.add("@Component");
        lines.add("public class " + type + " implements Subscription.Definition {");
        lines.add("");
        lines.add("    public static final Definition DEFINITION = new Definition(" + Q.string(manager.name()) + ", "
                + Q.string(Naming.memberName(manager.correlationField())) + ", defaults(),");
        lines.add("            List.of(" + String.join(", ", feed) + "),");
        lines.add("            List.of(" + String.join(", ", starts) + "),");
        lines.add("            List.of(" + (ends.isEmpty() ? "" : "\n" + String.join(",\n", ends)) + "),");
        lines.add("            Map.ofEntries(" + (timers.isEmpty() ? "" : "\n" + String.join(",\n", timers)) + "),");
        lines.add("            List.of(" + (reactions.isEmpty() ? "" : "\n" + String.join(",\n", reactions)) + "));");
        lines.add("");
        lines.add("    private static Map<String, Object> defaults() {");
        lines.add("        Map<String, Object> defaults = new LinkedHashMap<>();");
        lines.addAll(defaults);
        lines.add("        return defaults;");
        lines.add("    }");
        lines.add("");
        lines.add("    private static Map<String, Object> data(Object... fields) {");
        lines.add("        Map<String, Object> data = new LinkedHashMap<>();");
        lines.add("        for (int i = 0; i < fields.length; i += 2) {");
        lines.add("            data.put((String) fields[i], fields[i + 1]);");
        lines.add("        }");
        lines.add("        return data;");
        lines.add("    }");
        lines.add("");
        lines.add("    private final ProcessEngine engine;");
        lines.add("");
        List<String> parameters = new ArrayList<>(List.of("MongoTemplate mongo", "Store store", "Registry registry"));
        senders.forEach((sender, qualified) -> parameters.add(qualified.substring(qualified.lastIndexOf('.') + 1) + " " + sender));
        lines.add("    public " + type + "(" + String.join(", ", parameters) + ") {");
        lines.add("        this.engine = new ProcessEngine(DEFINITION, mongo.getDb(), (type, data, meta) -> {");
        lines.add("            switch (type) {");
        sends.forEach((sent, call) -> lines.add("                case " + Q.string(sent) + " -> " + call + ";"));
        lines.add("                default -> throw new IllegalStateException(\"" + manager.name() + " sends no \" + type);");
        lines.add("            }");
        lines.add("        }, Subscription.feed(DEFINITION.id(), store, registry));");
        lines.add("    }");
        lines.add("");
        for (String[] call : new String[][] {{"prepare", "prepare"}, {"begin", "start"}, {"stop", "stop"}}) {
            lines.add("    @Override");
            lines.add("    public void " + call[0] + "() {");
            lines.add("        engine." + call[1] + "();");
            lines.add("    }");
            lines.add("");
        }
        lines.remove(lines.size() - 1);
        lines.add("");
        lines.add("    @Override");
        lines.add("    public String id() {");
        lines.add("        return DEFINITION.id();");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public String formerId() {");
        lines.add("        return " + Q.string("process-" + manager.name()) + ";");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public Subscription.Start start() {");
        lines.add("        return Subscription.Start.END;");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public Map<String, Class<?>> types() {");
        lines.add("        return Map.ofEntries(");
        lines.add(String.join(",\n", types) + ");");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public boolean takes(Subscription.Event raw) {");
        lines.add("        return ProcessManager.key(DEFINITION, raw.payload()) != null;");
        lines.add("    }");
        lines.add("");
        lines.add("    /** Instances react side by side, the events of one instance in feed order. */");
        lines.add("    @Override");
        lines.add("    public Object key(Object event, Subscription.Event raw) {");
        lines.add("        return ProcessManager.key(DEFINITION, raw.payload());");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public void handle(Object event, Subscription.Event raw) {");
        lines.add("        engine.handle(new FeedEvent(raw.id(), raw.position(), raw.type(), Times.text(raw.time()), raw.payload()));");
        lines.add("    }");
        lines.add("}");
        project.add(Naming.sourcePath(pkg, type), String.join("\n", lines) + "\n");
    }

    private static String reaction(String basePackage, PmPlan.Reaction reaction, Map<String, String> senders, Map<String, String> sends) {
        boolean timer = reaction.source().timer() != null;
        FeelDyn values = new FeelDyn(basePackage, root -> switch (root) {
            case "state" -> "(Object) state";
            case "event" -> timer ? null : "(Object) event";
            default -> null;
        });
        String condition = reaction.condition() == null ? "null" : "(state, event) -> " + values.test(reaction.condition());
        String set = reaction.set().isEmpty() ? "null" : "(state, event) -> " + data(reaction.set(), values);
        List<String> emits = new ArrayList<>();
        List<String> payloads = new ArrayList<>();
        for (PmPlan.Emit emit : reaction.emits()) {
            Aggregate aggregate = emit.aggregate();
            Command target = emit.command();
            String senderType = Naming.typeName(aggregate.name()) + "Commands";
            String qualified = OpenCqrsAdapter.writePackage(basePackage, aggregate) + "." + senderType;
            String sender = Naming.memberName(aggregate.name()) + "Commands";
            senders.put(sender, qualified);
            String commandType = OpenCqrsAdapter.commandType(target);
            sends.put(commandType, sender + ".run" + Naming.typeName(target.name()) + "(data, meta)");
            emits.add("new Emit(" + Q.string(target.name()) + ", " + Q.string(commandType) + ", "
                    + (target.lifecycle() == Lifecycle.CREATE && target.data().has(aggregate.identityField())
                            ? Q.string(Naming.memberName(aggregate.identityField())) : "null") + ")");
            payloads.add(payload(emit.value(), values));
        }
        return "                new Reaction(" + (timer ? "null, " + Q.string(reaction.source().timer())
                        : Q.string(reaction.event().type()) + ", null") + ",\n"
                + "                        " + condition + ",\n"
                + "                        " + set + ",\n"
                + "                        List.of(" + quoted(reaction.source().cancelTimers()) + "), List.of(" + quoted(reaction.source().setTimers()) + "),\n"
                + "                        List.of(" + String.join(", ", emits) + "),\n"
                + "                        " + (payloads.isEmpty() ? "null"
                        : "(state, event) -> java.util.Arrays.asList(" + String.join(", ", payloads) + ")") + ")";
    }

    /** A payload, null for no command, or a choice between both. */
    private static String payload(PmPlan.EmitValue value, FeelDyn values) {
        return switch (value) {
            case PmPlan.EmitValue.Nothing ignored -> "null";
            case PmPlan.EmitValue.Payload payload -> data(payload.fields(), values);
            case PmPlan.EmitValue.Choice choice -> "(" + values.test(choice.condition()) + " ? " + payload(choice.whenTrue(), values)
                    + " : " + payload(choice.whenFalse(), values) + ")";
        };
    }

    private static String data(Map<String, FeelNode> fields, FeelDyn values) {
        return "data(" + fields.entrySet().stream().map(field -> "\n                                " + Q.string(field.getKey()) + ", "
                + values.value(field.getValue())).collect(java.util.stream.Collectors.joining(",")) + ")";
    }

    private static String quoted(List<String> names) {
        return names.stream().map(Q::string).collect(java.util.stream.Collectors.joining(", "));
    }

    static String convert(String dyn, Field field, String value) {
        return switch (field.jsonType()) {
            case "string" -> dyn + ".asString(" + value + ")";
            case "integer" -> dyn + ".asLong(" + value + ")";
            case "number" -> dyn + ".asDouble(" + value + ")";
            case "boolean" -> dyn + ".asBoolean(" + value + ")";
            case "array" -> dyn + ".asList(" + value + ")";
            case "object" -> dyn + ".asMap(" + value + ")";
            default -> value;
        };
    }

    private static String unit(String unit) {
        return switch (unit == null ? "seconds" : unit) {
            case "seconds", "second" -> "SECONDS";
            case "minutes", "minute" -> "MINUTES";
            case "hours", "hour" -> "HOURS";
            case "days", "day" -> "DAYS";
            case "weeks", "week" -> "WEEKS";
            case "months", "month" -> "MONTHS";
            case "years", "year" -> "YEARS";
            default -> throw new IllegalStateException("unknown timer unit " + unit);
        };
    }
}
