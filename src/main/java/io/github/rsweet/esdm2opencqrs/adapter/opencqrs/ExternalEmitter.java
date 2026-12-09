package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.EventHandler;
import io.github.rsweet.esdm2opencqrs.model.ExternalSystem;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import io.github.rsweet.esdm2opencqrs.plan.CompiledRule;
import io.github.rsweet.esdm2opencqrs.plan.WiringPlan;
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

    static void emit(GeneratedProject project, Model model, String basePackage, Wiring wiring) {
        WiringPlan plan = WiringPlan.of(model, wiring);
        if (wiring.isEmpty()) {
            return;
        }
        OpenCqrsAdapter.emitRuntime(project, basePackage, "Dyn", "Numbers", "External");
        emitCalls(project, model, basePackage, wiring, plan);
        plan.handlers().forEach(handler -> emitHandler(project, model, basePackage, handler));
        if (!wiring.inbound().isEmpty()) {
            emitRoutes(project, basePackage, wiring, plan);
        }
    }

    static String method(String system, String capability) {
        return Naming.memberName(system + "-" + capability);
    }

    private static void emitCalls(GeneratedProject project, Model model, String basePackage, Wiring wiring, WiringPlan plan) {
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
                if (!bodiless(call)) {
                    lines.add("        Map<String, Object> body = new LinkedHashMap<>();");
                }
                for (Wiring.BodyField field : call.body()) {
                    String raw = field.from() != null ? values.value(plan.call(system.name(), capability).body().get(field.name())) : literal(field.value());
                    lines.add("        body.put(" + Q.string(field.name()) + ", " + typed(dyn, field.type(), raw) + ");");
                }
                String auth = outbound.authKind() == null || outbound.authKind().equals("none") || outbound.authEnv() == null
                        ? "null"
                        : "new External.Auth(" + Q.string(outbound.authKind()) + ", " + Q.string(outbound.authEnv()) + ", "
                                + (outbound.authHeader() == null ? "null" : Q.string(outbound.authHeader())) + ")";
                lines.add("        return External.send(new External.Call(" + Q.string(system.name()) + ", " + Q.string(capability)
                        + ", " + Q.string(call.method()) + ",");
                lines.add("                " + Q.string(call.path()) + ", External.baseUrl(" + Q.string(outbound.baseUrlEnv()) + ", "
                        + Q.string(outbound.literalBaseUrl()) + ") + " + filledPath(call, plan.call(system.name(), capability).params(), dyn, values) + ", " + Q.string(outbound.baseUrlEnv()) + ",");
                lines.add("                " + auth + ", " + call.retryTimes() + ", " + call.backoffMillis() + "L, " + call.logResponse() + "), "
                        + (bodiless(call) ? "null" : "body") + ", idempotencyKey);");
                lines.add("    }");
            }
        }
        lines.add("}");
        project.add(Naming.sourcePath(pkg, "ExternalCalls"), String.join("\n", lines) + "\n");
    }

    private static boolean bodiless(Wiring.Call call) {
        return List.of("GET", "HEAD").contains(call.method());
    }

    /** The path with every hole filled by one encoded segment. */
    private static String filledPath(Wiring.Call call, Map<String, FeelNode> nodes, String dyn, FeelDyn values) {
        List<String> parts = new ArrayList<>();
        int at = 0;
        java.util.regex.Matcher holes = java.util.regex.Pattern.compile("\\{([^{}]+)}").matcher(call.path());
        while (holes.find()) {
            Wiring.BodyField value = call.params().stream().filter(each -> each.name().equals(holes.group(1))).findFirst()
                    .orElseThrow(() -> new IllegalStateException("0010: the path " + call.path() + " has the hole {" + holes.group(1) + "} without an entry in params"));
            parts.add(Q.string(call.path().substring(at, holes.start())));
            String raw = value.from() != null ? values.value(nodes.get(value.name())) : literal(value.value());
            parts.add("External.segment(" + Q.string(value.name()) + ", " + typed(dyn, value.type(), raw) + ")");
            at = holes.end();
        }
        if (parts.isEmpty() || at < call.path().length()) {
            parts.add(Q.string(call.path().substring(at)));
        }
        return String.join(" + ", parts);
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
            case "string" -> "java.util.Objects.toString(" + raw + ", null)";
            default -> raw;
        };
    }

    private static void emitHandler(
            GeneratedProject project, Model model, String basePackage, WiringPlan.Handler plan) {
        EventHandler handler = plan.handler();
        String pkg = basePackage + ".external";
        String type = Naming.typeName(handler.name()) + "Handler";
        List<String> imports = new ArrayList<>();
        List<String> types = new ArrayList<>();
        for (Event event : plan.events()) {
            String eventType = Naming.typeName(event.name()) + "Event";
            imports.add(basePackage + ".write." + Naming.packageSegment(event.boundedContext()) + "."
                    + Naming.packageSegment(event.aggregate()) + ".events." + eventType);
            types.add("            Map.entry(" + Q.string(event.type()) + ", " + eventType + ".class)");
        }
        List<String> lines = new ArrayList<>();
        lines.add("package " + pkg + ";");
        lines.add("");
        imports.stream().distinct().sorted().forEach(i -> lines.add("import " + i + ";"));
        lines.add("import " + basePackage + ".support.External;");
        lines.add("import " + basePackage + ".support.Subscription;");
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
        lines.add("        send(raw.payload(), raw.id());");
        lines.add("    }");
        lines.add("");
        lines.add("    /** Each call carries its causation as idempotency key; a failure goes to the subscription's rule. */");
        lines.add("    public void send(Map<String, Object> data, String eventId) {");
        FeelDyn rules = new FeelDyn(basePackage, root -> basePackage + ".support.Dyn.get(data, " + Q.string(root) + ")");
        for (CompiledRule constraint : plan.constraints()) {
            lines.add("        if (!" + rules.test(constraint.node()) + ") {");
            lines.add("            External.skipped(" + Q.string(handler.name()) + ", eventId, " + Q.string(constraint.name()) + ");");
            lines.add("            return;");
            lines.add("        }");
        }
        lines.add("        List<External.Effect> effects = List.of(");
        List<String> effects = new ArrayList<>();
        for (WiringPlan.CallRef call : plan.calls()) {
            effects.add("                key -> ExternalCalls." + method(call.system(), call.capability()) + "(data, Map.of(), key)");
        }
        lines.add(String.join(",\n", effects) + ");");
        lines.add("        External.runEffects(" + Q.string(handler.name()) + ", ID, eventId, effects);");
        lines.add("    }");
        lines.add("}");
        project.add(Naming.sourcePath(pkg, type), String.join("\n", lines) + "\n");
    }

    private static void emitRoutes(GeneratedProject project, String basePackage, Wiring wiring, WiringPlan plan) {
        String pkg = basePackage + ".external";
        String dyn = basePackage + ".support.Dyn";
        boolean anyIdempotent = wiring.inbound().values().stream()
                .flatMap(i -> i.routes().values().stream())
                .anyMatch(Wiring.Route::idempotent);
        Set<String> imports = new java.util.TreeSet<>();
        Map<String, String> senders = new java.util.TreeMap<>();
        List<String> body = new ArrayList<>();
        FeelDyn payloads = new FeelDyn(basePackage, root -> dyn + ".get(body, " + Q.string(root) + ")");
        for (Wiring.Inbound inbound : wiring.inbound().values()) {
            for (Wiring.Route route : inbound.routes().values()) {
                WiringPlan.Route target = plan.route(inbound.system(), route.name());
                String senderType = Naming.typeName(target.aggregate().name()) + "Commands";
                String sender = Naming.memberName(target.aggregate().name()) + "Commands";
                imports.add(OpenCqrsAdapter.writePackage(basePackage, target.aggregate()) + "." + senderType);
                senders.put(sender, senderType);
                body.add("");
                body.add("    /** " + inbound.system() + " " + route.capability() + ": one route, one command; the outside never writes an event. */");
                body.add("    @PostMapping(" + Q.string(route.path()) + ")");
                body.add("    public ResponseEntity<Object> " + Naming.memberName(inbound.system() + "-" + route.name()) + "(");
                body.add("            HttpServletRequest request,");
                body.add("            @RequestHeader(name = " + Q.string(route.tokenKind().equals("bearer") ? "Authorization" : route.tokenHeader())
                        + ", required = false) String token) {");
                body.add("        byte[] bytes = Body.read(request);");
                body.add("        if (!External.signatureOk(" + Q.string(route.tokenKind()) + ", " + Q.string(route.tokenEnv())
                        + ", token, bytes)) {");
                body.add("            return ResponseEntity.status(401).body(new ApiError(\"UNAUTHORIZED\", \"bad or missing token\", Map.of(\"errorCode\", \"UNAUTHORIZED\")));");
                body.add("        }");
                body.add("        Object body = Body.parse(request, bytes);");
                body.add("        if (!(body instanceof Map)) {");
                body.add("            throw Errors.invalidInput(\"the body must be a JSON object\");");
                body.add("        }");
                if (route.idempotent()) {
                    body.add("        String key = External.fingerprint(" + Q.string(route.path()) + ", bytes);");
                    body.add("        Object earlier = seen(key);");
                    body.add("        if (earlier != null) {");
                    body.add("            return ResponseEntity.status(" + route.answerStatus() + ").body(earlier);");
                    body.add("        }");
                }
                body.add("        Map<String, Object> data = new LinkedHashMap<>();");
                target.payload().forEach((field, node) -> body.add("        data.put(" + Q.string(field) + ", " + payloads.value(node) + ");"));
                body.add("        Map<String, Object> answer = Map.of(\"id\", " + sender + ".run" + Naming.typeName(target.command().name())
                        + "(new Write.Outside(EventSchemas.mapped(" + Q.string(OpenCqrsAdapter.commandType(target.command())) + ", data)), " + (route.idempotent() ? "Write.requested(External.inboundCausation(key))" : "Write.requested()") + "));");
                if (route.idempotent()) {
                    body.add("        remember(key, answer);");
                }
                body.add("        return ResponseEntity.status(" + route.answerStatus() + ").body(answer);");
                body.add("    }");
            }
        }
        for (String support : List.of("ApiError", "Body", "Errors", "EventSchemas", "External", "Write")) {
            imports.add(basePackage + ".support." + support);
        }
        imports.addAll(List.of("java.util.LinkedHashMap", "java.util.Map", "org.springframework.http.ResponseEntity",
                "jakarta.servlet.http.HttpServletRequest", "org.springframework.web.bind.annotation.PostMapping",
                "org.springframework.web.bind.annotation.RequestHeader", "org.springframework.web.bind.annotation.RestController"));
        if (anyIdempotent) {
            imports.addAll(List.of("com.mongodb.client.model.UpdateOptions", "org.bson.Document",
                    "org.springframework.data.mongodb.core.MongoTemplate"));
        }
        List<String> lines = new ArrayList<>();
        lines.add("package " + pkg + ";");
        lines.add("");
        imports.forEach(i -> lines.add("import " + i + ";"));
        lines.add("");
        lines.add("/** The inbound webhooks (proposal 0010 section 4): token first, then the payload mapping, then one command. */");
        lines.add("@RestController");
        lines.add("public class WebhookController {");
        lines.add("");
        List<String> parameters = new ArrayList<>();
        senders.forEach((sender, senderType) -> parameters.add(senderType + " " + sender));
        if (anyIdempotent) {
            parameters.add("MongoTemplate mongo");
        }
        parameters.forEach(parameter -> lines.add("    private final " + parameter + ";"));
        lines.add("");
        lines.add("    public WebhookController(" + String.join(", ", parameters) + ") {");
        parameters.stream().map(parameter -> parameter.substring(parameter.indexOf(' ') + 1))
                .forEach(name -> lines.add("        this." + name + " = " + name + ";"));
        lines.add("    }");
        lines.addAll(body);
        if (anyIdempotent) {
            lines.add("");
            lines.add("    /** The answer an identical earlier call got, or null; calls of older releases are kept under the second name. */");
            lines.add("    private Object seen(String key) {");
            lines.add("        for (String calls : new String[] {\"inbound_calls\", \"webhook_calls\"}) {");
            lines.add("            Document call = mongo.getDb().getCollection(calls).find(new Document(\"_id\", key)).first();");
            lines.add("            if (call != null) {");
            lines.add("                return call.get(\"answer\");");
            lines.add("            }");
            lines.add("        }");
            lines.add("        return null;");
            lines.add("    }");
            lines.add("");
            lines.add("    private void remember(String key, Map<String, Object> answer) {");
            lines.add("        mongo.getDb().getCollection(\"inbound_calls\").updateOne(new Document(\"_id\", key),");
            lines.add("                new Document(\"$setOnInsert\", new Document(\"answer\", new Document(answer))), new UpdateOptions().upsert(true));");
            lines.add("    }");
        }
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
