package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.feel.ContextLiteral;
import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.EventHandler;
import io.github.rsweet.esdm2opencqrs.model.ExternalSystem;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Proposal 0010: one static method per declared outbound call (a throwing stub per unwired
 * capability), one event handling group per event handler, and one route per inbound webhook that
 * checks the token, maps the payload and dispatches exactly one command.
 */
final class ExternalEmitter {

    private ExternalEmitter() {}

    /** One call a handler's side effect makes. */
    record HandlerCall(String system, String capability) {}

    static void emit(GeneratedProject project, Model model, String basePackage, Wiring wiring) {
        validate(model, wiring);
        if (wiring.isEmpty()) {
            return;
        }
        OpenCqrsAdapter.emitRuntime(project, basePackage, "Dyn", "External");
        emitCalls(project, model, basePackage, wiring);
        for (EventHandler handler : model.eventHandlers()) {
            List<HandlerCall> calls = handlerCalls(model, wiring, handler);
            if (!calls.isEmpty()) {
                emitHandler(project, model, basePackage, handler, calls);
            }
        }
        if (!wiring.inbound().isEmpty()) {
            emitRoutes(project, model, basePackage, wiring);
        }
    }

    /** The 0010 lint errors that would make the emitted code wrong rather than incomplete. */
    static void validate(Model model, Wiring wiring) {
        List<String> errors = new ArrayList<>(wiring.misplaced());
        wiring.outbound().forEach((name, outbound) -> {
            ExternalSystem system = model.externalSystem(name);
            if (system == null) {
                errors.add("outbound/" + name + ".yaml: no external-system " + name + " in the model");
                return;
            }
            if (!system.allowsOutbound()) {
                errors.add("outbound/" + name + ".yaml: " + name + " is " + system.direction());
            }
            for (Wiring.Call call : outbound.calls().values()) {
                if (!system.capabilities().contains(call.capability())) {
                    errors.add("outbound/" + name + ".yaml: " + call.capability() + " is no capability of " + name);
                }
                for (Wiring.BodyField field : call.body()) {
                    if (field.from() == null && field.value() == null) {
                        errors.add("outbound/" + name + ".yaml " + call.capability() + ": body field " + field.name()
                                + " needs from or value");
                    }
                }
            }
        });
        wiring.inbound().forEach((name, inbound) -> {
            ExternalSystem system = model.externalSystem(name);
            if (system == null) {
                errors.add("inbound/" + name + ".yaml: no external-system " + name + " in the model");
                return;
            }
            if (!system.allowsInbound()) {
                errors.add("inbound/" + name + ".yaml: " + name + " is " + system.direction());
            }
            for (Wiring.Route route : inbound.routes().values()) {
                if (!system.capabilities().contains(route.capability())) {
                    errors.add("inbound/" + name + ".yaml: capability " + route.capability() + " is none of " + name);
                }
                if (route.tokenEnv() == null) {
                    errors.add("inbound/" + name + ".yaml " + route.name() + ": the route has no token");
                }
                if (route.tokenKind().equals("hmac") && route.tokenHeader() == null) {
                    errors.add("inbound/" + name + ".yaml " + route.name() + ": an hmac token needs a header");
                }
                if (target(model, route) == null) {
                    errors.add("inbound/" + name + ".yaml " + route.name() + ": no command " + route.commandName());
                }
            }
        });
        if (!errors.isEmpty()) {
            throw new IllegalStateException("0010 wiring:\n  " + String.join("\n  ", errors));
        }
    }

    /** The capability a side effect runs: the system's only call, else the one its rule names. */
    static List<HandlerCall> handlerCalls(Model model, Wiring wiring, EventHandler handler) {
        List<HandlerCall> out = new ArrayList<>();
        for (EventHandler.SideEffect effect : handler.sideEffects()) {
            if (!"external-call".equals(effect.type())) {
                continue;
            }
            Wiring.Outbound outbound = wiring.outbound().get(effect.externalSystem());
            if (outbound == null) {
                ExternalSystem system = model.externalSystem(effect.externalSystem());
                if (system != null && system.capabilities().size() == 1) {
                    out.add(new HandlerCall(effect.externalSystem(), system.capabilities().get(0)));
                }
                continue;
            }
            List<String> calls = List.copyOf(outbound.calls().keySet());
            String rule = effect.rule() == null ? "" : effect.rule();
            List<String> named = calls.size() == 1
                    ? calls
                    : calls.stream().filter(c -> rule.contains(c) || rule.contains(c.replace('-', ' '))).toList();
            if (named.size() != 1) {
                throw new IllegalStateException("0010: event handler " + handler.name()
                        + ": cannot tell which call of " + effect.externalSystem() + " its side effect makes");
            }
            out.add(new HandlerCall(effect.externalSystem(), named.get(0)));
        }
        return out;
    }

    static String method(String system, String capability) {
        return Naming.memberName(system + "-" + capability);
    }

    private static void emitCalls(GeneratedProject project, Model model, String basePackage, Wiring wiring) {
        String pkg = basePackage + ".external";
        String dyn = basePackage + ".support.Dyn";
        FeelDyn values = new FeelDyn(basePackage, root -> switch (root) {
            case "event" -> "(Object) event";
            case "command" -> "(Object) command";
            default -> null;
        });
        List<String> lines = new ArrayList<>();
        lines.add("package " + pkg + ";");
        lines.add("");
        lines.add("import " + basePackage + ".support.External;");
        lines.add("import java.util.LinkedHashMap;");
        lines.add("import java.util.Map;");
        lines.add("");
        lines.add("/** One typed request per outbound call of the wiring files (proposal 0010 section 3). */");
        lines.add("public final class ExternalCalls {");
        lines.add("");
        lines.add("    private ExternalCalls() {}");
        for (ExternalSystem system : model.externalSystems()) {
            if (!system.allowsOutbound()) {
                continue;
            }
            Wiring.Outbound outbound = wiring.outbound().get(system.name());
            Set<String> routed = new LinkedHashSet<>();
            Wiring.Inbound inbound = wiring.inbound().get(system.name());
            if (inbound != null) {
                inbound.routes().values().forEach(route -> routed.add(route.capability()));
            }
            for (String capability : system.capabilities()) {
                Wiring.Call call = outbound == null ? null : outbound.calls().get(capability);
                String name = method(system.name(), capability);
                if (call == null) {
                    if (routed.contains(capability)) {
                        continue;
                    }
                    lines.add("");
                    lines.add("    public static int " + name + "(Map<String, Object> event, Map<String, Object> command,"
                            + " String idempotencyKey) {");
                    lines.add("        throw new External.NotWired(" + Q.string(system.name() + "." + capability
                            + " is not wired: declare a call in external-systems/outbound/" + system.name() + ".yaml") + ");");
                    lines.add("    }");
                    continue;
                }
                lines.add("");
                lines.add("    /** " + system.name() + " " + capability + ": " + call.method() + " " + call.path() + ". */");
                lines.add("    public static int " + name + "(Map<String, Object> event, Map<String, Object> command,"
                            + " String idempotencyKey) {");
                lines.add("        Map<String, Object> body = new LinkedHashMap<>();");
                for (Wiring.BodyField field : call.body()) {
                    String raw = field.from() != null ? values.value(Feel.parse(field.from())) : literal(field.value());
                    lines.add("        body.put(" + Q.string(field.name()) + ", " + typed(dyn, field.type(), raw) + ");");
                }
                String auth = outbound.authKind() == null || outbound.authKind().equals("none") || outbound.authEnv() == null
                        ? "null"
                        : "new External.Auth(" + Q.string(outbound.authKind()) + ", " + Q.string(outbound.authEnv()) + ", "
                                + (outbound.authHeader() == null ? "null" : Q.string(outbound.authHeader())) + ")";
                lines.add("        return External.send(new External.Call(" + Q.string(system.name()) + ", " + Q.string(capability)
                        + ", " + Q.string(call.method()) + ",");
                lines.add("                External.baseUrl(" + Q.string(outbound.baseUrlEnv()) + ", "
                        + Q.string(outbound.literalBaseUrl()) + ") + " + Q.string(call.path()) + ",");
                lines.add("                " + auth + ", " + call.retryTimes() + ", " + call.backoffMillis() + "L), body, idempotencyKey);");
                lines.add("    }");
            }
        }
        lines.add("}");
        project.add(Naming.sourcePath(pkg, "ExternalCalls"), String.join("\n", lines) + "\n");
    }

    private static String literal(Object value) {
        if (value instanceof String text) {
            return Q.string(text);
        }
        if (value instanceof Boolean flag) {
            return flag ? "(Object) true" : "(Object) false";
        }
        if (value instanceof Number number) {
            return number instanceof Double || number instanceof Float ? "(Object) " + number + "d" : "(Object) " + number + "L";
        }
        return "null";
    }

    private static String typed(String dyn, String type, String raw) {
        return switch (type) {
            case "integer" -> dyn + ".asLong(" + raw + ")";
            case "number" -> dyn + ".asDouble(" + raw + ")";
            case "boolean" -> dyn + ".asBoolean(" + raw + ")";
            case "string" -> "java.util.Objects.toString(" + raw + ", \"\")";
            default -> raw;
        };
    }

    private static void emitHandler(
            GeneratedProject project, Model model, String basePackage, EventHandler handler, List<HandlerCall> calls) {
        String pkg = basePackage + ".external";
        String type = Naming.typeName(handler.name()) + "Handler";
        List<String> imports = new ArrayList<>();
        List<String> body = new ArrayList<>();
        List<String> types = new ArrayList<>();
        for (ProcessManager.EventRef ref : handler.handles()) {
            Aggregate aggregate = model.aggregate(ref.boundedContext(), ref.aggregate());
            Event event = aggregate == null ? null : aggregate.event(ref.event());
            if (event == null) {
                throw new IllegalStateException("event handler " + handler.name() + " handles an unknown event " + ref.event());
            }
            String eventType = Naming.typeName(event.name()) + "Event";
            imports.add(basePackage + ".write." + Naming.packageSegment(event.boundedContext()) + "."
                    + Naming.packageSegment(event.aggregate()) + ".events." + eventType);
            types.add("            Map.entry(" + Q.string(event.type()) + ", " + eventType + ".class)");
            body.add("            case " + eventType + " stored -> {");
            for (Field field : event.data().fields()) {
                body.add("                data.put(" + Q.string(field.name()) + ", stored." + Naming.memberName(field.name()) + "());");
            }
            body.add("            }");
        }
        List<String> lines = new ArrayList<>();
        lines.add("package " + pkg + ";");
        lines.add("");
        imports.stream().distinct().sorted().forEach(i -> lines.add("import " + i + ";"));
        lines.add("import " + basePackage + ".support.External;");
        lines.add("import " + basePackage + ".support.Subscription;");
        lines.add("import java.util.LinkedHashMap;");
        lines.add("import java.util.List;");
        lines.add("import java.util.Map;");
        lines.add("import org.springframework.stereotype.Component;");
        lines.add("");
        lines.add("/** Event handler {@code " + handler.name() + "}: its calls run after the event is stored (0010 section 4). */");
        lines.add("@Component");
        lines.add("public class " + type + " implements Subscription.Definition {");
        lines.add("");
        lines.add("    public static final String ID = " + Q.string(Naming.handlerId(handler.name())) + ";");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public String id() {");
        lines.add("        return ID;");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public String formerId() {");
        lines.add("        return " + Q.string("handler-" + handler.name()) + ";");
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
        lines.add("    /** One subject's calls go out in stream order. */");
        lines.add("    @Override");
        lines.add("    public Object key(Object event, Subscription.Event raw) {");
        lines.add("        return raw.subject();");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public void handle(Object event, Subscription.Event raw) {");
        lines.add("        Map<String, Object> data = new LinkedHashMap<>();");
        lines.add("        switch (event) {");
        lines.addAll(body);
        lines.add("            default -> {}");
        lines.add("        }");
        lines.add("        send(data, raw.id());");
        lines.add("    }");
        lines.add("");
        lines.add("    /** Each call carries its causation as idempotency key; a failure goes to the subscription's rule. */");
        lines.add("    public void send(Map<String, Object> data, String eventId) {");
        lines.add("        List<External.Effect> effects = List.of(");
        List<String> effects = new ArrayList<>();
        for (HandlerCall call : calls) {
            effects.add("                key -> ExternalCalls." + method(call.system(), call.capability()) + "(data, Map.of(), key)");
        }
        lines.add(String.join(",\n", effects) + ");");
        lines.add("        External.runEffects(" + Q.string(handler.name()) + ", ID, eventId, effects);");
        lines.add("    }");
        lines.add("}");
        project.add(Naming.sourcePath(pkg, type), String.join("\n", lines) + "\n");
    }

    record Target(Aggregate aggregate, Command command) {}

    static Target target(Model model, Wiring.Route route) {
        Aggregate aggregate = model.aggregate(route.commandContext(), route.commandAggregate());
        Command command = aggregate == null ? null : aggregate.command(route.commandName());
        return command == null ? null : new Target(aggregate, command);
    }

    private static void emitRoutes(GeneratedProject project, Model model, String basePackage, Wiring wiring) {
        String pkg = basePackage + ".external";
        String dyn = basePackage + ".support.Dyn";
        boolean anyIdempotent = wiring.inbound().values().stream()
                .flatMap(i -> i.routes().values().stream())
                .anyMatch(Wiring.Route::idempotent);
        List<String> imports = new ArrayList<>();
        List<String> body = new ArrayList<>();
        FeelDyn payloads = new FeelDyn(basePackage, root -> dyn + ".get((Object) body, " + Q.string(root) + ")");
        for (Wiring.Inbound inbound : wiring.inbound().values()) {
            for (Wiring.Route route : inbound.routes().values()) {
                Target target = target(model, route);
                String commandType = Naming.typeName(target.command().name()) + "Command";
                imports.add(basePackage + ".write." + Naming.packageSegment(target.aggregate().boundedContext()) + "."
                        + Naming.packageSegment(target.aggregate().name()) + ".commands." + commandType);
                Map<String, Object> mapping = ContextLiteral.parse(route.payload());
                body.add("    /** " + inbound.system() + " " + route.capability() + ": one route, one command; the outside never writes an event. */");
                body.add("    @PostMapping(" + Q.string(route.path()) + ")");
                body.add("    public ResponseEntity<Object> " + Naming.memberName(inbound.system() + "-" + route.name()) + "(");
                body.add("            @RequestBody(required = false) byte[] raw,");
                body.add("            @RequestHeader(name = " + Q.string(route.tokenKind().equals("bearer") ? "Authorization" : route.tokenHeader())
                        + ", required = false) String token,");
                body.add("            @RequestHeader(name = CORRELATION_HEADER, required = false) String correlationId) {");
                body.add("        byte[] bytes = raw == null ? new byte[0] : raw;");
                body.add("        if (!External.signatureOk(" + Q.string(route.tokenKind()) + ", " + Q.string(route.tokenEnv())
                        + ", token, bytes)) {");
                body.add("            return ResponseEntity.status(401).body(new ApiError(\"UNAUTHORIZED\", \"bad or missing token\", Map.of(\"errorCode\", \"UNAUTHORIZED\")));");
                body.add("        }");
                body.add("        Map<String, Object> body = object(bytes);");
                body.add("        if (body == null) {");
                body.add("            return ResponseEntity.badRequest().body(new ApiError(\"INVALID_INPUT\", \"the body must be a JSON object\", Map.of(\"errorCode\", \"INVALID_INPUT\")));");
                body.add("        }");
                if (route.idempotent()) {
                    body.add("        String key = External.fingerprint(" + Q.string(route.path()) + ", bytes);");
                    body.add("        Document seen = seen(key);");
                    body.add("        if (seen != null) {");
                    body.add("            return ResponseEntity.status(" + route.answerStatus() + ").body(seen.get(\"answer\"));");
                    body.add("        }");
                }
                body.add("        Map<String, Object> data = new LinkedHashMap<>();");
                for (Map.Entry<String, Object> entry : mapping.entrySet()) {
                    if (!(entry.getValue() instanceof FeelNode node)) {
                        throw new IllegalStateException(route.name() + ": payload entry " + entry.getKey() + " is a nested context");
                    }
                    body.add("        data.put(" + Q.string(entry.getKey()) + ", " + payloads.value(node) + ");");
                }
                List<String> arguments = new ArrayList<>();
                for (Field field : OpenCqrsAdapter.commandFields(target.aggregate(), target.command())) {
                    String value = "data.get(" + Q.string(field.name()) + ")";
                    if (field.name().equals(target.aggregate().identityField())) {
                        arguments.add("data.get(" + Q.string(field.name()) + ") != null ? " + ProcessManagerEmitter.convert(dyn, field, value)
                                + " : Write.newId()");
                    } else {
                        arguments.add(ProcessManagerEmitter.convert(dyn, field, value));
                    }
                }
                String dispatch = "commandRouter.send(toSend, meta)";
                body.add("        " + commandType + " toSend = new " + commandType + "(" + String.join(", ", arguments) + ");");
                body.add("        Map<String, Object> meta = metaData(correlationId);");
                body.add("        Object id = " + BoundaryEmitter.routed(basePackage, model, target.aggregate(), target.command(), dispatch) + ";");
                body.add("        Map<String, Object> answer = new LinkedHashMap<>();");
                body.add("        answer.put(\"id\", id);");
                if (route.idempotent()) {
                    body.add("        remember(key, answer);");
                }
                body.add("        return ResponseEntity.status(" + route.answerStatus() + ").body(answer);");
                body.add("    }");
                body.add("");
            }
        }
        List<String> lines = new ArrayList<>();
        lines.add("package " + pkg + ";");
        lines.add("");
        imports.stream().distinct().sorted().forEach(i -> lines.add("import " + i + ";"));
        lines.add("import " + basePackage + ".support.ApiError;");
        lines.add("import " + basePackage + ".support.Write;");
        lines.add("import " + basePackage + ".support.External;");
        lines.add("import com.opencqrs.framework.command.CommandRouter;");
        lines.add("import java.util.LinkedHashMap;");
        lines.add("import java.util.Map;");
        lines.add("import java.util.UUID;");
        if (anyIdempotent) {
            lines.add("import org.bson.Document;");
            lines.add("import org.springframework.data.mongodb.core.MongoTemplate;");
        }
        lines.add("import org.springframework.http.ResponseEntity;");
        lines.add("import org.springframework.web.bind.annotation.PostMapping;");
        lines.add("import org.springframework.web.bind.annotation.RequestBody;");
        lines.add("import org.springframework.web.bind.annotation.RequestHeader;");
        lines.add("import org.springframework.web.bind.annotation.RestController;");
        lines.add("import tools.jackson.databind.ObjectMapper;");
        lines.add("");
        lines.add("/** The inbound webhooks (proposal 0010 section 4): token first, then the payload mapping, then one command. */");
        lines.add("@RestController");
        lines.add("public class WebhookController {");
        lines.add("");
        lines.add("    private static final String CORRELATION_HEADER = \"X-Correlation-ID\";");
        if (anyIdempotent) {
            lines.add("    private static final String CALLS = \"inbound_calls\";");
            lines.add("    // Where the calls were kept before the family names; moved once at boot.");
            lines.add("    private static final String FORMER_CALLS = \"webhook_calls\";");
        }
        lines.add("");
        lines.add("    private final CommandRouter commandRouter;");
        lines.add("    private final ObjectMapper objectMapper;");
        if (anyIdempotent) {
            lines.add("    private final MongoTemplate mongo;");
        }
        lines.add("");
        lines.add("    public WebhookController(CommandRouter commandRouter, ObjectMapper objectMapper"
                + (anyIdempotent ? ", MongoTemplate mongo" : "") + ") {");
        lines.add("        this.commandRouter = commandRouter;");
        lines.add("        this.objectMapper = objectMapper;");
        if (anyIdempotent) {
            lines.add("        this.mongo = mongo;");
            lines.add("        if (mongo.collectionExists(FORMER_CALLS) && !mongo.collectionExists(CALLS)) {");
            lines.add("            mongo.getCollection(FORMER_CALLS).renameCollection(");
            lines.add("                    new com.mongodb.MongoNamespace(mongo.getDb().getName(), CALLS));");
            lines.add("        }");
        }
        lines.add("    }");
        lines.add("");
        lines.addAll(body);
        if (anyIdempotent) {
            lines.add("    /** The answer an earlier delivery of the same call got, or null. */");
            lines.add("    private Document seen(String key) {");
            lines.add("        return mongo.findById(key, Document.class, CALLS);");
            lines.add("    }");
            lines.add("");
            lines.add("    private void remember(String key, Object answer) {");
            lines.add("        mongo.save(new Document(\"_id\", key).append(\"answer\", answer), CALLS);");
            lines.add("    }");
            lines.add("");
        }
        lines.add("    @SuppressWarnings(\"unchecked\")");
        lines.add("    private Map<String, Object> object(byte[] bytes) {");
        lines.add("        try {");
        lines.add("            Object parsed = bytes.length == 0 ? Map.of() : objectMapper.readValue(bytes, Object.class);");
        lines.add("            return parsed instanceof Map<?, ?> map ? (Map<String, Object>) map : null;");
        lines.add("        } catch (RuntimeException e) {");
        lines.add("            return null;");
        lines.add("        }");
        lines.add("    }");
        lines.add("");
        lines.add("    private static Map<String, Object> metaData(String correlationId) {");
        lines.add("        return Map.of(\"correlationid\", correlationId == null ? UUID.randomUUID().toString() : correlationId);");
        lines.add("    }");
        lines.add("}");
        project.add(Naming.sourcePath(pkg, "WebhookController"), String.join("\n", lines) + "\n");
    }

    /** The wiring's env var names, passed through to the api service of the emitted compose. */
    static List<String> envNames(Wiring wiring) {
        Set<String> names = new java.util.TreeSet<>();
        wiring.outbound().values().forEach(o -> {
            names.add(o.baseUrlEnv());
            if (o.authEnv() != null) {
                names.add(o.authEnv());
            }
        });
        wiring.inbound().values().forEach(i -> i.routes().values().forEach(r -> {
            if (r.tokenEnv() != null) {
                names.add(r.tokenEnv());
            }
        }));
        return List.copyOf(names);
    }

    static String composeWithEnv(String compose, Wiring wiring) {
        List<String> names = envNames(wiring);
        if (names.isEmpty()) {
            return compose;
        }
        List<String> lines = new ArrayList<>(List.of(compose.split("\n", -1)));
        // Both roles get the wiring: the api sends commands, the worker runs the outbound handlers.
        for (String service : List.of("  worker:", "  api:")) {
            int start = lines.indexOf(service);
            int environment = -1;
            for (int i = start + 1; start >= 0 && i < lines.size() && !lines.get(i).matches("  \\S.*"); i++) {
                if (lines.get(i).equals("    environment:")) {
                    environment = i;
                    break;
                }
            }
            if (environment < 0) {
                continue;
            }
            int end = environment + 1;
            while (end < lines.size() && lines.get(end).startsWith("      ")) {
                end++;
            }
            lines.addAll(end, names.stream().map(n -> "      " + n + ": \"${" + n + ":-}\"").toList());
        }
        return String.join("\n", lines);
    }
}
