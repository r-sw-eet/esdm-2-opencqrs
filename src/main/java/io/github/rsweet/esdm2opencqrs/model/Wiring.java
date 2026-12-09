package io.github.rsweet.esdm2opencqrs.model;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The wiring files of proposal 0010: {@code external-systems/outbound/<system>.yaml} (the calls we
 * make) and {@code external-systems/inbound/<system>.yaml} (the routes they call). They hold env
 * var names, never values.
 */
public record Wiring(Map<String, Outbound> outbound, Map<String, Inbound> inbound, Documents documents) {

    /** The files as they are, for the gates, with what the loader found about the files themselves. */
    public record Documents(Map<String, Map<String, Object>> outbound, Map<String, Map<String, Object>> inbound, Findings findings) {

        Documents() {
            this(new LinkedHashMap<>(), new LinkedHashMap<>(), new Findings());
        }
    }

    private static final Pattern DURATION = Pattern.compile("\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(ms|s|m)?\\s*");

    public record BodyField(String name, String type, String from, Object value) {}

    /** {@code params} fill the {@code {name}} holes of the path; {@code logResponse}: the log holds the begin of the answer. */
    public record Call(String capability, String method, String path, List<BodyField> params, List<BodyField> body, int retryTimes,
            long backoffMillis, boolean logResponse) {}

    public record Outbound(String system, String baseUrl, String authKind, String authEnv, String authHeader, Map<String, Call> calls) {

        /** The env var that sets the base URL: the one {@code ${NAME}} names, else {@code <SYSTEM>_BASE_URL}. */
        public String baseUrlEnv() {
            if (baseUrl.startsWith("${") && baseUrl.endsWith("}")) {
                return baseUrl.substring(2, baseUrl.length() - 1);
            }
            return system.toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9]", "_") + "_BASE_URL";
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
        return new Wiring(Map.of(), Map.of(), new Documents());
    }

    public boolean isEmpty() {
        return outbound.isEmpty() && inbound.isEmpty();
    }

    /** The folder beside or inside the model, unless one is given; null when the model has none. */
    public static Path folder(Path model, Path given) {
        if (given != null) {
            if (!Files.isDirectory(given)) {
                throw new IllegalStateException("the wiring folder \"" + given + "\" does not exist");
            }
            return given;
        }
        return Stream.of(model.resolve("external-systems"), model.resolve("..").resolve("external-systems"))
                .filter(Files::isDirectory).findFirst().orElse(null);
    }

    /** Loads {@code <dir>/outbound/*.yaml} and {@code <dir>/inbound/*.yaml}; a missing folder is no wiring. */
    public static Wiring load(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return empty();
        }
        Documents documents = new Documents();
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                read(dir.relativize(file).toString().replace('\\', '/'), file, documents);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Map<String, Outbound> outbound = new LinkedHashMap<>();
        Map<String, Inbound> inbound = new LinkedHashMap<>();
        documents.outbound().forEach((system, raw) -> outbound.put(system, outbound(system, raw)));
        documents.inbound().forEach((system, raw) -> inbound.put(system, inbound(system, raw)));
        return new Wiring(outbound, inbound, documents);
    }

    private static void read(String path, Path file, Documents documents) throws IOException {
        String[] parts = path.split("/");
        String name = parts[parts.length - 1];
        if (!name.matches(".*\\.ya?ml")) {
            return;
        }
        if (parts.length != 2 || !parts[0].equals("outbound") && !parts[0].equals("inbound")) {
            documents.findings().error("0010 E5: wiring " + path + ": it sits outside outbound/ or inbound/");
            return;
        }
        if (name.indexOf('.') != name.lastIndexOf('.')) {
            documents.findings().warn("0010 W6: wiring " + path + ": not named <system>.yaml, the file is not read");
            return;
        }
        Map<String, Object> raw = Yamls.mapping(Files.readString(file), "external-systems/" + path);
        String system = Raw.string(raw.get("system"), name.substring(0, name.lastIndexOf('.')));
        if ((parts[0].equals("outbound") ? documents.outbound() : documents.inbound()).putIfAbsent(system, raw) != null) {
            documents.findings().error("0010 E5: wiring " + path + ": a second " + parts[0] + " file for " + system);
        }
    }

    private static Outbound outbound(String system, Map<String, Object> raw) {
        Map<String, Object> auth = Raw.record(raw.get("auth"));
        Map<String, Call> calls = new LinkedHashMap<>();
        Raw.record(raw.get("calls")).forEach((capability, rawCall) -> {
            Map<String, Object> call = Raw.record(rawCall);
            Map<String, Object> retry = Raw.record(call.get("retry"));
            calls.put(capability, new Call(
                    capability,
                    Raw.string(call.get("method"), "POST").toUpperCase(),
                    Raw.string(call.get("path"), "/"),
                    fields(call.get("params")),
                    fields(call.get("body")),
                    whole(retry.get("times"), 1),
                    millis(Raw.string(retry.get("backoff"), "0")).orElse(0),
                    Boolean.TRUE.equals(Raw.record(call.get("response")).get("log"))));
        });
        String authKind = raw.get("auth") instanceof String text ? text : Raw.string(auth.get("kind"), "none");
        return new Outbound(
                system,
                Raw.string(raw.get("base-url"), ""),
                authKind,
                Raw.stringOrNull(auth.get("env")),
                Raw.stringOrNull(auth.get("header")),
                calls);
    }

    private static List<BodyField> fields(Object raw) {
        List<BodyField> out = new ArrayList<>();
        Raw.record(raw).forEach((name, rawField) -> {
            Map<String, Object> field = Raw.record(rawField);
            out.add(new BodyField(name, Raw.string(field.get("type"), "string"), Raw.stringOrNull(field.get("from")), field.get("value")));
        });
        return out;
    }

    private static Inbound inbound(String system, Map<String, Object> raw) {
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
                    whole(answer.get("status"), 200),
                    Boolean.TRUE.equals(answer.get("idempotent"))));
        });
        return new Inbound(system, routes);
    }

    private static int whole(Object value, int missing) {
        return value instanceof Integer number ? number : missing;
    }

    /** Milliseconds of {@code 2s}, {@code 500ms} or {@code 1m}, where a bare number counts seconds; empty for anything else. */
    public static OptionalLong millis(String duration) {
        Matcher parts = DURATION.matcher(duration);
        if (!parts.matches()) {
            return OptionalLong.empty();
        }
        String unit = parts.group(2) == null ? "s" : parts.group(2);
        return OptionalLong.of((long) (Double.parseDouble(parts.group(1)) * (unit.equals("ms") ? 1 : unit.equals("s") ? 1000 : 60_000)));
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
