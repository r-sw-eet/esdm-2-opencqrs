package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.feel.ContextLiteral;
import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager;
import io.github.rsweet.esdm2opencqrs.model.Query;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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
            if (!manager.feel()) {
                System.err.println("[WARN] process manager " + manager.name()
                        + " has prose rules and is skipped (0006 section 9)");
                continue;
            }
            if (!manager.deliveryGuarantee().equals("at-least-once") || !manager.idempotencyOwner().equals("self")) {
                throw new IllegalStateException("process manager " + manager.name()
                        + ": v1 compiles deliveryGuarantee at-least-once with idempotency.owner self only");
            }
            OpenCqrsAdapter.emitRuntime(project, basePackage, "Dyn");
            emitManager(project, model, basePackage, manager);
        }
    }

    private static void emitManager(
            GeneratedProject project, Model model, String basePackage, ProcessManager manager) {
        String pkg = basePackage + ".processes";
        String type = Naming.typeName(manager.name()) + "ProcessManager";
        String dyn = basePackage + ".support.Dyn";

        List<String> body = new ArrayList<>();
        List<String> imports = new ArrayList<>();
        List<String> handled = new ArrayList<>();
        List<String> feedCases = new ArrayList<>();
        List<String> handledTypes = new ArrayList<>();
        List<String> triggerTypes = new ArrayList<>();
        List<String> starting = new ArrayList<>();

        // ---- the feed: one handler per event ------------------------------------------------
        for (ProcessManager.EventRef ref : manager.feed()) {
            Aggregate aggregate = model.aggregate(ref.boundedContext(), ref.aggregate());
            Event event = aggregate == null ? null : aggregate.event(ref.event());
            if (event == null) {
                throw new IllegalStateException("process manager " + manager.name() + " reads an unknown event " + ref.event());
            }
            handled.add(event.type());
            String eventType = Naming.typeName(event.name()) + "Event";
            imports.add(basePackage + ".write." + Naming.packageSegment(event.boundedContext()) + "."
                    + Naming.packageSegment(event.aggregate()) + ".events." + eventType);
            List<String> fields = new ArrayList<>();
            for (Field field : event.data().fields()) {
                fields.add(Q.string(field.name()) + ", event." + Naming.memberName(field.name()) + "()");
            }
            handledTypes.add("            Map.entry(" + Q.string(event.type()) + ", " + eventType + ".class)");
            triggerTypes.add("            Map.entry(" + Q.string(trigger(ref)) + ", " + Q.string(event.type()) + ")");
            if (manager.startsOn(ref)) {
                starting.add(Q.string(trigger(ref)));
            }
            feedCases.add("            case " + eventType + " event -> new Fed(" + Q.string(trigger(ref)) + ", "
                    + manager.startsOn(ref) + ", data(" + String.join(", ", fields) + "));");
        }
        body.add("    /** The stored event type behind each trigger, as a halt names the event it stopped on. */");
        body.add("    private static final Map<String, String> TRIGGER_TYPES = Map.ofEntries(");
        body.add(String.join(",\n", new java.util.LinkedHashSet<>(triggerTypes)) + ");");
        body.add("");
        body.add("    /** The triggers that start an instance, so an event read back from the inbox applies as the feed would. */");
        body.add("    private static final java.util.Set<String> STARTS = java.util.Set.of(" + String.join(", ", new java.util.LinkedHashSet<>(starting)) + ");");
        body.add("");
        body.add("    /** A feed event as the reactions see it: its trigger, whether it starts an instance, its fields. */");
        body.add("    private record Fed(String trigger, boolean starts, Map<String, Object> event) {}");
        body.add("");
        body.add("    private static Fed fed(Object decoded) {");
        body.add("        return switch (decoded) {");
        body.addAll(feedCases);
        body.add("            default -> throw new IllegalArgumentException(\"not an event of this process: \" + decoded);");
        body.add("        };");
        body.add("    }");
        body.add("");
        body.add("    @Override");
        body.add("    public Map<String, Class<?>> types() {");
        body.add("        return Map.ofEntries(");
        body.add(String.join(",\n", handledTypes) + ");");
        body.add("    }");
        body.add("");
        body.add("    /** Instances react side by side, the events of one instance in feed order. */");
        body.add("    @Override");
        body.add("    public Object key(Object decoded, Subscription.Event raw) {");
        body.add("        return String.valueOf(fed(decoded).event().get(KEY));");
        body.add("    }");
        body.add("");
        body.add("    @Override");
        body.add("    public void handle(Object decoded, Subscription.Event raw) {");
        body.add("        Fed fed = fed(decoded);");
        body.add("        onEvent(fed.trigger(), fed.starts(), fed.event(), raw.position(), raw.time());");
        body.add("    }");
        body.add("");

        // ---- reactions ----------------------------------------------------------------------
        body.add("    /** Runs the reaction of one trigger on one instance (0006 section 2), in place. */");
        body.add("    private List<Map<String, Object>> reaction(String trigger, Map<String, Object> instance,"
                + " Map<String, Object> event, Instant at) {");
        body.add("        @SuppressWarnings(\"unchecked\")");
        body.add("        Map<String, Object> state = new LinkedHashMap<>((Map<String, Object>) instance.get(\"state\"));");
        body.add("        @SuppressWarnings(\"unchecked\")");
        body.add("        Map<String, Object> timers = new LinkedHashMap<>((Map<String, Object>) instance.get(\"timers\"));");
        body.add("        List<Map<String, Object>> commands = new ArrayList<>();");
        body.add("        switch (trigger) {");
        for (ProcessManager.Reaction reaction : manager.reactions()) {
            String trigger = reaction.timer() != null ? "timer:" + reaction.timer() : trigger(reaction.when());
            Map<String, Object> rule = ContextLiteral.parse(reaction.rule());
            for (String entry : rule.keySet()) {
                if (!List.of("condition", "set", "emit").contains(entry)) {
                    throw new IllegalStateException(manager.name() + ": a rule entry \"" + entry
                            + "\" is not condition, set or emit (0006 E5)");
                }
            }
            boolean timer = reaction.timer() != null;
            FeelDyn old = new FeelDyn(basePackage, root -> switch (root) {
                case "state" -> "(Object) state";
                case "event" -> timer ? null : "(Object) event";
                default -> null;
            });
            FeelDyn next = new FeelDyn(basePackage, root -> switch (root) {
                case "state" -> "(Object) next";
                case "event" -> timer ? null : "(Object) event";
                default -> null;
            });
            body.add("            case " + Q.string(trigger) + " -> {");
            if (rule.get("condition") instanceof FeelNode condition) {
                body.add("                if (!" + old.test(condition) + ") {");
                body.add("                    return commands;");
                body.add("                }");
            }
            body.add("                Map<String, Object> next = new LinkedHashMap<>(state);");
            if (rule.get("set") instanceof Map<?, ?> set) {
                for (Map.Entry<?, ?> assignment : set.entrySet()) {
                    String property = String.valueOf(assignment.getKey());
                    if (!manager.state().has(property)) {
                        throw new IllegalStateException(manager.name() + ": set names \"" + property
                                + "\", which the state does not declare (0006 E5)");
                    }
                    body.add("                next.put(" + Q.string(property) + ", " + old.value((FeelNode) assignment.getValue()) + ");");
                }
            }
            for (String cancelled : reaction.cancelTimers()) {
                body.add("                timers.remove(" + Q.string(cancelled) + ");");
            }
            for (String armed : reaction.setTimers()) {
                ProcessManager.Timer declared = manager.timers().stream()
                        .filter(t -> t.name().equals(armed))
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException(manager.name() + ": unknown timer " + armed + " (0006 E2)"));
                body.add("                arm(timers, " + Q.string(armed) + ", "
                        + (declared.at() != null
                                ? "next.get(" + Q.string(declared.at()) + ")"
                                : "at.atZone(java.time.ZoneOffset.UTC).plus(" + declared.afterValue() + ", "
                                        + "java.time.temporal.ChronoUnit." + unit(declared.afterUnit()) + ").toInstant()")
                        + ");");
            }
            if (rule.get("emit") instanceof Map<?, ?> emit) {
                int index = 0;
                for (ProcessManager.CommandRef ref : reaction.emits()) {
                    Object mapping = emit.get(ref.command());
                    if (mapping == null) {
                        throw new IllegalStateException(manager.name() + ": emit has no entry for " + ref.command()
                                + " (0006 E6)");
                    }
                    String payload;
                    if (mapping instanceof Map<?, ?> fields) {
                        List<String> pairs = new ArrayList<>();
                        for (Map.Entry<?, ?> field : fields.entrySet()) {
                            pairs.add(Q.string(String.valueOf(field.getKey())) + ", " + next.value((FeelNode) field.getValue()));
                        }
                        payload = "data(" + String.join(", ", pairs) + ")";
                    } else {
                        payload = dyn + ".asMap(" + next.value((FeelNode) mapping) + ")";
                    }
                    body.add("                command(commands, " + Q.string(ref.command()) + ", " + index + ", " + payload + ");");
                    index++;
                }
            }
            body.add("                state = next;");
            body.add("            }");
        }
        body.add("            default -> {");
        body.add("            }");
        body.add("        }");
        FeelDyn ends = new FeelDyn(basePackage, root -> root.equals("state") ? "(Object) state" : null);
        List<String> conditions = new ArrayList<>();
        for (Query.NamedRule end : manager.endsWhen()) {
            conditions.add(ends.test(Feel.parse(end.rule())));
        }
        body.add("        boolean retired = " + (conditions.isEmpty() ? "false" : String.join("\n                || ", conditions)) + ";");
        body.add("        if (retired) {");
        body.add("            timers.clear();");
        body.add("        }");
        body.add("        instance.put(\"state\", state);");
        body.add("        instance.put(\"timers\", timers);");
        body.add("        instance.put(\"retired\", retired);");
        body.add("        return commands;");
        body.add("    }");
        body.add("");

        // ---- dispatch -----------------------------------------------------------------------
        List<String> builds = new ArrayList<>();
        List<String> sends = new ArrayList<>();
        List<String> commandTypes = new ArrayList<>();
        for (String commandName : emittedCommands(manager)) {
            ProcessManager.CommandRef ref = manager.reactions().stream()
                    .flatMap(r -> r.emits().stream())
                    .filter(c -> c.command().equals(commandName))
                    .findFirst()
                    .orElseThrow();
            Aggregate aggregate = model.aggregate(ref.boundedContext(), ref.aggregate());
            Command target = aggregate == null ? null : aggregate.command(ref.command());
            if (target == null) {
                throw new IllegalStateException(manager.name() + " emits an unknown command " + ref.command());
            }
            String commandType = Naming.typeName(target.name()) + "Command";
            imports.add(basePackage + ".write." + Naming.packageSegment(target.boundedContext()) + "."
                    + Naming.packageSegment(target.aggregate()) + ".commands." + commandType);
            List<String> arguments = new ArrayList<>();
            for (Field field : OpenCqrsAdapter.commandFields(aggregate, target)) {
                String value = "data.get(" + Q.string(field.name()) + ")";
                if (field.name().equals(aggregate.identityField())) {
                    // 0005 and 0006 section 6: an omitted identity is minted from the deterministic id.
                    arguments.add("data.containsKey(" + Q.string(field.name()) + ") ? " + convert(dyn, field, value)
                            + " : Reaction.mintedId(commandId)");
                } else {
                    arguments.add(convert(dyn, field, value));
                }
            }
            commandTypes.add("            Map.entry(" + Q.string(commandName) + ", "
                    + Q.string(target.domain() + "." + target.aggregate() + "." + target.name()) + ")");
            builds.add("            case " + Q.string(commandName) + " -> new " + commandType + "(" + String.join(", ", arguments) + ");");
            // The same decide path a controller takes, boundary lock included.
            sends.add("                case " + Q.string(commandName) + " -> "
                    + BoundaryEmitter.routed(basePackage, model, aggregate, target, "commandRouter.send(toSend, meta)") + ";");
        }
        body.add("    /** The store type of each command the process sends, as the outbox entry names it. */");
        body.add("    private static final Map<String, String> COMMAND_TYPES = Map.ofEntries(");
        body.add(String.join(",\n", commandTypes) + ");");
        body.add("");
        body.add("    private Command build(String name, Map<String, Object> data, String commandId) {");
        body.add("        return switch (name) {");
        body.addAll(builds);
        body.add("            default -> throw new IllegalStateException(\"process manager " + manager.name() + " has no command \" + name);");
        body.add("        };");
        body.add("    }");
        body.add("");
        body.add("    /**");
        body.add("     * 0006 section 6: true once accepted or rejected (final); false while a lost race or an unreachable store");
        body.add("     * keeps it in the outbox. Any other failure is thrown: the drain counts it towards the instance's halt.");
        body.add("     */");
        body.add("    private boolean send(Map<String, Object> command) {");
        body.add("        @SuppressWarnings(\"unchecked\")");
        body.add("        Map<String, Object> data = (Map<String, Object>) command.get(\"data\");");
        body.add("        String name = String.valueOf(command.get(command.containsKey(\"command\") ? \"command\" : \"name\"));");
        body.add("        String commandId = String.valueOf(command.get(\"id\"));");
        body.add("        try {");
        body.add("            Command toSend = build(name, data, commandId);");
        // The outbox is at least once: the command's own event is the marker that makes a repeat harmless.
        body.add("            if (Write.replayed(this::events, toSend.getSubject(), commandId)) {");
        body.add("                log.info(\"process manager " + manager.name() + ": {} ({}) was sent before\", name, commandId);");
        body.add("                return true;");
        body.add("            }");
        body.add("            Map<String, Object> meta = Map.of(Write.CAUSATION, commandId);");
        body.add("            switch (name) {");
        body.addAll(sends);
        body.add("                default -> {");
        body.add("                }");
        body.add("            }");
        body.add("            log.info(\"process manager " + manager.name() + " sent {} ({})\", name, commandId);");
        body.add("            return true;");
        body.add("        } catch (RuntimeException e) {");
        // A value that cannot be read is no refusal: the dispatch counts it as fatal under UNREADABLE_ERROR.
        body.add("            if (Failure.unreadable(e)) {");
        body.add("                throw e;");
        body.add("            }");
        body.add("            Failure.Kind kind = Failure.classify(e);");
        // A domain refusal is final after one send; a refusal of the command itself counts towards the halt.
        body.add("            if (Failure.domainRefusal(e)) {");
        body.add("                log.warn(\"process manager " + manager.name() + ": {} ({}) was refused by the domain: {}\", name, commandId, Failure.describe(e));");
        body.add("                return true;");
        body.add("            }");
        body.add("            if (kind != Failure.Kind.TRANSIENT) {");
        body.add("                throw e;");
        body.add("            }");
        body.add("            log.warn(\"process manager " + manager.name() + ": {} ({}) stays in the outbox: {}\", name, commandId, Failure.describe(e));");
        body.add("            return false;");
        body.add("        }");
        body.add("    }");
        body.add("");
        body.add("    private void events(String subject, Consumer<Map<String, ?>> each) {");
        body.add("        store.load(subject).forEach(stored -> each.accept(stored.data()));");
        body.add("    }");
        body.add("");

        List<String> lines = new ArrayList<>();
        lines.add("package " + pkg + ";");
        lines.add("");
        imports.stream().distinct().sorted().forEach(i -> lines.add("import " + i + ";"));
        lines.add("import " + basePackage + ".support.Failure;");
        lines.add("import " + basePackage + ".support.Reaction;");
        lines.add("import " + basePackage + ".support.Registry;");
        lines.add("import " + basePackage + ".support.Roles;");
        lines.add("import " + basePackage + ".support.Store;");
        lines.add("import " + basePackage + ".support.Subscription;");
        lines.add("import " + basePackage + ".support.Write;");
        lines.add("import com.opencqrs.framework.command.Command;");
        lines.add("import com.opencqrs.framework.command.CommandRouter;");
        lines.add("import java.time.Instant;");
        lines.add("import java.util.ArrayList;");
        lines.add("import java.util.LinkedHashMap;");
        lines.add("import java.util.List;");
        lines.add("import java.util.Map;");
        lines.add("import java.util.UUID;");
        lines.add("import java.util.concurrent.ConcurrentHashMap;");
        lines.add("import java.util.concurrent.Executors;");
        lines.add("import java.util.concurrent.RejectedExecutionException;");
        lines.add("import java.util.concurrent.ScheduledExecutorService;");
        lines.add("import java.util.concurrent.ScheduledFuture;");
        lines.add("import java.util.concurrent.TimeUnit;");
        lines.add("import java.util.function.Consumer;");
        lines.add("import org.bson.Document;");
        lines.add("import org.slf4j.Logger;");
        lines.add("import org.slf4j.LoggerFactory;");
        lines.add("import org.springframework.beans.factory.DisposableBean;");
        lines.add("import org.springframework.beans.factory.InitializingBean;");
        lines.add("import org.springframework.data.domain.Sort;");
        lines.add("import org.springframework.data.mongodb.core.MongoTemplate;");
        lines.add("import org.springframework.data.mongodb.core.query.Criteria;");
        lines.add("import org.springframework.stereotype.Component;");
        lines.add("");
        lines.add("/** Process manager {@code " + manager.name() + "} (proposal 0006). */");
        lines.add("@Component");
        lines.add("public class " + type + " implements Subscription.Definition, InitializingBean, DisposableBean {");
        lines.add("");
        lines.add("    private static final Logger log = LoggerFactory.getLogger(" + type + ".class);");
        lines.add("    public static final String ID = " + Q.string(Naming.processId(manager.name())) + ";");
        lines.add("    public static final String COLLECTION = " + Q.string(Naming.processInstances(manager.name())) + ";");
        lines.add("    private static final String MANAGER = " + Q.string(manager.name()) + ";");
        lines.add("    public static final String INBOX = " + Q.string(Naming.processInbox(manager.name())) + ";");
        lines.add("    // Where the instances were kept before the family names; moved once at boot.");
        lines.add("    private static final String FORMER_COLLECTION = " + Q.string("process_" + manager.name().replace('-', '_')) + ";");
        lines.add("    private static final String KEY = " + Q.string(manager.correlationField()) + ";");
        lines.add("    // Below every store position: EventSourcingDB numbers its first event 0, PostgreSQL from 1.");
        lines.add("    static final long NO_POSITION = -1L;");
        lines.add("");
        lines.add("    private final MongoTemplate mongo;");
        lines.add("    private final CommandRouter commandRouter;");
        lines.add("    private final Store store;");
        lines.add("    private final Registry registry;");
        lines.add("    // The poll looks this often for due timers and owed commands another process, a failed write or an ops");
        lines.add("    // repair left in the store; a timer this process armed also wakes it when due.");
        lines.add("    public static final long TICK_MS = 250;");
        lines.add("");
        lines.add("    private final Object wakeLock = new Object();");
        lines.add("    private ScheduledExecutorService clock;");
        lines.add("    private ScheduledFuture<?> wake;");
        lines.add("    private long wakeDue = Long.MAX_VALUE;");
        lines.add("    private long wakeSeq;");
        lines.add("    private long pollFailures;");
        lines.add("    /** Instances whose due work runs at once; the rest wait their turn in the pool's queue. */");
        lines.add("    public static final int MAX_DISPATCHES = 8;");
        lines.add("    private final java.util.concurrent.ExecutorService instances =");
        lines.add("            Executors.newFixedThreadPool(MAX_DISPATCHES, Thread.ofVirtual().factory());");
        lines.add("    // Instance key -> { failed drains, next attempt in epoch ms }: an owed command backs off up to 30 s.");
        lines.add("    private final Map<String, long[]> backoff = new ConcurrentHashMap<>();");
        lines.add("");
        lines.add("    public " + type + "(MongoTemplate mongo, CommandRouter commandRouter, Store store, Registry registry) {");
        lines.add("        this.mongo = mongo;");
        lines.add("        this.commandRouter = commandRouter;");
        lines.add("        this.store = store;");
        lines.add("        this.registry = registry;");
        lines.add("        registry.registerProcess(ID, COLLECTION);");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public String id() {");
        lines.add("        return ID;");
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
        lines.add("    public void afterPropertiesSet() {");
        lines.add("        if (mongo.collectionExists(FORMER_COLLECTION) && !mongo.collectionExists(COLLECTION)) {");
        lines.add("            mongo.getCollection(FORMER_COLLECTION).renameCollection(new com.mongodb.MongoNamespace(mongo.getDb().getName(), COLLECTION));");
        lines.add("        }");
        lines.add("        var collection = mongo.getCollection(COLLECTION);");
        lines.add("        mongo.getCollection(INBOX).createIndex(new Document(\"instance\", 1).append(\"position\", 1),");
        lines.add("                new com.mongodb.client.model.IndexOptions().unique(true));");
        lines.add("        if (!Roles.works()) {");
        lines.add("            return;");
        lines.add("        }");
        lines.add("        collection.createIndex(new Document(\"nextDue\", 1));");
        lines.add("        collection.createIndex(new Document(\"parked\", 1), new com.mongodb.client.model.IndexOptions().sparse(true));");
        lines.add("        collection.createIndex(new Document(\"halted\", 1), new com.mongodb.client.model.IndexOptions().sparse(true));");
        lines.add("        // Instances of an older release are written once in the family shape, or the poll would never see them.");
        lines.add("        mongo.find(org.springframework.data.mongodb.core.query.Query.query(new Criteria().orOperator(");
        lines.add("                        Criteria.where(\"retiredAt\").exists(false), Criteria.where(\"nextDue\").type(18),");
        lines.add("                        Criteria.where(\"owes\").exists(true), Criteria.where(\"replay\").exists(true))), Document.class, COLLECTION)");
        lines.add("                .forEach(older -> save(stored(older)));");
        lines.add("        noPositionWasZero();");
        lines.add("        synchronized (wakeLock) {");
        lines.add("            clock = Executors.newSingleThreadScheduledExecutor();");
        lines.add("        }");
        lines.add("        // The first poll takes up what an earlier process left: due timers, owed commands, the next timer.");
        lines.add("        wakeAt(System.currentTimeMillis());");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public void destroy() {");
        lines.add("        synchronized (wakeLock) {");
        lines.add("            if (clock != null) {");
        lines.add("                clock.shutdownNow();");
        lines.add("            }");
        lines.add("        }");
        lines.add("        instances.shutdownNow();");
        lines.add("    }");
        lines.add("");
        lines.addAll(body);
        lines.addAll(runtime(manager));
        lines.add("}");
        project.add(Naming.sourcePath(pkg, type), String.join("\n", lines) + "\n");
    }

    /** The instance lifecycle, the timers and the commit, the same for every process manager. */
    private static List<String> runtime(ProcessManager manager) {
        List<String> defaults = new ArrayList<>();
        for (Field field : manager.state().fields()) {
            defaults.add("        state.put(" + Q.string(field.name()) + ", " + (field.hasDefault() ? defaultValue(field) : "null") + ");");
        }
        String text = """
                    /** 0006 sections 3 and 4: one event of the feed, applied once to the instance of its key. */
                    // One instance at a time: its feed lane, its timer firings and its outbox drain take the same stripe.
                    private final Object[] stripes = java.util.stream.IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();

                    private Object stripe(String key) {
                        return stripes[Math.floorMod(key.hashCode(), stripes.length)];
                    }

                    public void onEvent(String trigger, boolean starts, Map<String, Object> event, long position, Instant at) {
                        String key = String.valueOf(event.get(KEY));
                        synchronized (stripe(key)) {
                            applyEvent(key, trigger, starts, event, position, at, false);
                        }
                    }

                    /** Applies one event; false when the instance halted on it, or it waits in the inbox behind a halt. */
                    private boolean applyEvent(String key, String trigger, boolean starts, Map<String, Object> event, long position,
                            Instant at, boolean fromInbox) {
                        // A guard miss means another worker wrote the instance meanwhile: read it again and apply again.
                        for (int race = 0; race < COMMIT_RACES; race++) {
                            Boolean applied = tryEvent(key, trigger, starts, event, position, at, fromInbox);
                            if (applied != null) {
                                return applied;
                            }
                        }
                        throw new CommitRaces(key, position);
                    }

                    /** Guard misses one event step rereads before it fails transient; a lost race never counts toward a halt. */
                    static final int COMMIT_RACES = 16;

                    static final class CommitRaces extends RuntimeException implements Failure.SelfClassified {
                        private static final long serialVersionUID = 1L;

                        CommitRaces(String key, long position) {
                            super("instance " + key + " kept changing under event " + position + " (" + COMMIT_RACES + " races)");
                        }

                        @Override
                        public Failure.Kind kind() {
                            return Failure.Kind.TRANSIENT;
                        }
                    }

                    private Boolean tryEvent(String key, String trigger, boolean starts, Map<String, Object> event, long position,
                            Instant at, boolean fromInbox) {
                        Document instance = stored(mongo.findById(key, Document.class, COLLECTION));
                        if (instance != null && position <= ((Number) instance.get("position")).longValue()) {
                            return true;
                        }
                        // A halt and a parked inbox are read from the store, so an ops repair from another process is seen at once.
                        if (instance != null && (instance.get("halted") != null || !fromInbox && Boolean.TRUE.equals(instance.get("parked")))) {
                            if (!fromInbox) {
                                park(key, trigger, event, position, at);
                            }
                            return false;
                        }
                        boolean live = instance != null && !Boolean.TRUE.equals(instance.get("retired"));
                        if (!live) {
                            if (!starts || (instance != null && instance.get("retiredAt") instanceof Number end && position <= end.longValue())) {
                                return true;
                            }
                            Object counted = instance == null ? null : instance.get("failingStep");
                            instance = fresh(key);
                            if (counted != null) {
                                instance.put("failingStep", counted);
                            }
                        }
                        List<Map<String, Object>> commands = handleOrHalt(trigger, instance, event, at, "event:" + position,
                                new Registry.EventRef(String.valueOf(position), TRIGGER_TYPES.getOrDefault(trigger, trigger)), position);
                        if (commands == null) {
                            park(key, trigger, event, position, at);
                            return false;
                        }
                        instance.put("position", position);
                        if (!commit(instance, stamped(commands, key, String.valueOf(position)), position, null, null)) {
                            return null;
                        }
                        forgive(key, instance.get("failingStep"));
                        dispatchIfOwed(key, instance, commands);
                        return true;
                    }

                    /**
                     * 1002 section 12: an event of a halted instance waits in the durable inbox, in feed order, and the
                     * instance is marked parked until the inbox drains; ops retry-instance replays it.
                     */
                    public void park(String key, String trigger, Map<String, Object> event, long position, Instant at) {
                        String id = String.valueOf(position);
                        Document stored = new Document("id", id).append("position", position)
                                .append("type", TRIGGER_TYPES.getOrDefault(trigger, trigger))
                                .append("time", at == null ? null : iso(at)).append("data", new Document(event));
                        mongo.getCollection(INBOX).updateOne(new Document("_id", key + ":" + id),
                                new Document("$setOnInsert", new Document("instance", key).append("position", position).append("event", stored)),
                                new com.mongodb.client.model.UpdateOptions().upsert(true));
                        mongo.getCollection(COLLECTION).updateOne(new Document("_id", key), new Document("$set", new Document("parked", true)));
                    }

                    /** After a repair: the outbox goes out first, then the inbox applies in feed order until it is empty or the instance halts again. */
                    @SuppressWarnings("unchecked")
                    private void replay(String key) {
                        for (Document parked : mongo.getCollection(INBOX).find(com.mongodb.client.model.Filters.eq("instance", key))
                                .sort(new Document("position", 1))) {
                            Map<String, Object> event = (Map<String, Object>) parked.get("event");
                            String trigger;
                            boolean starts;
                            Map<String, Object> data;
                            Object at;
                            if (parked.containsKey("trigger")) {
                                // an inbox entry of an older release: the trigger beside the event's fields
                                trigger = parked.getString("trigger");
                                starts = parked.getBoolean("starts", false);
                                data = event;
                                at = parked.get("at");
                            } else {
                                String type = String.valueOf(event.get("type"));
                                trigger = TRIGGER_TYPES.entrySet().stream().filter(e -> e.getValue().equals(type)).map(Map.Entry::getKey)
                                        .findFirst().orElse(type);
                                starts = STARTS.contains(trigger);
                                data = (Map<String, Object>) event.get("data");
                                at = event.get("time");
                            }
                            boolean applied = applyEvent(key, trigger, starts, new LinkedHashMap<>(data),
                                    ((Number) parked.get("position")).longValue(), instant(at), true);
                            if (!applied) {
                                return;
                            }
                            mongo.getCollection(INBOX).deleteOne(new Document("_id", parked.get("_id")));
                        }
                        unpark(key);
                    }

                    // Only an empty inbox clears the mark; an event parked meanwhile (by park: inbox entry first) sets it again.
                    private void unpark(String key) {
                        var inbox = mongo.getCollection(INBOX);
                        if (inbox.countDocuments(com.mongodb.client.model.Filters.eq("instance", key), new com.mongodb.client.model.CountOptions().limit(1)) > 0) {
                            return;
                        }
                        mongo.getCollection(COLLECTION).updateOne(new Document("_id", key), new Document("$unset", new Document("parked", "")));
                        if (inbox.countDocuments(com.mongodb.client.model.Filters.eq("instance", key), new com.mongodb.client.model.CountOptions().limit(1)) > 0) {
                            mongo.getCollection(COLLECTION).updateOne(new Document("_id", key), new Document("$set", new Document("parked", true)));
                        }
                    }

                    /** 0006 section 6: an outbox command id names the manager, the instance, the trigger and the command's place. */
                    public static String outboxId(String key, String trigger, int index) {
                        return MANAGER + ":" + key + ":" + trigger + ":" + index;
                    }

                    /** 0006 section 6: a command's id ends in its trigger, the event's position or the timer's arming id. */
                    private static List<Map<String, Object>> stamped(List<Map<String, Object>> commands, String key, String trigger) {
                        for (Map<String, Object> command : commands) {
                            command.put("id", outboxId(key, trigger, ((Number) command.get("id")).intValue()));
                        }
                        return commands;
                    }

                    /**
                     * 0006 section 8 and 1002: a transient failure goes back to the feed and never counts; any other is counted
                     * on the instance record for its step (stepFailures beside failingStep), and the third of one step halts.
                     */
                    private List<Map<String, Object>> handleOrHalt(String trigger, Document instance, Map<String, Object> event, Instant at,
                            String step, Registry.EventRef cause, long retirePosition) {
                        String key = String.valueOf(instance.get("_id"));
                        while (true) {
                            try {
                                List<Map<String, Object>> commands = reaction(trigger, instance, event, at);
                                if (Boolean.TRUE.equals(instance.get("retired")) && instance.get("retiredAt") == null) {
                                    instance.put("retiredAt", retirePosition);
                                }
                                return commands;
                            } catch (Throwable e) {
                                // Any throwable counts on the instance (R6-6); a stop and a transient failure go on to the lane.
                                if (Failure.interruptedCause(e) || Failure.classify(e) == Failure.Kind.TRANSIENT) {
                                    throw Failure.rethrow(e);
                                }
                                int failures = strikeStep(key, step);
                                // The view knows the count it wrote, so the step that then goes through forgives it.
                                instance.put("stepFailures", failures);
                                instance.put("failingStep", step);
                                if (failures >= Failure.DETERMINISTIC_ATTEMPTS) {
                                    log.error("CRITICAL: process manager {}: instance {} halted on {} after {} attempts: {}", ID, key,
                                            step, failures, Failure.describe(e));
                                    registry.haltProcess(COLLECTION, key, null, cause, Failure.describe(e), failures, insertable(key));
                                    return null;
                                }
                                log.warn("process manager {}: instance {} failed on {} ({}/{}): {}", ID, key, step, failures,
                                        Failure.DETERMINISTIC_ATTEMPTS, Failure.describe(e));
                                try {
                                    Failure.pause.sleep(Failure.delay(failures));
                                } catch (InterruptedException stopped) {
                                    Thread.currentThread().interrupt();
                                    throw new Failure.Stopped("interrupted while retrying instance " + key);
                                }
                            }
                        }
                    }

                    /**
                     * Counts a failed event or timer step on the stored record, apart from the step that failed; a different
                     * step starts again at one. A failure of a first event creates the record as a fresh instance's.
                     */
                    private int strikeStep(String key, String step) {
                        Document stored = mongo.getCollection(COLLECTION).find(new Document("_id", key)).first();
                        int failures = stored != null && step.equals(stored.get("failingStep")) && stored.get("stepFailures") instanceof Number n
                                ? n.intValue() + 1 : 1;
                        mongo.getCollection(COLLECTION).updateOne(new Document("_id", key),
                                new Document("$set", new Document("stepFailures", failures).append("failingStep", step))
                                        .append("$setOnInsert", insertable(key)),
                                new com.mongodb.client.model.UpdateOptions().upsert(true));
                        return failures;
                    }

                    /** The head outbox command's count; only its own success or an ops repair clears it. */
                    private int strikeCommand(String key) {
                        Document after = mongo.getCollection(COLLECTION).findOneAndUpdate(new Document("_id", key),
                                new Document("$inc", new Document("failures", 1)),
                                new com.mongodb.client.model.FindOneAndUpdateOptions()
                                        .returnDocument(com.mongodb.client.model.ReturnDocument.AFTER));
                        return after == null ? 1 : ((Number) after.get("failures")).intValue();
                    }

                    // The fields a record created by a count or a halt starts with: a fresh instance's, without its id.
                    private Document insertable(String key) {
                        Document insert = fresh(key);
                        insert.remove("_id");
                        return insert;
                    }

                    private Document fresh(String key) {
                        Map<String, Object> state = new LinkedHashMap<>();
                {{defaults}}
                        if (state.containsKey(KEY)) {
                            state.put(KEY, key);
                        }
                        Document instance = new Document();
                        instance.put("_id", key);
                        instance.put("state", state);
                        instance.put("position", NO_POSITION);
                        instance.put("retired", false);
                        instance.put("retiredAt", null);
                        instance.put("timers", new LinkedHashMap<String, Object>());
                        instance.put("nextDue", null);
                        instance.put("outbox", new ArrayList<Object>());
                        instance.put("halted", null);
                        return instance;
                    }

                    /**
                     * An instance as stored, every field an older record lacks read as a fresh instance's (blueprint section 7):
                     * epoch-ms due times read as ISO text, an outbox entry's {@code name} as its {@code command}, {@code replay} as
                     * {@code parked}; {@code owes} and {@code reactionFailures} are dropped.
                     */
                    @SuppressWarnings("unchecked")
                    private Document stored(Document raw) {
                        if (raw == null) {
                            return null;
                        }
                        Document instance = fresh(String.valueOf(raw.get("_id")));
                        Map<String, Object> state = (Map<String, Object>) instance.get("state");
                        if (raw.get("state") instanceof Map<?, ?> kept) {
                            state.putAll((Map<String, Object>) kept);
                        }
                        raw.forEach((field, value) -> {
                            if (value != null && !field.equals("state") && !LEGACY.contains(field)) {
                                instance.put(field, value);
                            }
                        });
                        if (Boolean.FALSE.equals(raw.get("halted"))) {
                            instance.put("halted", null);
                        }
                        if (Boolean.TRUE.equals(raw.get("replay"))) {
                            instance.put("parked", true);
                        }
                        Map<String, Object> timers = new LinkedHashMap<>();
                        ((Map<String, Object>) instance.get("timers")).forEach((name, timer) -> {
                            Map<String, Object> armed = new LinkedHashMap<>((Map<String, Object>) timer);
                            armed.put("due", iso(instant(armed.get("due"))));
                            timers.put(name, armed);
                        });
                        instance.put("timers", timers);
                        instance.put("nextDue", nextDue(timers));
                        List<Object> outbox = new ArrayList<>();
                        for (Object entry : (List<Object>) instance.get("outbox")) {
                            Map<String, Object> owed = new LinkedHashMap<>((Map<String, Object>) entry);
                            if (!owed.containsKey("command") && owed.containsKey("name")) {
                                owed.put("command", owed.remove("name"));
                            }
                            owed.putIfAbsent("type", COMMAND_TYPES.get(String.valueOf(owed.get("command"))));
                            Map<String, Object> ordered = new LinkedHashMap<>();
                            for (String field : List.of("id", "command", "type", "data")) {
                                ordered.put(field, owed.get(field));
                            }
                            outbox.add(ordered);
                        }
                        instance.put("outbox", outbox);
                        if (instance.get("failures") instanceof Number n && n.intValue() == 0) {
                            instance.remove("failures");
                        }
                        if (raw.containsKey("state") && !(raw.get("state") instanceof Map<?, ?>)) {
                            // a broken state stays as stored: the next step on it fails and counts
                            instance.put("state", raw.get("state"));
                        }
                        return instance;
                    }

                    private static final java.util.Set<String> LEGACY = java.util.Set.of("owes", "replay", "reactionFailures");

                    // Fixed millisecond digits, so ISO due times compare as text in the store's order.
                    private static final java.time.format.DateTimeFormatter ISO =
                            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC);

                    static String iso(Instant at) {
                        return ISO.format(at);
                    }

                    // A due time as stored: ISO text, or epoch ms and a date as an older release wrote them.
                    private static Instant instant(Object value) {
                        return switch (value) {
                            case null -> null;
                            case Instant at -> at;
                            case java.util.Date date -> date.toInstant();
                            case Number millis -> Instant.ofEpochMilli(millis.longValue());
                            default -> Instant.parse(String.valueOf(value));
                        };
                    }

                    @SuppressWarnings("unchecked")
                    private static String nextDue(Map<String, Object> timers) {
                        Instant next = null;
                        for (Object timer : timers.values()) {
                            Instant due = instant(((Map<String, Object>) timer).get("due"));
                            next = next == null || due.isBefore(next) ? due : next;
                        }
                        return next == null ? null : iso(next);
                    }

                    /**
                     * 0006 section 5: state, timers, position and retirement land with this step's commands in one guarded
                     * update on a live instance. An event step needs a stored position below its own and may create the
                     * record; a timer step needs the position it was computed from and the arming it fired. Only the new commands are appended: the outbox, its count,
                     * the parked mark, the halt and the step counts belong to other lanes. False on a guard miss.
                     */
                    @SuppressWarnings("unchecked")
                    private boolean commit(Document instance, List<Map<String, Object>> commands, long guard, String timer, String armingId) {
                        String key = String.valueOf(instance.get("_id"));
                        Map<String, Object> timers = (Map<String, Object>) instance.get("timers");
                        String due = nextDue(timers);
                        boolean event = timer == null;
                        // Only a live instance takes a step (a legacy halted false is live); a timer step also needs its arming.
                        Criteria filter = Criteria.where("_id").is(key).and("halted").in(null, false);
                        // A record without a position reads as NO_POSITION: null matches a missing or null position (R6-2 f).
                        Criteria unset = Criteria.where("position").is(null);
                        filter = event
                                ? filter.orOperator(Criteria.where("position").lt(guard), unset)
                                : filter.and("timers." + timer + ".armingId").is(armingId)
                                        .orOperator(guard == NO_POSITION
                                                ? new Criteria[] {Criteria.where("position").is(NO_POSITION), unset}
                                                : new Criteria[] {Criteria.where("position").is(guard)});
                        org.springframework.data.mongodb.core.query.Update update = new org.springframework.data.mongodb.core.query.Update()
                                .set("state", instance.get("state"))
                                .set("position", instance.get("position"))
                                .set("retired", instance.get("retired"))
                                .set("retiredAt", instance.get("retiredAt"))
                                .set("timers", timers)
                                .set("nextDue", due);
                        if (commands.isEmpty()) {
                            update.setOnInsert("outbox", new ArrayList<>());
                        } else {
                            update.push("outbox").each(commands.toArray());
                        }
                        update.setOnInsert("halted", null);
                        org.springframework.data.mongodb.core.query.Query query = org.springframework.data.mongodb.core.query.Query.query(filter);
                        com.mongodb.client.result.UpdateResult result;
                        try {
                            result = event ? mongo.upsert(query, update, COLLECTION) : mongo.updateFirst(query, update, COLLECTION);
                        } catch (org.springframework.dao.DuplicateKeyException another) {
                            // the upsert missed its guard on a record another worker already moved past this event
                            return false;
                        }
                        if (result.getMatchedCount() == 0 && result.getUpsertedId() == null) {
                            return false;
                        }
                        if (due != null) {
                            wakeAt(Instant.parse(due).toEpochMilli());
                        }
                        return true;
                    }

                    // A step that goes through clears the count it read, unless another lane's strike replaced it meanwhile.
                    private void forgive(String key, Object counted) {
                        if (counted == null) {
                            return;
                        }
                        mongo.getCollection(COLLECTION).updateOne(new Document("_id", key).append("failingStep", counted),
                                new Document("$unset", new Document("stepFailures", "").append("failingStep", "")));
                    }

                    // The commands go out from the stored outbox, which may hold more than this lane's view; one owing nothing
                    // in that view is left to the poll, which selects every instance with an owed command.
                    private void dispatchIfOwed(String key, Document view, List<Map<String, Object>> commands) {
                        if (commands.isEmpty() && view.get("outbox") instanceof List<?> owed && owed.isEmpty()) {
                            return;
                        }
                        Document instance = stored(mongo.findById(key, Document.class, COLLECTION));
                        if (instance != null) {
                            dispatch(instance);
                        }
                    }

                    // A stored 0 meant "no event applied yet" before this release: rewritten to -1 once, marked in
                    // the migrations collection, so a real position 0 applied later is kept on every later boot.
                    private void noPositionWasZero() {
                        var migrations = mongo.getCollection("migrations");
                        String id = COLLECTION + ":no-position";
                        if (migrations.find(new Document("_id", id)).first() != null) {
                            return;
                        }
                        mongo.getCollection(COLLECTION).updateMany(new Document("position", 0L),
                                new Document("$set", new Document("position", NO_POSITION)));
                        migrations.updateOne(new Document("_id", id), new Document("$setOnInsert", new Document("at", iso(Instant.now()))),
                                new com.mongodb.client.model.UpdateOptions().upsert(true));
                    }

                    /** Every write keeps nextDue, the field the poll selects due timers on, in step with the timers. */
                    @SuppressWarnings("unchecked")
                    private void save(Document instance) {
                        instance.put("nextDue", nextDue((Map<String, Object>) instance.getOrDefault("timers", Map.of())));
                        mongo.save(instance, COLLECTION);
                        if (instance.get("halted") == null && instance.get("nextDue") instanceof String due) {
                            wakeAt(Instant.parse(due).toEpochMilli());
                        }
                    }

                    /** Runs the poll no later than {@code at} (epoch ms); only an earlier wake replaces the pending one. */
                    private void wakeAt(long at) {
                        synchronized (wakeLock) {
                            if (clock == null || at >= wakeDue) {
                                return;
                            }
                            if (wake != null) {
                                wake.cancel(false);
                            }
                            long seq = ++wakeSeq;
                            try {
                                wake = clock.schedule(() -> poll(seq), Math.max(0, at - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
                                wakeDue = at;
                            } catch (RejectedExecutionException stopped) {
                                // shutting down: nothing polls any more
                            }
                        }
                    }

                    private void poll(long seq) {
                        synchronized (wakeLock) {
                            if (seq != wakeSeq) {
                                return;
                            }
                            wakeDue = Long.MAX_VALUE;
                        }
                        wakeAt(tick(System.currentTimeMillis()));
                    }

                    // The family pace (1002 section 1), the same a subscription waits between its tries.
                    private static long backoffMillis(long failures) {
                        return Failure.delay((int) Math.min(failures, Integer.MAX_VALUE));
                    }

                    /**
                     * Sends what the instance owes strictly in order: a command that waits or failed stays, with the ones
                     * after it. A failure no retry can get past counts on the instance record; the third halts it, its outbox kept.
                     */
                    @SuppressWarnings("unchecked")
                    public void dispatch(Document instance) {
                        List<Object> outbox = (List<Object>) instance.getOrDefault("outbox", List.of());
                        if (outbox.isEmpty() || instance.get("halted") != null) {
                            return;
                        }
                        List<Object> owed = new ArrayList<>(outbox);
                        String key = String.valueOf(instance.get("_id"));
                        boolean settled = false;
                        try {
                            Throwable failure = null;
                            try {
                                while (!owed.isEmpty() && send(new LinkedHashMap<>((Map<String, Object>) owed.get(0)))) {
                                    sent(key, ((Map<String, Object>) owed.get(0)).get("id"));
                                    owed.remove(0);
                                    instance.remove("failures");
                                }
                            } catch (Throwable e) {
                                // Any throwable of a send counts on the instance (R6-6); only a stop goes on to the caller.
                                if (Failure.interruptedCause(e)) {
                                    throw Failure.rethrow(e);
                                }
                                failure = e;
                            }
                            if (failure != null) {
                                int failures = strikeCommand(key);
                                instance.put("failures", failures);
                                Map<String, Object> head = (Map<String, Object>) owed.get(0);
                                if (failures >= Failure.DETERMINISTIC_ATTEMPTS) {
                                    log.error("CRITICAL: process manager {}: instance {} halted, its command {} failed {} times: {}",
                                            ID, key, head.get("id"), failures, Failure.describe(failure));
                                    Map<String, Object> command = new java.util.LinkedHashMap<>();
                                    command.put("id", String.valueOf(head.get("id")));
                                    command.put("type", head.get("command"));
                                    Document halt = Registry.haltRecord(command, null, Failure.describe(failure), failures);
                                    instance.put("halted", halt);
                                    mongo.updateFirst(org.springframework.data.mongodb.core.query.Query.query(Criteria.where("_id").is(key)),
                                            new org.springframework.data.mongodb.core.query.Update().set("halted", halt), COLLECTION);
                                    settled = true;
                                    return;
                                }
                                log.warn("process manager {}: instance {} could not send {} (failure {}/{}): {}", ID, key, head.get("id"),
                                        failures, Failure.DETERMINISTIC_ATTEMPTS, Failure.describe(failure));
                                return;
                            }
                            settled = owed.isEmpty();
                        } finally {
                            // Also when a write that pulls a sent command failed: the stored instance still owes.
                            if (settled) {
                                backoff.remove(key);
                            } else {
                                long[] failed = backoff.computeIfAbsent(key, k -> new long[2]);
                                failed[0]++;
                                failed[1] = System.currentTimeMillis() + Math.max(backoffMillis(failed[0]),
                                        instance.get("failures") instanceof Number n && n.intValue() > 0
                                                ? Failure.delay(n.intValue()) : 0);
                                wakeAt(failed[1]);
                            }
                        }
                    }

                    /** Blueprint R5-1: a sent command leaves the outbox in one atomic write, and only its own count goes with it. */
                    private void sent(String key, Object commandId) {
                        mongo.updateFirst(org.springframework.data.mongodb.core.query.Query.query(Criteria.where("_id").is(key)),
                                new org.springframework.data.mongodb.core.query.Update().pull("outbox", new Document("id", commandId))
                                        .unset("failures"),
                                COLLECTION);
                    }

                    /** What the health route lists for this process manager: its halted instances. */
                    public List<Registry.HaltedProcess> haltedInstances() {
                        return registry.haltedProcesses().stream().filter(halted -> halted.id().equals(ID)).toList();
                    }

                    /** The tick's drain reads the instance again inside the lock, so it never sends from a stale copy. */
                    private void drainOwed(String key) {
                        synchronized (stripe(key)) {
                            drainOwedLocked(key);
                        }
                    }

                    @SuppressWarnings("unchecked")
                    private void drainOwedLocked(String key) {
                        long[] failed = backoff.get(key);
                        if (failed != null && System.currentTimeMillis() < failed[1]) {
                            wakeAt(failed[1]);
                            return;
                        }
                        Document instance = stored(mongo.findById(key, Document.class, COLLECTION));
                        if (instance == null || !(instance.get("state") instanceof Map<?, ?>) || instance.get("halted") != null) {
                            return;
                        }
                        dispatch(instance);
                        instance = stored(mongo.findById(key, Document.class, COLLECTION));
                        if (instance != null && Boolean.TRUE.equals(instance.get("parked")) && instance.get("halted") == null
                                && ((List<Object>) instance.get("outbox")).isEmpty()) {
                            replay(key);
                        }
                    }

                    /** 0006 section 7: arming replaces the timer and gets a new arming id; an unset {@code at} leaves it unarmed. */
                    private static void arm(Map<String, Object> timers, String name, Object due) {
                        Instant when = due instanceof Instant instant ? instant : due == null ? null : Instant.parse(String.valueOf(due));
                        if (when == null) {
                            log.warn("timer {} not armed: its time is unset", name);
                            timers.remove(name);
                            return;
                        }
                        Map<String, Object> timer = new LinkedHashMap<>();
                        timer.put("armingId", UUID.randomUUID().toString());
                        timer.put("due", iso(when));
                        timers.put(name, timer);
                    }

                    /**
                     * Fires every timer due at {@code now} once (a firing whose arming id is no longer armed is stale and
                     * dropped), sends what is owed and drains repaired inboxes. Returns when the next poll is due, in epoch ms.
                     */
                    public long tick(long now) {
                        try {
                            String at = iso(Instant.ofEpochMilli(now));
                            // Only instances with a due timer, owed commands or a parked inbox, none of them halted.
                            List<Document> live = mongo.find(
                                    org.springframework.data.mongodb.core.query.Query.query(new Criteria().andOperator(
                                            Criteria.where("halted").in(null, false),
                                            new Criteria().orOperator(
                                                    Criteria.where("nextDue").ne(null).lte(at),
                                                    Criteria.where("outbox.0").exists(true),
                                                    Criteria.where("parked").is(true)))),
                                    Document.class,
                                    COLLECTION);
                            // Instances fire side by side; the tick ends when all of them are through.
                            List<java.util.concurrent.Future<?>> firing = new ArrayList<>();
                            for (Document instance : live) {
                                firing.add(instances.submit(() -> due(stored(instance), now)));
                            }
                            for (java.util.concurrent.Future<?> instance : firing) {
                                instance.get();
                            }
                            // Strictly later than this tick: a timer it could not clear waits for the safety poll, it never spins.
                            List<Document> upcoming = mongo.find(
                                    org.springframework.data.mongodb.core.query.Query.query(
                                                    Criteria.where("halted").in(null, false).and("nextDue").ne(null).gt(at))
                                            .with(Sort.by("nextDue"))
                                            .limit(1),
                                    Document.class,
                                    COLLECTION);
                            pollFailures = 0;
                            long safety = now + TICK_MS;
                            return upcoming.isEmpty() ? safety
                                    : Math.min(safety, instant(upcoming.get(0).get("nextDue")).toEpochMilli());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return Long.MAX_VALUE;
                        } catch (java.util.concurrent.ExecutionException | RuntimeException e) {
                            log.warn("process manager {}: timer poll failed: {}", ID, Failure.describe(e));
                            return now + backoffMillis(++pollFailures);
                        }
                    }

                    @SuppressWarnings("unchecked")
                    private void due(Document instance, long now) {
                        drainOwed(String.valueOf(instance.get("_id")));
                        if (!(instance.get("timers") instanceof Map<?, ?> timers)) {
                            return;
                        }
                        List<Map.Entry<String, Object>> due = new ArrayList<>(((Map<String, Object>) timers).entrySet());
                        due.sort(java.util.Comparator.comparing(entry -> instant(((Map<String, Object>) entry.getValue()).get("due"))));
                        for (Map.Entry<String, Object> entry : due) {
                            Map<String, Object> timer = (Map<String, Object>) entry.getValue();
                            Instant at = instant(timer.get("due"));
                            if (at.toEpochMilli() <= now) {
                                onTimer(String.valueOf(instance.get("_id")), entry.getKey(), String.valueOf(timer.get("armingId")), at.toEpochMilli());
                            }
                        }
                    }

                    public void onTimer(String key, String timerName, String armingId, long due) {
                        synchronized (stripe(key)) {
                            fireLocked(key, timerName, armingId, due);
                        }
                    }

                    @SuppressWarnings("unchecked")
                    private void fireLocked(String key, String timerName, String armingId, long due) {
                        Document instance = stored(mongo.findById(key, Document.class, COLLECTION));
                        if (instance == null || Boolean.TRUE.equals(instance.get("retired")) || instance.get("halted") != null) {
                            return;
                        }
                        Map<String, Object> timers = new LinkedHashMap<>((Map<String, Object>) instance.get("timers"));
                        Map<String, Object> timer = (Map<String, Object>) timers.get(timerName);
                        if (timer == null || !armingId.equals(String.valueOf(timer.get("armingId")))) {
                            return;
                        }
                        timers.remove(timerName);
                        instance.put("timers", timers);
                        long position = ((Number) instance.get("position")).longValue();
                        List<Map<String, Object>> commands =
                                handleOrHalt("timer:" + timerName, instance, null, Instant.ofEpochMilli(due),
                                        "timer:" + timerName + ":" + armingId, new Registry.EventRef(armingId, "timer:" + timerName), position);
                        if (commands == null) {
                            return;
                        }
                        // A guard miss means another lane advanced, halted or fired the instance: this stale view fires nothing more.
                        if (!commit(instance, stamped(commands, key, armingId), position, timerName, armingId)) {
                            return;
                        }
                        forgive(key, instance.get("failingStep"));
                        dispatchIfOwed(key, instance, commands);
                    }

                    private static void command(List<Map<String, Object>> commands, String name, int index, Map<String, Object> data) {
                        if (data == null) {
                            return;
                        }
                        Map<String, Object> command = new LinkedHashMap<>();
                        command.put("id", index);
                        command.put("command", name);
                        command.put("type", COMMAND_TYPES.get(name));
                        command.put("data", data);
                        commands.add(command);
                    }

                    private static Map<String, Object> data(Object... fields) {
                        Map<String, Object> data = new LinkedHashMap<>();
                        for (int i = 0; i + 1 < fields.length; i += 2) {
                            data.put(String.valueOf(fields[i]), fields[i + 1]);
                        }
                        return data;
                    }

                """.replace("{{defaults}}", String.join("\n", defaults));
        return List.of(text.stripTrailing());
    }

    private static String defaultValue(Field field) {
        Object value = field.defaultValue();
        return switch (field.jsonType()) {
            case "boolean" -> Boolean.parseBoolean(String.valueOf(value)) ? "true" : "false";
            case "integer" -> Long.parseLong(String.valueOf(value)) + "L";
            case "number" -> Double.parseDouble(String.valueOf(value)) + "d";
            case "string" -> Q.string(String.valueOf(value));
            default -> "null";
        };
    }

    private static List<String> emittedCommands(ProcessManager manager) {
        return manager.reactions().stream()
                .flatMap(r -> r.emits().stream())
                .map(ProcessManager.CommandRef::command)
                .distinct()
                .toList();
    }

    static String trigger(ProcessManager.EventRef ref) {
        return ref.boundedContext() + "/" + ref.aggregate() + "/" + ref.event();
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
