package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.feel.ContextLiteral;
import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelException;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.feel.FeelType;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.Command;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.EventHandler;
import io.github.rsweet.esdm2opencqrs.model.ExternalSystem;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ProcessManager.CommandRef;
import io.github.rsweet.esdm2opencqrs.model.Raw;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import io.github.rsweet.esdm2opencqrs.support.Values;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The external systems of a model with their wiring files (proposal 0010): the rules of the files, resolved and checked. */
public final class WiringPlan {

    /** The expressions of one call; an entry with a fixed value has none. */
    public record Call(Map<String, FeelNode> params, Map<String, FeelNode> body) {}

    public record Route(Map<String, FeelNode> payload, Aggregate aggregate, Command command) {}

    public record CallRef(String system, String capability) {}

    public record Handler(EventHandler handler, List<Event> events, List<CallRef> calls, List<CompiledRule> constraints) {}

    private static final Pattern SECRET = Pattern.compile(
            "^(sk|pk|rk|xkey|key|tok)[-_].*|^[A-Za-z0-9+/]{32,}={0,2}$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ENV_NAME = Pattern.compile("[A-Z][A-Z0-9_]*");
    private static final Pattern BASE_URL = Pattern.compile("(https?://.*|\\$\\{[A-Z][A-Z0-9_]*})");
    private static final Pattern HOLE = Pattern.compile("\\{([^{}]*)}");
    private static final List<String> METHODS = List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");
    private static final List<String> TYPES = List.of("string", "integer", "number", "boolean", "array", "object");

    private static final Map<String, List<String>> KEYS = Map.ofEntries(
            Map.entry("outbound", List.of("system", "description", "base-url", "auth", "calls")),
            Map.entry("auth", List.of("kind", "env", "header")),
            Map.entry("call", List.of("description", "method", "path", "params", "body", "retry", "response")),
            Map.entry("value", List.of("type", "from", "value")),
            Map.entry("retry", List.of("times", "backoff")),
            Map.entry("response", List.of("log")),
            Map.entry("inbound", List.of("system", "description", "routes")),
            Map.entry("route", List.of("description", "capability", "path", "token", "payload", "command", "answer")),
            Map.entry("token", List.of("kind", "env", "header")),
            Map.entry("command", List.of("boundedContext", "aggregate", "dynamicConsistencyBoundary", "name")),
            Map.entry("answer", List.of("status", "idempotent")));

    private final Model model;
    private final Wiring.Documents documents;
    private final Findings findings;
    private final List<Handler> handlers = new ArrayList<>();
    private final Map<CallRef, List<Map<String, FeelType>>> scopes = new LinkedHashMap<>();
    private final Map<CallRef, Call> calls = new LinkedHashMap<>();
    private final Map<CallRef, Route> routes = new LinkedHashMap<>();
    private final Set<CallRef> wired = new LinkedHashSet<>();

    private WiringPlan(Model model, Wiring.Documents documents, Findings findings) {
        this.model = model;
        this.documents = documents;
        this.findings = findings;
    }

    public static WiringPlan of(Model model, Wiring wiring) {
        return of(model, wiring, new Findings());
    }

    static WiringPlan of(Model model, Wiring wiring, Findings findings) {
        findings.add(wiring.documents().findings());
        WiringPlan plan = new WiringPlan(model, wiring.documents(), findings);
        model.eventHandlers().forEach(plan::handler);
        plan.documents.outbound().forEach(plan::outbound);
        plan.documents.inbound().forEach(plan::inbound);
        for (ExternalSystem system : model.externalSystems()) {
            system.capabilities().stream().filter(capability -> !plan.wired.contains(new CallRef(system.name(), capability))).forEach(capability ->
                    plan.warn("W1", "external system \"" + system.name() + "\"", "\"" + capability + "\" has no call and no route, so it is a stub"));
        }
        return plan;
    }

    /** The event handlers that make a call. */
    public List<Handler> handlers() {
        return handlers;
    }

    public Call call(String system, String capability) {
        return calls.get(new CallRef(system, capability));
    }

    public Route route(String system, String route) {
        return routes.get(new CallRef(system, route));
    }

    private void fail(String code, String where, String message) {
        findings.error("0010 " + code + ": " + where + ": " + message);
    }

    private void warn(String code, String where, String message) {
        findings.warn("0010 " + code + ": " + where + ": " + message);
    }

    private Map<String, Object> read(String where, Object raw, String keys) {
        Map<String, Object> map = Raw.record(raw);
        map.keySet().stream().filter(key -> !KEYS.get(keys).contains(key)).forEach(key -> fail("E10", where, "unknown key \"" + key + "\""));
        return map;
    }

    private void environment(String where, Object name) {
        if (name == null) {
            fail("E7", where, "env is missing");
            return;
        }
        String text = String.valueOf(name);
        if (text.length() > 40 || SECRET.matcher(text).matches() || !ENV_NAME.matcher(text).matches()) {
            fail("E3", where, "env holds " + text.substring(0, Math.min(6, text.length())) + "..., which looks like a value, not an env var name");
        }
    }

    /** The system of a file, when the catalog has it and its direction allows the side. */
    private ExternalSystem system(String side, String name) {
        String where = side + "/" + name + ".yaml";
        ExternalSystem system = model.externalSystem(name);
        if (system == null) {
            fail("E1", where, "\"" + name + "\" is not an external-system of the catalog");
        } else if (side.equals("outbound") ? !system.allowsOutbound() : !system.allowsInbound()) {
            fail("E1", where, "\"" + name + "\" is " + system.direction() + ", so it has no " + side + " side");
        }
        return system;
    }

    // ---- outbound -------------------------------------------------------------------------------------------

    private void outbound(String name, Map<String, Object> document) {
        String where = "outbound/" + name + ".yaml";
        ExternalSystem system = system("outbound", name);
        if (system == null) {
            return;
        }
        read(where, document, "outbound");
        Object auth = document.get("auth");
        if (auth != null && !auth.equals("none")) {
            Map<String, Object> entry = read(where + " auth", auth, "auth");
            Object kind = entry.get("kind");
            if (!List.of("bearer", "basic", "header").contains(String.valueOf(kind))) {
                fail("E7", where + " auth", "the kind \"" + kind + "\" is not bearer, basic or header");
            }
            if ("header".equals(kind) && entry.get("header") == null) {
                fail("E7", where + " auth", "the kind header needs the name of the header");
            }
            environment(where + " auth", entry.get("env"));
        }
        String base = Raw.string(document.get("base-url"), "");
        if (!BASE_URL.matcher(base).matches()) {
            fail("E7", where, "the base-url \"" + base + "\" is neither an absolute URL nor ${ENV_NAME}");
        }
        Raw.record(document.get("calls")).forEach((capability, raw) -> call(where + " " + capability, system, capability, raw));
    }

    private void call(String at, ExternalSystem system, String capability, Object raw) {
        Map<String, Object> call = read(at, raw, "call");
        if (!system.capabilities().contains(capability)) {
            fail("E2", at, "\"" + capability + "\" is no capability of \"" + system.name() + "\"");
        }
        String method = Raw.string(call.get("method"), "POST").toUpperCase(Locale.ROOT);
        if (!METHODS.contains(method)) {
            fail("E7", at, "the method \"" + method + "\" is not known");
        }
        String path = Raw.string(call.get("path"), "/");
        if (!path.startsWith("/")) {
            fail("E7", at, "the path \"" + path + "\" does not begin with a slash");
        }
        CallRef ref = new CallRef(system.name(), capability);
        Map<String, FeelType> scope;
        if (scopes.containsKey(ref)) {
            scope = Map.of("event", FeelType.object(FeelType.common(scopes.get(ref))));
        } else {
            warn("W5", at, "no event handler makes this call");
            scope = Map.of("event", FeelType.ANY, "command", FeelType.ANY);
        }
        Set<String> given = Raw.record(call.get("params")).keySet();
        Set<String> holes = new LinkedHashSet<>();
        for (Matcher hole = HOLE.matcher(path); hole.find();) {
            holes.add(hole.group(1));
        }
        holes.stream().filter(hole -> !given.contains(hole))
                .forEach(hole -> fail("E8", at, "the path has the hole \"{" + hole + "}\" without an entry in params"));
        given.stream().filter(param -> !holes.contains(param))
                .forEach(param -> fail("E8", at, "params has \"" + param + "\", the path has no such hole"));
        if (!Raw.record(call.get("body")).isEmpty() && List.of("GET", "HEAD").contains(method)) {
            fail("E7", at, method + " has no body");
        }
        retry(at, call.get("retry"));
        Object log = read(at + " response", call.get("response"), "response").get("log");
        if (log != null && !(log instanceof Boolean)) {
            fail("E7", at + " response", "log is \"" + log + "\", not true or false");
        }
        wired.add(ref);
        calls.put(ref, new Call(values(at + " params", call.get("params"), scope), values(at + " body", call.get("body"), scope)));
    }

    private void retry(String at, Object raw) {
        if (raw == null) {
            warn("W2", at, "no retry, one attempt only");
            return;
        }
        Map<String, Object> retry = read(at + " retry", raw, "retry");
        Object times = retry.get("times");
        if (times != null && !(times instanceof Integer count && count >= 1)) {
            fail("E7", at + " retry", "times is \"" + times + "\", not a whole number from 1");
        }
        if (Wiring.millis(Raw.string(retry.get("backoff"), "0")).isEmpty()) {
            fail("E7", at + " retry", "the backoff \"" + retry.get("backoff") + "\" is not like 500ms, 2s or 1m");
        }
    }

    private Map<String, FeelNode> values(String where, Object raw, Map<String, FeelType> scope) {
        Map<String, FeelNode> nodes = new LinkedHashMap<>();
        Raw.record(raw).forEach((name, rawSpec) -> {
            String at = where + "." + name;
            Map<String, Object> spec = read(at, rawSpec, "value");
            String type = Raw.string(spec.get("type"), "string");
            if (!TYPES.contains(type)) {
                fail("E7", at, "the type \"" + type + "\" is not known");
            }
            if (spec.containsKey("from") == spec.containsKey("value")) {
                fail("E8", at, "it needs either from or value");
            } else if (spec.containsKey("from")) {
                Feel.Read read = Feel.read(String.valueOf(spec.get("from")), scope, FeelType.ANY_VALUE);
                read.errors().forEach(error -> fail("E8", at, error));
                nodes.put(name, read.node());
            } else if (!fits(type, spec.get("value"))) {
                fail("E8", at, "the value " + Values.text(spec.get("value")) + " is not of the type \"" + type + "\"");
            }
        });
        return nodes;
    }

    private static boolean fits(String type, Object value) {
        return value == null || switch (type) {
            case "string" -> value instanceof String;
            case "integer" -> value instanceof Number number && number.doubleValue() % 1 == 0;
            case "number" -> value instanceof Number;
            case "boolean" -> value instanceof Boolean;
            case "array" -> value instanceof Collection<?>;
            case "object" -> value instanceof Map<?, ?>;
            default -> true;
        };
    }

    // ---- inbound --------------------------------------------------------------------------------------------

    private void inbound(String name, Map<String, Object> document) {
        ExternalSystem system = system("inbound", name);
        if (system != null) {
            read("inbound/" + name + ".yaml", document, "inbound");
            Raw.record(document.get("routes")).forEach((route, raw) -> route("inbound/" + name + ".yaml " + route, system, route, raw));
        }
    }

    private void route(String at, ExternalSystem system, String name, Object raw) {
        Map<String, Object> route = read(at, raw, "route");
        String capability = Raw.string(route.get("capability"), "");
        if (!system.capabilities().contains(capability)) {
            fail("E2", at, "\"" + capability + "\" is no capability of \"" + system.name() + "\"");
        }
        wired.add(new CallRef(system.name(), capability));
        Map<String, Object> token = read(at + " token", route.get("token"), "token");
        Object kind = token.get("kind");
        if (!"hmac".equals(kind) && !"bearer".equals(kind)) {
            fail("E7", at, "the token kind \"" + kind + "\" is not hmac or bearer");
        }
        environment(at + " token", token.get("env"));
        if ("hmac".equals(kind) && token.get("header") == null) {
            fail("E7", at, "an hmac token needs the name of its header");
        }
        String path = Raw.string(route.get("path"), "");
        if (!path.startsWith("/hooks/" + system.name() + "/")) {
            fail("E7", at, "the path \"" + path + "\" does not sit under /hooks/" + system.name() + "/");
        }
        answer(at, route.get("answer"));
        command(at, system, name, route);
    }

    private void answer(String at, Object raw) {
        Map<String, Object> answer = read(at + " answer", raw, "answer");
        Object status = answer.get("status");
        if (status != null && !(status instanceof Integer code && code >= 200 && code <= 299)) {
            fail("E7", at, "the answer status \"" + status + "\" is not from 200 to 299");
        }
        Object idempotent = answer.get("idempotent");
        if (idempotent != null && !(idempotent instanceof Boolean)) {
            fail("E7", at, "idempotent is \"" + idempotent + "\", not true or false");
        }
        if (!Boolean.TRUE.equals(idempotent)) {
            warn("W3", at, "it answers idempotent: false, so a repeated call sends the command again");
        }
    }

    private void command(String at, ExternalSystem system, String name, Map<String, Object> route) {
        Map<String, Object> raw = read(at + " command", route.get("command"), "command");
        String context = Raw.string(raw.get("boundedContext"), "");
        String commandName = Raw.string(raw.get("name"), "");
        if (model.boundedContexts().stream().filter(each -> each.name().equals(context))
                .anyMatch(each -> each.queries().stream().anyMatch(query -> query.name().equals(commandName)))) {
            fail("E6", at, "\"" + commandName + "\" is a query, not a command");
            return;
        }
        CommandRef ref = new CommandRef(
                context, Raw.string(raw.get("aggregate"), context), commandName, Raw.stringOrNull(raw.get("dynamicConsistencyBoundary")));
        Command command = model.command(ref);
        if (command == null) {
            fail("E4", at, "\"" + commandName + "\" is no command of the model");
            return;
        }
        Map<String, String> entries;
        try {
            entries = ContextLiteral.entries(Raw.string(route.get("payload"), ""));
        } catch (FeelException syntax) {
            fail("E4", at, "payload: " + syntax.getMessage());
            return;
        }
        Map<String, FeelType> types = FeelType.scope(command.data());
        Map<String, FeelNode> payload = new LinkedHashMap<>();
        entries.forEach((key, text) -> {
            if (!command.data().has(key)) {
                fail("E4", at, "the payload has \"" + key + "\", which \"" + commandName + "\" does not declare");
            }
            // The body of a foreign system has no schema, so every name of it is open.
            Feel.Read read = Feel.read(text, Map.of(FeelType.EVERY_NAME, FeelType.ANY), types.getOrDefault(key, FeelType.ANY_VALUE));
            read.errors().forEach(error -> fail("E4", at, "payload " + key + ": " + error));
            payload.put(key, read.node());
        });
        for (Field field : command.data().fields()) {
            if (field.required() && !field.hasDefault() && !entries.containsKey(field.name())) {
                fail("E4", at, "the payload misses \"" + field.name() + "\", which \"" + commandName + "\" requires");
            }
        }
        routes.put(new CallRef(system.name(), name), new Route(payload, model.aggregate(ref), command));
    }

    // ---- event handlers -------------------------------------------------------------------------------------

    private void handler(EventHandler handler) {
        String where = "event handler \"" + handler.name() + "\"";
        handler.handles().stream().filter(ref -> model.event(ref) == null)
                .forEach(ref -> fail("E9", where, "the event \"" + ref.event() + "\" does not exist"));
        List<Event> events = handler.handles().stream().map(model::event).filter(Objects::nonNull).toList();
        List<Map<String, FeelType>> data = events.stream().map(event -> FeelType.scope(event.data())).toList();
        List<CallRef> made = new ArrayList<>();
        for (EventHandler.SideEffect effect : handler.sideEffects()) {
            if (!"external-call".equals(effect.type())) {
                warn("W4", where, "the side effect \"" + effect.rule() + "\" of type other is not compiled");
                continue;
            }
            CallRef call = effectCall(where, effect);
            if (call != null) {
                scopes.computeIfAbsent(call, key -> new ArrayList<>()).add(FeelType.common(data));
                made.add(call);
            }
        }
        List<CompiledRule> constraints = CompiledRule.all(where, "constraint", handler.constraints(), data, findings);
        if (!made.isEmpty()) {
            handlers.add(new Handler(handler, events, made, constraints));
        }
    }

    /** What an external-call side effect runs: the only call of the system, else the one its rule names. */
    private CallRef effectCall(String where, EventHandler.SideEffect effect) {
        ExternalSystem system = model.externalSystem(effect.externalSystem());
        if (system == null) {
            fail("E9", where, "\"" + effect.externalSystem() + "\" is not an external-system of the catalog");
            return null;
        }
        Set<String> declared = Raw.record(documents.outbound().getOrDefault(system.name(), Map.of()).get("calls")).keySet();
        List<String> made = List.copyOf(declared.isEmpty() ? system.capabilities() : declared);
        String rule = String.valueOf(effect.rule());
        List<String> named = made.size() == 1 ? made
                : made.stream().filter(call -> rule.contains(call) || rule.contains(call.replace('-', ' '))).toList();
        if (named.size() != 1) {
            fail("E9", where, "its rule does not tell which call of \"" + system.name() + "\" it makes");
            return null;
        }
        return new CallRef(system.name(), named.getFirst());
    }
}
