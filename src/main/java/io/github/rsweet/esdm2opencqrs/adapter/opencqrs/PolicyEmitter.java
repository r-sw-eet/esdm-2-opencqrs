package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.Policy;
import io.github.rsweet.esdm2opencqrs.plan.CompiledRule;
import io.github.rsweet.esdm2opencqrs.plan.PolicyPlan;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Emits the policies (proposal 0005): every handled event sends every command, in the order of {@code emits}. */
final class PolicyEmitter {

    private final String basePackage;
    private final PolicyPlan policy;
    private final List<PolicyPlan.Handled> handles;
    private final List<PolicyPlan.Sent> emits;
    private final Map<String, FeelNode> mapping;
    private final FeelDyn fromEvent;

    private PolicyEmitter(String basePackage, PolicyPlan policy) {
        this.basePackage = basePackage;
        this.policy = policy;
        this.handles = policy.handles();
        this.emits = policy.emits();
        this.mapping = policy.mapping();
        this.fromEvent = new FeelDyn(basePackage, name -> "(Object) event.get(" + Q.string(Naming.memberName(name)) + ")");
    }

    static void emit(GeneratedProject project, String basePackage, Model model) {
        for (Policy policy : model.policies()) {
            project.add(Naming.sourcePath(basePackage + ".policies", Naming.typeName(policy.name()) + "Policy"),
                    new PolicyEmitter(basePackage, PolicyPlan.of(policy, model)).source());
        }
    }

    /** What an event gives a command field, as Java over {@code event}; null when nothing does. With a mapping only the mapping counts. */
    private String value(PolicyPlan.Handled from, Field field) {
        if (!mapping.isEmpty()) {
            return mapping.containsKey(field.name()) ? fromEvent.value(mapping.get(field.name())) : null;
        }
        String source = source(from, field);
        return source == null ? null : "event.get(" + Q.string(source) + ")";
    }

    private static String source(PolicyPlan.Handled from, Field field) {
        Field given = PolicyPlan.conventional(from, field.name());
        return given == null ? null : Naming.memberName(given.name());
    }

    private List<String> puts(PolicyPlan.Handled from, Command command, String indent) {
        List<String> puts = new ArrayList<>();
        for (Field field : command.data().fields()) {
            String value = value(from, field);
            String put = "data.put(" + Q.string(Naming.memberName(field.name())) + ", " + value + ");";
            if (value != null && mapping.isEmpty()) {
                puts.add(indent + "if (event.containsKey(" + Q.string(source(from, field)) + ")) {");
                puts.add(indent + "    " + put);
                puts.add(indent + "}");
            } else if (value != null) {
                puts.add(indent + put);
            }
        }
        return puts;
    }

    /** The commands whose identity an event gives, one per target: what the event acts on. */
    private List<Integer> targets(PolicyPlan.Handled from) {
        Map<String, Integer> targets = new LinkedHashMap<>();
        for (int n = 0; n < emits.size(); n++) {
            Aggregate aggregate = emits.get(n).aggregate();
            Field identity = aggregate.free() ? null : emits.get(n).command().data().field(aggregate.identityField());
            String value = identity == null ? null : value(from, identity);
            if (value != null) {
                targets.putIfAbsent(value, n);
            }
        }
        return List.copyOf(targets.values());
    }

    private String identityOf(int n) {
        return "String.valueOf(data" + n + "(raw).get(" + Q.string(Naming.memberName(emits.get(n).aggregate().identityField())) + "))";
    }

    private List<String> key(String name) {
        List<List<Integer>> targets = handles.stream().map(this::targets).toList();
        List<String> lines = new ArrayList<>();
        String head = "    public Object " + name + "(Subscription.Event raw) {";
        if (targets.stream().anyMatch(each -> each.size() > 1)) {
            lines.add("    /** The lane of a reaction: one event acts on several aggregates, so the events are handled one after the other. */");
            lines.add(head);
            lines.add("        return " + Q.string(policy.name()) + ";");
        } else if (targets.stream().allMatch(List::isEmpty)) {
            lines.add("    /** The lane of a reaction: each event mints a subject of its own, so only one source's events keep their order. */");
            lines.add(head);
            lines.add("        return raw.subject();");
        } else if (new LinkedHashSet<>(targets).size() == 1) {
            lines.add("    /** The lane of a reaction: the subject the command acts on, not the one that raised the event. */");
            lines.add(head);
            lines.add("        return " + identityOf(targets.getFirst().getFirst()) + ";");
        } else {
            lines.add("    /** The lane of a reaction: the subject the command acts on, not the one that raised the event. */");
            lines.add(head);
            lines.add("        return switch (raw.type()) {");
            for (int n = 0; n < handles.size(); n++) {
                if (!targets.get(n).isEmpty()) {
                    lines.add("            case " + Q.string(handles.get(n).event().type()) + " -> " + identityOf(targets.get(n).getFirst()) + ";");
                }
            }
            lines.add("            default -> raw.subject();");
            lines.add("        };");
        }
        lines.add("    }");
        return lines;
    }

    private String commandsType(Aggregate aggregate) {
        return OpenCqrsAdapter.writePackage(basePackage, aggregate) + "." + Naming.typeName(aggregate.name()) + "Commands";
    }

    private static String member(Aggregate aggregate) {
        return Naming.memberName(aggregate.boundedContext() + "-" + aggregate.name() + "-commands");
    }

    private String source() {
        String type = Naming.typeName(policy.name()) + "Policy";
        String on = "on" + Naming.typeName(policy.name());
        String key = "key" + Naming.typeName(policy.name());
        List<CompiledRule> constraints = policy.constraints();
        Set<Aggregate> senders = emits.stream().map(PolicyPlan.Sent::aggregate).collect(Collectors.toCollection(LinkedHashSet::new));
        List<String> lines = new ArrayList<>();
        lines.add("package " + basePackage + ".policies;");
        lines.add("");
        lines.add("import " + basePackage + ".support.Failure;");
        lines.add("import " + basePackage + ".support.Reaction;");
        if (!mapping.isEmpty()) {
            lines.add("import " + basePackage + ".support.EventSchemas;");
        }
        lines.add("import " + basePackage + ".support.Subscription;");
        lines.add("import " + basePackage + ".support.Write;");
        lines.add("import java.util.LinkedHashMap;");
        lines.add("import java.util.Map;");
        lines.add("import org.slf4j.Logger;");
        lines.add("import org.slf4j.LoggerFactory;");
        lines.add("import org.springframework.stereotype.Component;");
        lines.add("");
        lines.add("/** Reaction (ESDM policy): each {@code " + handles.stream().map(each -> each.event().name()).collect(Collectors.joining("}, {@code "))
                + "} sends {@code " + emits.stream().map(each -> each.command().name()).collect(Collectors.joining("}, {@code ")) + "}. */");
        lines.add("@Component");
        lines.add("public class " + type + " implements Subscription.Definition {");
        lines.add("");
        lines.add("    public static final String ID = " + Q.string(Naming.policyId(policy.name())) + ";");
        lines.add("");
        lines.add("    private static final Logger log = LoggerFactory.getLogger(" + type + ".class);");
        lines.add("");
        senders.forEach(aggregate -> lines.add("    private final " + commandsType(aggregate) + " " + member(aggregate) + ";"));
        lines.add("");
        lines.add("    public " + type + "(" + senders.stream().map(aggregate -> commandsType(aggregate) + " " + member(aggregate)).collect(Collectors.joining(", ")) + ") {");
        senders.forEach(aggregate -> lines.add("        this." + member(aggregate) + " = " + member(aggregate) + ";"));
        lines.add("    }");
        lines.add("");
        constant(lines, "String", "id", "ID");
        constant(lines, "String", "formerId", Q.string(policy.name()));
        constant(lines, "Subscription.Start", "start", "Subscription.Start.END");
        constant(lines, "Map<String, Class<?>>", "types", "Map.ofEntries(" + handles.stream().map(each -> "Map.entry(" + Q.string(each.event().type()) + ", "
                + OpenCqrsAdapter.writePackage(basePackage, each.aggregate()) + ".events." + Naming.typeName(each.event().name()) + "Event.class)")
                .distinct().collect(Collectors.joining(", ")) + ")");
        lines.add("    @Override");
        lines.add("    public Object key(Object event, Subscription.Event raw) {");
        lines.add("        return " + key + "(raw);");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public void handle(Object event, Subscription.Event raw) {");
        lines.add("        " + on + "(raw);");
        lines.add("    }");
        lines.add("");
        lines.addAll(key(key));
        lines.add("");
        lines.add("    public void " + on + "(Subscription.Event raw) {");
        if (!constraints.isEmpty()) {
            lines.add("        String broken = broken(raw.payload());");
            lines.add("        if (broken != null) {");
            lines.add("            log.info(\"event {} skipped, {} does not hold, the reaction is done\", raw.id(), broken);");
            lines.add("            return;");
            lines.add("        }");
        }
        for (int n = 0; n < emits.size(); n++) {
            lines.add("        send(" + Q.string(emits.get(n).command().name()) + ", raw, " + n + ", data" + n + "(raw), "
                    + member(emits.get(n).aggregate()) + "::run" + Naming.typeName(emits.get(n).command().name()) + ");");
        }
        lines.add("    }");
        lines.add("");
        lines.add("    private interface Sender {");
        lines.add("        Object run(Object data, Map<String, ?> meta);");
        lines.add("    }");
        lines.add("");
        lines.add("    // A domain refusal is final and the next command still goes; any other failure goes back to the subscription.");
        lines.add("    private static void send(String command, Subscription.Event raw, int index, Map<String, Object> data, Sender sender) {");
        lines.add("        String causation = Reaction.causationId(ID, raw.id(), index);");
        lines.add("        try {");
        lines.add("            sender.run(data, Write.caused(causation));");
        lines.add("        } catch (RuntimeException e) {");
        lines.add("            if (Failure.classify(e) != Failure.Kind.REFUSAL) {");
        lines.add("                throw e;");
        lines.add("            }");
        lines.add("            log.warn(\"{} {} refused, the reaction is done: {}\", command, causation, Failure.describe(e));");
        lines.add("        }");
        lines.add("    }");
        if (!constraints.isEmpty()) {
            lines.add("");
            lines.add("    /** The first constraint the event does not meet, or null. */");
            lines.add("    private static String broken(Map<String, ?> event) {");
            for (CompiledRule constraint : constraints) {
                lines.add("        if (!" + fromEvent.test(constraint.node()) + ") {");
                lines.add("            return " + Q.string(constraint.name()) + ";");
                lines.add("        }");
            }
            lines.add("        return null;");
            lines.add("    }");
        }
        for (int n = 0; n < emits.size(); n++) {
            lines.add("");
            lines.addAll(data(n));
        }
        lines.add("}");
        return String.join("\n", lines) + "\n";
    }

    private List<String> data(int n) {
        Command command = emits.get(n).command();
        List<String> lines = new ArrayList<>();
        lines.add("    private static Map<String, Object> data" + n + "(Subscription.Event raw) {");
        lines.add("        Map<String, ?> event = raw.payload();");
        lines.add("        Map<String, Object> data = new LinkedHashMap<>();");
        Set<List<String>> variants = new LinkedHashSet<>();
        handles.forEach(from -> variants.add(puts(from, command, "        ")));
        if (variants.size() == 1) {
            lines.addAll(variants.iterator().next());
        } else {
            lines.add("        switch (raw.type()) {");
            for (PolicyPlan.Handled from : handles) {
                lines.add("            case " + Q.string(from.event().type()) + " -> {");
                lines.addAll(puts(from, command, "                "));
                lines.add("            }");
            }
            lines.add("            default -> throw new IllegalArgumentException(raw.type());");
            lines.add("        }");
        }
        lines.add("        return " + (mapping.isEmpty() ? "data" : "EventSchemas.mapped(" + Q.string(OpenCqrsAdapter.commandType(command)) + ", data)") + ";");
        lines.add("    }");
        return lines;
    }

    private static void constant(List<String> lines, String type, String method, String value) {
        lines.add("    @Override");
        lines.add("    public " + type + " " + method + "() {");
        lines.add("        return " + value + ";");
        lines.add("    }");
        lines.add("");
    }
}
