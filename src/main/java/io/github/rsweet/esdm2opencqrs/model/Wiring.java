package io.github.rsweet.esdm2opencqrs.model;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The wiring files of proposal 0010: {@code external-systems/outbound/<system>.yaml} (the calls we
 * make) and {@code external-systems/inbound/<system>.yaml} (the routes they call). They hold env
 * var names, never values.
 */
public record Wiring(Map<String, Outbound> outbound, Map<String, Inbound> inbound, List<String> misplaced) {

    public record BodyField(String name, String type, String from, Object value) {}

    public record Call(String capability, String method, String path, List<BodyField> body, int retryTimes, long backoffMillis) {}

    public record Outbound(String system, String baseUrl, String authKind, String authEnv, String authHeader, Map<String, Call> calls) {

        /** The env var that sets the base URL: the one {@code ${NAME}} names, else {@code <SYSTEM>_BASE_URL}. */
        public String baseUrlEnv() {
            if (baseUrl.startsWith("${") && baseUrl.endsWith("}")) {
                return baseUrl.substring(2, baseUrl.length() - 1);
            }
            return system.toUpperCase().replace('-', '_') + "_BASE_URL";
        }

        public String literalBaseUrl() {
            return baseUrl.startsWith("${") ? "" : baseUrl;
        }
    }

    public record Route(
            String name,
            String capability,
            String path,
            String tokenKind,
            String tokenEnv,
            String tokenHeader,
            String payload,
            String commandContext,
            String commandAggregate,
            String commandName,
            int answerStatus,
            boolean idempotent) {}

    public record Inbound(String system, Map<String, Route> routes) {}

    public static Wiring empty() {
        return new Wiring(Map.of(), Map.of(), List.of());
    }

    public boolean isEmpty() {
        return outbound.isEmpty() && inbound.isEmpty();
    }

    /** Loads {@code <dir>/outbound/*.yaml} and {@code <dir>/inbound/*.yaml}; a missing folder is no wiring. */
    public static Wiring load(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return empty();
        }
        Map<String, Outbound> outbound = new LinkedHashMap<>();
        Map<String, Inbound> inbound = new LinkedHashMap<>();
        List<String> misplaced = new ArrayList<>();
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                String side = dir.relativize(file).getNameCount() == 2 ? dir.relativize(file).getName(0).toString() : "";
                Map<String, Object> raw = Raw.record(Yamls.newYaml().load(Files.readString(file)));
                switch (side) {
                    case "outbound" -> {
                        Outbound entry = outbound(raw);
                        if (outbound.put(entry.system(), entry) != null) {
                            misplaced.add(file + ": a second outbound file for " + entry.system());
                        }
                    }
                    case "inbound" -> {
                        Inbound entry = inbound(raw);
                        if (inbound.put(entry.system(), entry) != null) {
                            misplaced.add(file + ": a second inbound file for " + entry.system());
                        }
                    }
                    default -> misplaced.add(file + ": not under outbound/ or inbound/");
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Wiring(outbound, inbound, misplaced);
    }

    private static Outbound outbound(Map<String, Object> raw) {
        Map<String, Object> auth = Raw.record(raw.get("auth"));
        Map<String, Call> calls = new LinkedHashMap<>();
        Raw.record(raw.get("calls")).forEach((capability, rawCall) -> {
            Map<String, Object> call = Raw.record(rawCall);
            List<BodyField> body = new ArrayList<>();
            Raw.record(call.get("body")).forEach((name, rawField) -> {
                Map<String, Object> field = Raw.record(rawField);
                body.add(new BodyField(
                        name, Raw.string(field.get("type"), "string"), Raw.stringOrNull(field.get("from")), field.get("value")));
            });
            Map<String, Object> retry = Raw.record(call.get("retry"));
            calls.put(capability, new Call(
                    capability,
                    Raw.string(call.get("method"), "POST").toUpperCase(),
                    Raw.string(call.get("path"), "/"),
                    body,
                    Integer.parseInt(Raw.string(retry.get("times"), "1")),
                    millis(Raw.string(retry.get("backoff"), "0s"))));
        });
        String authKind = raw.get("auth") instanceof String text ? text : Raw.string(auth.get("kind"), "none");
        return new Outbound(
                Raw.string(raw.get("system"), ""),
                Raw.string(raw.get("base-url"), ""),
                authKind,
                Raw.stringOrNull(auth.get("env")),
                Raw.stringOrNull(auth.get("header")),
                calls);
    }

    private static Inbound inbound(Map<String, Object> raw) {
        Map<String, Route> routes = new LinkedHashMap<>();
        Raw.record(raw.get("routes")).forEach((name, rawRoute) -> {
            Map<String, Object> route = Raw.record(rawRoute);
            Map<String, Object> token = Raw.record(route.get("token"));
            Map<String, Object> command = Raw.record(route.get("command"));
            Map<String, Object> answer = Raw.record(route.get("answer"));
            routes.put(name, new Route(
                    name,
                    Raw.string(route.get("capability"), name),
                    Raw.string(route.get("path"), ""),
                    Raw.string(token.get("kind"), "bearer"),
                    Raw.stringOrNull(token.get("env")),
                    Raw.stringOrNull(token.get("header")),
                    Raw.string(route.get("payload"), "{}"),
                    Raw.string(command.get("boundedContext"), "default"),
                    Raw.string(command.get("aggregate"), ""),
                    Raw.string(command.get("name"), ""),
                    Integer.parseInt(Raw.string(answer.get("status"), "200")),
                    Raw.bool(answer.getOrDefault("idempotent", false))));
        });
        return new Inbound(Raw.string(raw.get("system"), ""), routes);
    }

    private static long millis(String duration) {
        String value = duration.trim();
        if (value.endsWith("ms")) {
            return Long.parseLong(value.substring(0, value.length() - 2));
        }
        if (value.endsWith("s")) {
            return (long) (Double.parseDouble(value.substring(0, value.length() - 1)) * 1000);
        }
        return Long.parseLong(value);
    }

    /** The environment a test harness gives the app: base URLs at a mock, and stand-in credentials. */
    public List<String> environment(String webhookSecret, String mockBase) {
        List<String> variables = new ArrayList<>();
        outbound.values().forEach(system -> {
            variables.add(system.baseUrlEnv() + "=" + mockBase + "/" + system.system());
            if (system.authEnv() != null) {
                variables.add(system.authEnv() + "=c4-stand-in");
            }
        });
        inbound.values().forEach(system -> system.routes().values().forEach(route -> {
            if (route.tokenEnv() != null) {
                variables.add(route.tokenEnv() + "=" + webhookSecret);
            }
        }));
        return variables.stream().distinct().toList();
    }
}
